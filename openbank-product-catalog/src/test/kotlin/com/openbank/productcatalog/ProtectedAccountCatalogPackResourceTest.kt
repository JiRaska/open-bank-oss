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
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.hasItems
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0405: the protected account is a banking-pack product whose fee restriction is owned by the
 * jurisdiction pack. Driven through the real `/api/v2` surface against the bundled CZ/SK/DE packs,
 * so removing the binding check from `GenericCatalogService` turns the rejections here green-to-red.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestSecurity(user = "protected-account-operator", roles = ["ROLE_OPERATOR"])
class ProtectedAccountCatalogPackResourceTest {

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var mapper: ObjectMapper

    /**
     * The bundled CZ pack is a `design` pack, which refuses publication. Tests of the price and
     * attribute rules AT publish swap in the same packs reported as `approved`, so the rule under
     * test, not the pack state, is what refuses.
     */
    private fun packsApproved() {
        val enabled = ConfigProvider.getConfig().getOptionalValue("openbank.catalog.packs", String::class.java)
        QuarkusMock.installMockForType(
            object : ClasspathLegalTerms(mapper, enabled) {
                override fun pack(country: String): JurisdictionPack? = super.pack(country)?.copy(state = "approved")
            },
            ClasspathLegalTerms::class.java,
        )
    }

    @Test
    fun `a fee-free CZ revision drafts and publishes once the pack is approved`() {
        packsApproved()
        val offeringId = createOffering("PA_OK", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        setMaker(revisionId, "independent-protected-account-maker")
        publish(offeringId, revisionId) Then {
            statusCode(200)
            body("state", equalTo("PUBLISHED"))
        }
    }

    @Test
    fun `a revision cannot be published against a design-state jurisdiction pack`() {
        val offeringId = createOffering("PA_DESIGN", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        setMaker(revisionId, "independent-protected-account-maker")
        publish(offeringId, revisionId) Then {
            statusCode(422)
            body(containsString("state design"))
        }
        Given { this } When {
            get("/api/v2/revisions/$revisionId")
        } Then {
            statusCode(200)
            body("state", equalTo("DRAFT"))
        }
    }

    @Test
    fun `a debit card is allowed`() {
        val offeringId = createOffering("PA_CARD", listOf("CZ"))
        createRevision(offeringId, prices = "", debitCard = true)
    }

    @Test
    fun `an overdraft is rejected at draft write`() {
        val offeringId = createOffering("PA_OD_WRITE", listOf("CZ"))
        Given {
            contentType("application/json")
            body(revisionPayload("", overdraft = true))
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(422)
            body(containsString("protected-account-credit-facilities"))
        }
    }

    @Test
    fun `adding an overdraft to an existing draft is rejected`() {
        val offeringId = createOffering("PA_OD_UPDATE", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        Given {
            contentType("application/json")
            body(revisionPayload("", overdraft = true))
            header("If-Match", "\"0\"")
        } When {
            put("/api/v2/offerings/$offeringId/revisions/$revisionId")
        } Then {
            statusCode(422)
            body(containsString("protected-account-credit-facilities"))
        }
    }

    @Test
    fun `publishing a revision that carries an overdraft is rejected even when the draft bypassed the write check`() {
        packsApproved()
        val offeringId = createOffering("PA_OD_PUBLISH", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE catalog_revisions SET maker_id = 'independent-maker', " +
                    "content = jsonb_set(content, '{attributes,features,overdraft}', 'true'::jsonb) WHERE id = ?",
            ).use { statement ->
                statement.setObject(1, revisionId)
                statement.executeUpdate()
            }
        }
        publish(offeringId, revisionId) Then {
            statusCode(422)
            body(containsString("protected-account-credit-facilities"))
        }
    }

    @Test
    fun `a maintenance fee is rejected at draft write`() {
        val offeringId = createOffering("PA_FEE_WRITE", listOf("CZ"))
        Given {
            contentType("application/json")
            body(revisionPayload(MONTHLY_FEE))
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(422)
            body(containsString("protected-account-fees"))
        }
    }

    @Test
    fun `adding a fee to an existing draft is rejected`() {
        val offeringId = createOffering("PA_FEE_UPDATE", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        Given {
            contentType("application/json")
            body(revisionPayload(MONTHLY_FEE))
            header("If-Match", "\"0\"")
        } When {
            put("/api/v2/offerings/$offeringId/revisions/$revisionId")
        } Then {
            statusCode(422)
        }
    }

    @Test
    fun `publishing a revision that carries a fee is rejected even when the draft bypassed the write check`() {
        packsApproved()
        val offeringId = createOffering("PA_FEE_PUBLISH", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        // Simulates a draft written before the binding existed: the fee reaches the row directly.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE catalog_revisions SET maker_id = 'independent-maker', " +
                    "content = jsonb_set(content, '{prices}', CAST(? AS jsonb)) WHERE id = ?",
            ).use { statement ->
                statement.setString(1, "[$MONTHLY_FEE]")
                statement.setObject(2, revisionId)
                statement.executeUpdate()
            }
        }
        publish(offeringId, revisionId) Then {
            statusCode(422)
            body(containsString("protected-account-fees"))
        }
        Given { this } When {
            get("/api/v2/revisions/$revisionId")
        } Then {
            statusCode(200)
            body("state", equalTo("DRAFT"))
        }
    }

    @Test
    fun `a market whose jurisdiction pack does not declare the product is refused`() {
        val offeringId = createOffering("PA_SK", listOf("SK"))
        Given {
            contentType("application/json")
            body(revisionPayload(""))
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(422)
            body(containsString("SK"))
        }
    }

    @Test
    fun `studio reads the statutory terms from the pack with its revision`() {
        val offeringId = createOffering("PA_TERMS", listOf("CZ"))
        Given { this } When {
            get("/api/v2/offerings/$offeringId/legal-terms")
        } Then {
            statusCode(200)
            body("bound", equalTo(true))
            body("requiredRequirement", equalTo("protected-account-link"))
            body("priceRules[0].requirement", equalTo("protected-account-fees"))
            body("jurisdictions[0].country", equalTo("CZ"))
            body("jurisdictions[0].packPresent", equalTo(true))
            body("jurisdictions[0].packRevision", equalTo(3))
            body("jurisdictions[0].packSha256", not(equalTo(null)))
            body(
                "jurisdictions[0].requirements.id",
                hasItems(
                    "protected-account-fees",
                    "protected-account-establishment",
                    "one-protected-account-per-debtor",
                    "protected-account-credit-facilities",
                    "protected-account-source-renomination",
                ),
            )
            body("jurisdictions[0].requirements.id", not(hasItem("disclosure-scope")))
            body("jurisdictions[0].parameters.id", hasItem("subsistence-minimum-individual"))
        }
    }

    @Test
    fun `an unbound offering reports bound false`() {
        val specificationId = createSpecification("PA_UNBOUND_LOAN", "org.openbank.banking.loan", 1)
        val offeringId = createOffering("PA_UNBOUND", listOf("CZ"), specificationId)
        Given { this } When {
            get("/api/v2/offerings/$offeringId/legal-terms")
        } Then {
            statusCode(200)
            body("bound", equalTo(false))
        }
    }

    // --- fixtures -----------------------------------------------------------------------------

    @Test
    fun `a revision on a retired schema id with a fee is refused at publish, never waved through unbound`() {
        packsApproved()
        val offeringId = createOffering("PA_RETIRED_SCHEMA", listOf("CZ"))
        val revisionId = createRevision(offeringId, prices = "")
        registerRetiredSchema()
        // A row written under the pre-rename schema id: no legal binding resolves for it.
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE catalog_revisions SET maker_id = 'independent-maker', schema_id = ?, " +
                    "content = jsonb_set(content, '{prices}', CAST(? AS jsonb)) WHERE id = ?",
            ).use { statement ->
                statement.setString(1, RETIRED_SCHEMA_ID)
                statement.setString(2, "[$MONTHLY_FEE]")
                statement.setObject(3, revisionId)
                statement.executeUpdate()
            }
        }
        // The schema registry is built from the packs, not the table, so a retired id resolves to
        // nothing: publish is refused before any rule could be skipped. 404 or the binding guard's
        // 422 are both closed; the property under test is that it never publishes.
        publish(offeringId, revisionId) Then {
            statusCode(anyOf(equalTo(404), equalTo(422)))
        }
        Given { this } When {
            get("/api/v2/revisions/$revisionId")
        } Then {
            statusCode(200)
            body("state", equalTo("DRAFT"))
        }
    }

    @Test
    fun `a specification cannot be created on the retired schema id even when its row survives`() {
        registerRetiredSchema()
        Given {
            contentType("application/json")
            body("""{"code":"PA_RETIRED_SPEC","schemaRef":{"id":"$RETIRED_SCHEMA_ID","version":1}}""")
        } When {
            post("/api/v2/specifications")
        } Then {
            statusCode(404)
        }
    }

    /** The schema row a database keeps after the pack renamed the type: registered, but unbound. */
    private fun registerRetiredSchema() = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "INSERT INTO catalog_schemas (key, schema_id, schema_version, document, sha256, registered_at) " +
                "SELECT ? || '@1', ?, 1, document, sha256, registered_at FROM catalog_schemas " +
                "WHERE schema_id = ? AND schema_version = 1 ON CONFLICT DO NOTHING",
        ).use { statement ->
            statement.setString(1, RETIRED_SCHEMA_ID)
            statement.setString(2, RETIRED_SCHEMA_ID)
            statement.setString(3, SCHEMA_ID)
            statement.executeUpdate()
        }
    }

    private fun publish(offeringId: UUID, revisionId: UUID) = Given {
        contentType("application/json")
        body("""{"reason":"protected account launch"}""")
        header("If-Match", "\"0\"")
    } When {
        post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish")
    }

    private fun createSpecification(code: String, schemaId: String, version: Int): UUID = UUID.fromString(
        Given {
            contentType("application/json")
            body("""{"code":"$code","schemaRef":{"id":"$schemaId","version":$version}}""")
        } When {
            post("/api/v2/specifications")
        } Then {
            statusCode(201)
        } Extract {
            path<String>("id")
        },
    )

    private fun createOffering(
        code: String,
        countries: List<String>,
        specificationId: UUID = createSpecification("${code}_SPEC", SCHEMA_ID, 1),
    ): UUID = UUID.fromString(
        Given {
            contentType("application/json")
            body(
                """{"specificationId":"$specificationId","code":"$code",""" +
                    """"market":{"countries":[${countries.joinToString(",") { "\"$it\"" }}]}}""",
            )
        } When {
            post("/api/v2/offerings")
        } Then {
            statusCode(201)
        } Extract {
            path<String>("id")
        },
    )

    private fun createRevision(offeringId: UUID, prices: String, debitCard: Boolean = false): UUID = UUID.fromString(
        Given {
            contentType("application/json")
            body(revisionPayload(prices, debitCard = debitCard))
        } When {
            post("/api/v2/offerings/$offeringId/revisions")
        } Then {
            statusCode(201)
            body("state", equalTo("DRAFT"))
        } Extract {
            path<String>("id")
        },
    )

    private fun revisionPayload(prices: String, debitCard: Boolean = false, overdraft: Boolean = false): String =
        """{"schemaRef":{"id":"$SCHEMA_ID","version":1},"name":{"en":"Protected account"},""" +
            """"attributes":{"currency":"CZK","capability":"legal.protected-account",""" +
            """"features":{"debitCard":$debitCard,"overdraft":$overdraft,"onlineBanking":true},""" +
            """"accountingClass":"CUSTOMER_DEPOSIT_DEMAND",""" +
            """"regulatoryClass":{"finrepInstrument":"DEPOSITS_OVERNIGHT","counterpartySector":"HOUSEHOLDS"}},""" +
            """"prices":[$prices]}"""

    private fun setMaker(revisionId: UUID, maker: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE catalog_revisions SET maker_id = ? WHERE id = ?").use { statement ->
                statement.setString(1, maker)
                statement.setObject(2, revisionId)
                statement.executeUpdate()
            }
        }
    }

    private companion object {
        const val SCHEMA_ID = "org.openbank.banking.statutory-protection"
        const val RETIRED_SCHEMA_ID = "org.openbank.banking.protected-account"
        const val MONTHLY_FEE = """{"code":"MAINTENANCE","kind":"AMOUNT","value":"49.00","currency":"CZK",""" +
            """"unit":"CZK","cadence":"MONTHLY","taxTreatment":"UNSPECIFIED","role":"FEE"}"""
    }
}
