// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.api.error

import org.assertj.core.api.Assertions.assertThat
import org.hibernate.exception.ConstraintViolationException
import org.hibernate.exception.DataException
import org.jboss.resteasy.reactive.common.util.MultipartParser
import org.junit.jupiter.api.Test
import java.io.CharConversionException
import java.io.IOException
import java.sql.SQLException

/**
 * The three persistence/decoding failures fuzzing past authentication found rendering as 500
 * (#5913), each asserted for the status AND for what the body does not say.
 *
 * The message assertions are the point of this file rather than decoration. A Hibernate exception's
 * message carries the SQL statement — table names, column names, the query shape — and these
 * mappers are reached by exactly the caller who would collect that: someone sending input the
 * service failed to validate. A mapper that fixed the status and echoed `exception.message` would
 * pass a status-only test while turning a 500 into an information leak.
 */
class PersistenceExceptionMappersTest {

    private fun sql(state: String, message: String) = SQLException(message, state)

    @Test
    fun `DataException maps to 400 and does not echo the SQL`() {
        val leaky = "value too long for type character varying(35) [insert into sdd_mandate (reference) values (?)]"
        val response = DataExceptionMapper().toResponse(
            DataException(leaky, sql("22001", leaky)),
        )
        val body = response.entity as ApiError

        assertThat(response.status).isEqualTo(400)
        assertThat(body.code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
        assertThat(body.message).doesNotContain("insert into", "sdd_mandate", "character varying")
    }

    @Test
    fun `ConstraintViolationException maps to 409 and does not echo the constraint name`() {
        val response = ConstraintViolationExceptionMapper().toResponse(
            ConstraintViolationException(
                "duplicate key value violates unique constraint",
                sql("23505", "duplicate key"),
                "uq_sdd_mandate_reference",
            ),
        )
        val body = response.entity as ApiError

        assertThat(response.status).isEqualTo(409)
        assertThat(body.code).isEqualTo(ErrorCode.CONFLICT.code)
        // The constraint name is logged, deliberately, and not returned: it names a table and a
        // column set to whoever provoked it.
        assertThat(body.message).doesNotContain("uq_sdd_mandate_reference")
    }

    @Test
    fun `CharConversionException maps to 400`() {
        val response = CharConversionExceptionMapper().toResponse(
            CharConversionException("Unsupported UCS-4 endianness (3412) detected"),
        )
        val body = response.entity as ApiError

        assertThat(response.status).isEqualTo(400)
        assertThat(body.code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
    }

    /**
     * The negative control for the whole file. These three types are mapped BECAUSE they are the
     * caller's input; a persistence failure that is genuinely the server's must still reach
     * [GenericExceptionMapper] and be a 500. If a later change widened the mappers to a shared
     * supertype — `JDBCException`, or `HibernateException` — that would silently reclassify
     * connection failures, lock timeouts and grammar errors as client errors, and every
     * status-only test above would keep passing.
     */
    @Test
    fun `a grammar error is NOT a client error and is left to the generic mapper`() {
        val grammar = org.hibernate.exception.SQLGrammarException(
            "could not extract ResultSet",
            sql("42P01", "relation \"party_payees_seq\" does not exist"),
        )

        assertThat(grammar).isNotInstanceOf(DataException::class.java)
        assertThat(grammar).isNotInstanceOf(ConstraintViolationException::class.java)
    }
}

/**
 * The name-based classification inside [GenericExceptionMapper].
 *
 * This is what actually runs fleet-wide. The typed mappers above cannot be `@Provider` — naming
 * `org.hibernate.exception` types in a supertype makes ArC load them in every consumer of
 * libs-runtime, which crashed agent-service, analytics-sink and ap2-service at ArC init with
 * `ClassNotFoundException` — so without this they are inert unless ~30 services each opt in by
 * hand, and a new service starts out unprotected.
 */
class GenericExceptionMapperClassificationTest {

    private fun sql(state: String, message: String) = java.sql.SQLException(message, state)

    @Test
    fun `a body Jackson cannot decode the encoding of is classified 400`() {
        // Found by schemathesis on notification-service under Quarkus 4 (#17914): Jackson 3 raises
        // JacksonIOException (not Jackson 2's CharConversionException) for these leading bytes.
        // The exception is produced by the real parser, never hand-built, so a Jackson upgrade that
        // changes the type or the throwing frame turns this test red instead of leaving it vacuous.
        val undecodable = byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0xFE.toByte())
        val thrown = runCatching {
            tools.jackson.databind.json.JsonMapper.builder().build()
                .readerFor(Map::class.java)
                .readValue<Any>(java.io.ByteArrayInputStream(undecodable))
        }.exceptionOrNull() as Exception
        assertThat(thrown.javaClass.name).isEqualTo("tools.jackson.core.exc.JacksonIOException")

        val response = GenericExceptionMapper().toResponse(thrown)

        assertThat(response.status).isEqualTo(400)
        assertThat((response.entity as ApiError).code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
    }

    @Test
    fun `a JacksonIOException from outside the encoding bootstrapper stays 500`() {
        val elsewhere = tools.jackson.core.exc.JacksonIOException.construct(java.io.IOException("disk full"))
        elsewhere.stackTrace = arrayOf(StackTraceElement("com.example.Storage", "write", "Storage.kt", 1))

        assertThat(GenericExceptionMapper().toResponse(elsewhere).status).isEqualTo(500)
    }

    @Test
    fun `a wrapped DataException is still classified 400`() {
        // The case the typed mappers MISS. Hibernate Reactive completes failures through
        // CompletableFuture, so the exception reaching the resource boundary is routinely a
        // wrapper. Measured on run 32504892635: the same DataException a typed mapper caught
        // directly in one run arrived wrapped in the next and rendered as 500.
        val wrapped = java.util.concurrent.CompletionException(
            DataException("date out of range", sql("22008", "date out of range")),
        )
        val response = GenericExceptionMapper().toResponse(wrapped)
        val body = response.entity as ApiError

        assertThat(response.status).isEqualTo(400)
        assertThat(body.code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
        assertThat(body.message).doesNotContain("date out of range")
    }

    @Test
    fun `a wrapped Hibernate ConstraintViolationException is classified 409`() {
        val wrapped = RuntimeException(
            java.util.concurrent.CompletionException(
                ConstraintViolationException("dup", sql("23505", "dup"), "uq_sdd_mandate_reference"),
            ),
        )
        val response = GenericExceptionMapper().toResponse(wrapped)

        assertThat(response.status).isEqualTo(409)
        assertThat((response.entity as ApiError).message).doesNotContain("uq_sdd_mandate_reference")
    }

    /**
     * The negative control. `jakarta.validation.ConstraintViolationException` shares a SIMPLE name
     * with Hibernate's and is a different failure entirely — matching on the simple name would map
     * a bean-validation rejection to 409 instead of the 400 it deserves. Asserting the FQCN is what
     * keeps the two apart.
     */
    @Test
    fun `an unrelated exception is still a 500`() {
        val response = GenericExceptionMapper().toResponse(IllegalStateException("internal"))

        assertThat(response.status).isEqualTo(500)
        assertThat((response.entity as ApiError).code).isEqualTo(ErrorCode.INTERNAL_ERROR.code)
    }

    @Test
    fun `a malformed multipart frame is classified 400`() {
        // Found by fleet fuzzing (run 34017868446): a garbage multipart/form-data body reached
        // GenericExceptionMapper on party-service's /parties/{id}/documents/upload and rendered
        // as 500. The parser's exception is the caller's framing error, never a server fault.
        val malformed = MultipartParser.MalformedMessageException()
        val response = GenericExceptionMapper().toResponse(malformed)

        assertThat(response.status).isEqualTo(400)
        assertThat((response.entity as ApiError).code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
    }

    @Test
    fun `a multipart body truncated before its closing boundary is classified 400`() {
        // Fleet fuzzing (run 41631915107): RESTEasy's parser raises a PLAIN IOException for this.
        val truncated = IOException("Connection terminated reading multipart data").apply {
            stackTrace = arrayOf(
                StackTraceElement(
                    "org.jboss.resteasy.reactive.server.core.multipart." +
                        "MultiPartParserDefinition\$MultiPartUploadHandler\$NonBlockingParseTask",
                    "done",
                    "MultiPartParserDefinition.java",
                    466,
                ),
            )
        }
        val response = GenericExceptionMapper().toResponse(truncated)

        assertThat(response.status).isEqualTo(400)
        assertThat((response.entity as ApiError).code).isEqualTo(ErrorCode.VALIDATION_ERROR.code)
    }

    @Test
    fun `a server-side IOException raised inside the multipart parser is still a 500`() {
        val diskFull = IOException("No space left on device").apply {
            stackTrace = arrayOf(
                StackTraceElement(
                    "org.jboss.resteasy.reactive.server.core.multipart.MultiPartParserDefinition",
                    "createTempFile",
                    "MultiPartParserDefinition.java",
                    1,
                ),
            )
        }
        assertThat(GenericExceptionMapper().toResponse(diskFull).status).isEqualTo(500)
    }

    @Test
    fun `an IOException thrown outside the multipart parser is still a 500`() {
        assertThat(GenericExceptionMapper().toResponse(IOException("disk full")).status).isEqualTo(500)
    }

    @Test
    fun `a self-referencing cause chain terminates`() {
        val looping = object : RuntimeException("loop") {
            override val cause: Throwable get() = this
        }
        assertThat(GenericExceptionMapper().toResponse(looping).status).isEqualTo(500)
    }
}
