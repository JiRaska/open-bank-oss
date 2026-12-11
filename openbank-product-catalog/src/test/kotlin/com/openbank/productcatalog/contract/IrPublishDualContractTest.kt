// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.DualIrSignatureVerifier
import com.openbank.libs.productrevision.DualIrVerdict
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrMlDsa87
import com.openbank.libs.productrevision.IrSignature
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import com.openbank.libs.productrevision.MlDsaIrSignature
import com.openbank.libs.productrevision.RevisionIdentity
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.application.IrMlDsaSigning
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/**
 * ADR-0403 D5 on the catalog: with `ir-signing.format=dual` (and a fresh classical key that is the
 * dual-required key marker), `publish-ir` stores and serves an additive ML-DSA-87 half next to the
 * classical signature, and a consumer-side [DualIrSignatureVerifier] built from the HTTP response
 * reports VALID_DUAL — while the stored row cannot have its half stripped (V16 immutability).
 */
@QuarkusTest
@TestProfile(IrPublishDualContractTest.DualFormat::class)
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
)
@TestSecurity(user = "test-operator", roles = ["ROLE_OPERATOR"])
class IrPublishDualContractTest {

    /** Literals only: a QuarkusTestProfile loads in another classloader (CLAUDE.md, Kotlin/Quarkus). */
    class DualFormat : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.catalog.ir-signing.format" to "dual",
            "openbank.catalog.ir-signing.key-id" to "product-ir-publish-v2",
            "openbank.catalog.ir-signing.dual-required-key-ids" to "product-ir-publish-v2",
            "openbank.catalog.ir-signing.legacy-key-ids" to "product-ir-publish",
        )
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var mapper: ObjectMapper

    @Inject
    lateinit var mlDsa: IrMlDsaSigning

    private val irJson: String = checkNotNull(javaClass.getResourceAsStream("/product-ir/savings-fixed.json"))
        .readBytes().toString(Charsets.UTF_8)

    @Test
    @TestSecurity(user = "catalog-reader", roles = ["ROLE_CUSTOMER"])
    fun `a caller without the publish role gets 403 and no dual signature is written`() {
        val offeringId = UUID.randomUUID()
        val revisionId = UUID.randomUUID()
        Given {
            contentType("application/json")
            body("""{"reason":"approved savings behaviour"}""")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
        } Then {
            statusCode(403)
        }
        dataSource.connection.use { c ->
            c.prepareStatement("SELECT count(*) FROM catalog_revision_ir_signatures WHERE revision_id = ?").use { st ->
                st.setObject(1, revisionId)
                st.executeQuery().use { rs ->
                    rs.next()
                    assertThat(rs.getInt(1)).isZero()
                }
            }
        }
    }

    @Test
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = "u-op"),
            Claim(key = "preferred_username", value = "test-operator"),
        ],
    )
    fun `dual publish-ir stores both halves and a consumer verifies VALID_DUAL from the HTTP response`() {
        val (offeringId, revisionId) = draft()
        setMaker(revisionId, "independent-ir-author")
        val expectedHash = ProductIrParser.parse(irJson).revisionHash

        Given {
            contentType("application/json")
            body("""{"reason":"approved savings behaviour"}""")
            header("If-Match", "\"0\"")
        } When {
            post("/api/v2/offerings/$offeringId/revisions/$revisionId/publish-ir")
        } Then {
            statusCode(200)
            body("irSignature.keyId", equalTo("product-ir-publish-v2"))
            body("irSignature.mlDsaKeyId", equalTo("product-ir-publish-ml-dsa"))
        }

        val node = mapper.readTree(
            Given { this } When { get("/api/v2/revisions/$revisionId") } Then { statusCode(200) } Extract
                { body().asString() },
        )
        val sig = node.get("irSignature")
        val pin = RevisionIdentity("SAV-FIXED", revisionId, 1, 1, expectedHash)
        val classical = IrSignature(
            sig.get("keyId").asText(),
            sig.get("algorithm").asText(),
            sig.get("signature").asText(),
        )
        val half = MlDsaIrSignature(sig.get("mlDsaKeyId").asText(), sig.get("mlDsaSignature").asText())
        assertThat(Base64.getDecoder().decode(half.signature)).hasSize(IrMlDsa87.SIGNATURE_BYTES)

        val trustedKey = (mlDsa.signer as LocalMlDsaIrSigner).publicKey
        val verifier = DualIrSignatureVerifier(
            HmacIrSigner(TEST_SECRET.toByteArray(), "product-ir-publish-v2"),
            mapOf("product-ir-publish-ml-dsa" to trustedKey),
            setOf("product-ir-publish-v2"),
        )
        assertThat(verifier.verify(pin, classical, half)).isEqualTo(DualIrVerdict.VALID_DUAL)
        // Stripping the half from the served copy is detected by the key marker.
        assertThat(verifier.verify(pin, classical, null)).isEqualTo(DualIrVerdict.BROKEN_ML_DSA_MISSING_KEY_MARKER)
        // The half binds the revision identity, not only the hash.
        val other = pin.copy(revisionId = UUID.randomUUID())
        assertThat(IrMlDsa87.verifies(trustedKey, other.signingInput(), half.signature)).isFalse()

        // The stored row cannot have its ML-DSA half stripped (V16 trigger still guards V24 columns).
        dataSource.connection.use { c ->
            c.createStatement().use { st ->
                val failure = runCatching {
                    st.executeUpdate(
                        "UPDATE catalog_revision_ir_signatures SET ml_dsa_key_id = NULL, ml_dsa_signature = NULL " +
                            "WHERE revision_id = '$revisionId'",
                    )
                }.exceptionOrNull()
                assertThat(failure).hasMessageContaining("immutable")
            }
        }
    }

    private fun draft(): Pair<UUID, UUID> {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        val specificationId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"code":"SAV_PQ_$suffix","schemaRef":{"id":"org.openbank.banking.deposit","version":2}}""")
            } When { post("/api/v2/specifications") } Then { statusCode(201) } Extract { jsonPath().getString("id") },
        )
        val offeringId = UUID.fromString(
            Given {
                contentType("application/json")
                body("""{"specificationId":"$specificationId","code":"SAV_PQ_${suffix}_CZ","market":$MARKET}""")
            } When { post("/api/v2/offerings") } Then { statusCode(201) } Extract { jsonPath().getString("id") },
        )
        val revisionId = UUID.fromString(
            Given {
                contentType("application/json")
                body(
                    """{"schemaRef":{"id":"org.openbank.banking.deposit","version":2},""" +
                        """"name":{"en":"Savings with behaviour"},"attributes":$DEPOSIT_ATTRIBUTES,""" +
                        """"behaviour":$irJson}""",
                )
            } When {
                post("/api/v2/offerings/$offeringId/revisions")
            } Then { statusCode(201) } Extract { jsonPath().getString("id") },
        )
        return offeringId to revisionId
    }

    private fun setMaker(revisionId: UUID, maker: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("UPDATE catalog_revisions SET maker_id = ? WHERE id = ?").use { statement ->
                statement.setString(1, maker)
                statement.setObject(2, revisionId)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private companion object {
        /** Matches application.yaml `%test` openbank.catalog.ir-signing.hmac-secret. */
        const val TEST_SECRET = "test-only-ir-signing-secret-not-for-production"
        const val MARKET = """{"countries":["CZ"],"channels":["WEB"],"locales":["cs-CZ"]}"""
        const val DEPOSIT_ATTRIBUTES =
            """{"currency":"CZK","productType":"SAVINGS","interest":{"rateType":"FIXED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","annualRate":"0.0425"}}"""
    }
}
