// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.domain.catalog.JurisdictionPack
import com.openbank.productcatalog.infrastructure.catalog.ClasspathLegalTerms
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.hasItems
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0405 D6: `GET /api/v2/qualifying-offerings` lists every offering whose PUBLISHED revision
 * declares the capability in the market, and never chooses one. The schema fixes the capability
 * and the Postgres database is shared by every test class, so assertions name this test's own
 * offering ids instead of counting the whole answer.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestSecurity(user = "qualifying-operator", roles = ["ROLE_OPERATOR"])
class QualifyingOfferingsResourceTest {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var mapper: ObjectMapper

    /** The bundled CZ pack is `design`, which refuses publication; report it approved here. */
    @BeforeEach
    fun packsApproved() {
        val enabled = ConfigProvider.getConfig().getOptionalValue("openbank.catalog.packs", String::class.java)
        QuarkusMock.installMockForType(
            object : ClasspathLegalTerms(mapper, enabled) {
                override fun pack(country: String): JurisdictionPack? = super.pack(country)?.copy(state = "approved")
            },
            ClasspathLegalTerms::class.java,
        )
    }

    @Test
    fun `a published offering qualifies, its draft sibling and other markets do not`() {
        val published = publishedOffering("QO_ONE")
        val draft = draftOffering("QO_ONE_DRAFT")
        val entry = "find { it.offeringId == '$published' }"

        query(CAPABILITY, "CZ") Then {
            statusCode(200)
            body("offeringId", hasItem(published.toString()))
            body("offeringId", not(hasItem(draft.toString())))
            body("$entry.offeringCode", equalTo("QO_ONE"))
            body("$entry.revision.state", equalTo("PUBLISHED"))
            body("$entry.revision.marketCountries", hasItem("CZ"))
            body("$entry.revision.content.attributes.currency", equalTo("CZK"))
            body("$entry.revision.content.attributes.capability", equalTo(CAPABILITY))
        }
        query(CAPABILITY, "DE") Then {
            statusCode(200)
            body("offeringId", not(hasItem(published.toString())))
        }
        query("legal.something-else", "CZ") Then {
            statusCode(200)
            body("offeringId", not(hasItem(published.toString())))
        }
    }

    @Test
    fun `two published offerings both come back, the endpoint never picks one`() {
        val first = publishedOffering("QO_TWO_A")
        val second = publishedOffering("QO_TWO_B")

        query(CAPABILITY, "CZ") Then {
            statusCode(200)
            body("offeringId", hasItems(first.toString(), second.toString()))
        }
    }

    @Test
    fun `an unrelated offering the domain cannot map does not fail the read`() {
        val published = publishedOffering("QO_BESIDE_MALFORMED")
        seedRow("bad-${UUID.randomUUID()}", "CZ", "{}")

        query(CAPABILITY, "CZ") Then {
            statusCode(200)
            body("offeringId", hasItem(published.toString()))
        }
    }

    @Test
    fun `a malformed offering that declares the capability fails the read, never a shorter list`() {
        val noName = DECLARING_CONTENT.replace("\"name\":{\"en\":\"Qualifying\"},", "")
        // Real ISO countries (the domain refuses others) that no other test in the shared database uses.
        for (row in listOf(
            Malformed("IS", "bad-${UUID.randomUUID()}", DECLARING_CONTENT, 400),
            Malformed("LI", "QO_NO_NAME", noName, 500),
        )) {
            val sound = seedRow("QO_SOUND_${row.market}", row.market, DECLARING_CONTENT)
            query(CAPABILITY, row.market) Then {
                statusCode(200)
                body("offeringId", equalTo(listOf(sound.toString())))
            }

            seedRow(row.code, row.market, row.content)

            query(CAPABILITY, row.market) Then { statusCode(row.status) }
        }
    }

    private data class Malformed(val market: String, val code: String, val content: String, val status: Int)

    @Test
    fun `missing or malformed parameters are 400, never 500`() {
        Given { this } When { get("/api/v2/qualifying-offerings?country=CZ") } Then { statusCode(400) }
        Given { this } When { get("/api/v2/qualifying-offerings?capability=legal.x") } Then { statusCode(400) }
        query("Legal.X", "CZ") Then { statusCode(400) }
        query("nodot", "CZ") Then { statusCode(400) }
        query("legal.x", "cz") Then { statusCode(400) }
    }

    private fun query(capability: String, country: String) = Given { this } When {
        get("/api/v2/qualifying-offerings?capability=$capability&country=$country")
    }

    private fun publishedOffering(code: String): UUID {
        val offeringId = offering(code)
        val revisionId = revision(offeringId)
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE catalog_revisions SET maker_id = 'independent-maker' WHERE id = ?")
                .use { statement ->
                    statement.setObject(1, revisionId)
                    statement.executeUpdate()
                }
        }
        Given {
            contentType("application/json")
            body("""{"reason":"qualifying fixture"}""")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
        } Then {
            statusCode(200)
        }
        return offeringId
    }

    /** A PUBLISHED row written past the API, so its code and content can be ones the domain refuses. */
    private fun seedRow(code: String, market: String, content: String): UUID = UUID.randomUUID().also { offering ->
        dataSource.connection.use { connection ->
            val specification = UUID.randomUUID()
            fun insert(sql: String, vararg values: Any) = connection.prepareStatement(sql).use { statement ->
                values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
            insert(
                "INSERT INTO catalog_specifications (id, code, schema_id, schema_version, created_at) " +
                    "VALUES (?, ?, '$SCHEMA_ID', 1, CURRENT_TIMESTAMP)",
                specification,
                "SPEC_$specification",
            )
            insert(
                "INSERT INTO catalog_offerings (id, specification_id, code, market) VALUES (?, ?, ?, CAST(? AS jsonb))",
                offering,
                specification,
                code,
                """{"countries":["$market"]}""",
            )
            insert(
                "INSERT INTO catalog_revisions (id, offering_id, revision_no, schema_id, schema_version, state, " +
                    "content, content_hash, effective_from, maker_id, checker_id, created_at, updated_at) " +
                    "VALUES (?, ?, 1, '$SCHEMA_ID', 1, 'PUBLISHED', CAST(? AS jsonb), ?, " +
                    "CURRENT_TIMESTAMP - interval '1 day', 'maker', 'checker', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                UUID.randomUUID(),
                offering,
                content,
                "1".repeat(64),
            )
        }
    }

    private fun draftOffering(code: String): UUID = offering(code).also { revision(it) }

    private fun offering(code: String): UUID {
        val specificationId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"code":"${code}_SPEC","schemaRef":{"id":"$SCHEMA_ID","version":1}}""")
            } When {
                post("/api/v2/specifications")
            } Then {
                statusCode(201)
            } Extract {
                path<String>("id")
            },
        )
        return UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"specificationId":"$specificationId","code":"$code","market":{"countries":["CZ"]}}""")
            } When {
                post("/api/v2/offerings")
            } Then {
                statusCode(201)
            } Extract {
                path<String>("id")
            },
        )
    }

    private fun revision(offeringId: UUID): UUID = UUID.fromString(
        Given {
            contentType("application/json")
            body(
                """{"schemaRef":{"id":"$SCHEMA_ID","version":1},"name":{"en":"Qualifying"},""" +
                    """"attributes":{"currency":"CZK","capability":"$CAPABILITY",""" +
                    """"features":{"debitCard":true,"overdraft":false,"onlineBanking":true},""" +
                    """"accountingClass":"CUSTOMER_DEPOSIT_DEMAND",""" +
                    """"regulatoryClass":{"finrepInstrument":"DEPOSITS_OVERNIGHT",""" +
                    """"counterpartySector":"HOUSEHOLDS"}},""" +
                    """"prices":[]}""",
            )
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(201)
        } Extract {
            path<String>("id")
        },
    )

    private companion object {
        const val SCHEMA_ID = "org.openbank.banking.statutory-protection"
        const val CAPABILITY = "legal.protected-account"
        const val DECLARING_CONTENT =
            """{"name":{"en":"Qualifying"},"attributes":{"currency":"CZK","capability":"legal.protected-account",""" +
                """"features":{"debitCard":true,"overdraft":false,"onlineBanking":true}},"prices":[]}"""
    }
}
