// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.domain.model.restriction.AccountRestrictionWatermark
import com.openbank.libs.restriction.RevisionOutcome
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

class AccountRestrictionConsumerTest {
    @Test
    fun `malformed payload logging never includes Jackson source excerpts`(): Unit = runBlocking {
        val secret = "SECRET-PAYLOAD-MUST-NOT-LEAK"
        val records = mutableListOf<LogRecord>()
        val logger = Logger.getLogger(AccountRestrictionConsumer::class.java.name)
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        logger.level = Level.ALL
        handler.level = Level.ALL
        try {
            val mapper = ObjectMapper().enable(JsonParser.Feature.INCLUDE_SOURCE_IN_LOCATION)
            val consumer = AccountRestrictionConsumer(
                NoopProjection,
                NoopFailureStore,
                mapper,
                Clock.fixed(Instant.EPOCH, ZoneOffset.UTC),
            )
            consumer.consume("{not-json-$secret")
        } finally {
            logger.removeHandler(handler)
        }

        val messages = records.map { java.text.MessageFormat.format(it.message, *(it.parameters ?: emptyArray())) }
        assertThat(messages).anyMatch { it.contains("Dropping unprocessable restriction snapshot") }
        assertThat(messages.joinToString("\n")).doesNotContain(secret)
    }

    private object NoopFailureStore : AccountRestrictionFailureStore {
        override suspend fun record(topic: String, partition: Int, offset: Long) = Unit
        override suspend fun hasFailures(): Boolean = false
    }

    private object NoopProjection : AccountRestrictionProjection {
        override suspend fun project(incoming: AccountRestriction): RevisionOutcome = RevisionOutcome.APPLY
        override suspend fun findById(restrictionId: UUID): AccountRestriction? = null
        override suspend fun findForAccount(accountId: UUID, partyId: UUID): List<AccountRestriction> = emptyList()
        override suspend fun watermark(): AccountRestrictionWatermark? = null
    }
}
