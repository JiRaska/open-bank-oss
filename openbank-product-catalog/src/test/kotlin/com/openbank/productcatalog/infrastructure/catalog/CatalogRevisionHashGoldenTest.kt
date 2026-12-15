// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.EligibilityOperator
import com.openbank.productcatalog.domain.catalog.EligibilityRule
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.OfferingRelationship
import com.openbank.productcatalog.domain.catalog.PriceCadence
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.domain.catalog.PriceKind
import com.openbank.productcatalog.domain.catalog.PriceRole
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.RelationshipKind
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.TaxTreatment
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * Golden pins for the `catalog-revision-content` pack-hash family: the revision
 * `content_hash` (`CatalogJson.sha256(toContentNode(content))`) and the role-approval `approvalDigest`.
 *
 * A @QuarkusTest on purpose: both hashes run through the INJECTED ObjectMapper, and its Quarkus
 * configuration (date serialisation, [CatalogObjectMapperCustomizer]) is part of the algorithm — a
 * hand-built `ObjectMapper()` writes `Instant`s differently and would pin a value production never makes.
 *
 * The revision exercises the shapes a refactor is likeliest to change silently: BigDecimals whose
 * plain and scientific spellings differ (`1E+3`, `0.0250`, `1000`), JSON null, nested objects and
 * arrays, non-ASCII text, an optional price role and price instants. The literals are what origin/main
 * produced on 2026-12-02 and are append-only (`pack-hash-stability` gate).
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_catalog_hash_golden")],
    restrictToAnnotatedClass = true,
)
class CatalogRevisionHashGoldenTest {

    @Inject
    lateinit var catalogJson: CatalogJson

    private val content = RevisionContent(
        name = LocalizedText(mapOf("cs" to "Spořicí účet Šťastný", "en" to "Happy savings account")),
        description = LocalizedText(mapOf("cs" to "Úrok 2,5 % p.a. — žádné poplatky")),
        attributes = CatalogValue.ObjectValue(
            mapOf(
                "minimumBalance" to CatalogValue.DecimalValue(BigDecimal("1E+3")),
                "plainBalance" to CatalogValue.DecimalValue(BigDecimal("1000")),
                "rate" to CatalogValue.DecimalValue(BigDecimal("0.0250")),
                "tiny" to CatalogValue.DecimalValue(BigDecimal("1E-7")),
                "channel" to CatalogValue.NullValue,
                "online" to CatalogValue.BooleanValue(true),
                "limits" to CatalogValue.ObjectValue(
                    mapOf(
                        "daily" to CatalogValue.DecimalValue(BigDecimal("50000.00")),
                        "regions" to CatalogValue.ArrayValue(
                            listOf(
                                CatalogValue.TextValue("Praha"),
                                CatalogValue.TextValue("Brno"),
                                CatalogValue.NullValue,
                            ),
                        ),
                    ),
                ),
            ),
        ),
        prices = listOf(
            PriceComponent(
                code = "MAINTENANCE",
                kind = PriceKind.AMOUNT,
                value = BigDecimal("49.00"),
                currency = "CZK",
                unit = "month",
                cadence = PriceCadence.MONTHLY,
                taxTreatment = TaxTreatment.EXEMPT,
                effectiveFrom = Instant.parse("2026-01-01T00:00:00Z"),
                role = PriceRole.FEE,
            ),
            PriceComponent(
                code = "BASE_RATE",
                kind = PriceKind.RATE,
                value = BigDecimal("0.0250"),
                unit = "annum",
                cadence = PriceCadence.ANNUALLY,
            ),
        ),
        eligibility = listOf(
            EligibilityRule(
                field = "age",
                operator = EligibilityOperator.GREATER_OR_EQUAL,
                expected = CatalogValue.DecimalValue(BigDecimal("18")),
                explanation = LocalizedText(mapOf("cs" to "Zletilost", "en" to "Adult")),
            ),
        ),
        relationships = listOf(
            OfferingRelationship(RelationshipKind.ADD_ON, UUID.fromString("00000000-0000-0000-0000-0000000000b2")),
        ),
        documentCodes = listOf("PRE_CONTRACT", "TERMS"),
    )

    private val revision = ProductRevision(
        id = UUID.fromString("00000000-0000-0000-0000-0000000000a1"),
        offeringId = UUID.fromString("00000000-0000-0000-0000-0000000000c3"),
        number = 2,
        schemaRef = SchemaRef("com.openbank.savings", 1),
        content = content,
        effectiveFrom = Instant.parse("2026-02-01T00:00:00Z"),
        effectiveTo = null,
        makerId = "maker",
        createdAt = Instant.parse("2026-01-15T09:30:00Z"),
        updatedAt = Instant.parse("2026-01-15T09:30:00Z"),
        revision = 4,
    )

    @Test
    fun `revision content_hash is pinned`() {
        assertThat(catalogJson.sha256(catalogJson.toContentNode(content))).isEqualTo(CONTENT_HASH)
    }

    @Test
    fun `revision approvalDigest is pinned`() {
        // The pre-#18049 form, still verified for approvals given under it (ADR-0394 D7): its
        // `revisionNumber` is the optimistic-lock `revision` (4 here), not the revision `number` (2).
        assertThat(catalogJson.approvalDigest(revision, legacy = true)).isEqualTo(APPROVAL_DIGEST)
    }

    @Test
    fun `revision approvalDigest binding the revision number is pinned`() {
        assertThat(catalogJson.approvalDigest(revision)).isEqualTo(APPROVAL_DIGEST_REVISION_NUMBER)
    }

    @Test
    fun `approvalDigest follows the revision number and ignores the optimistic-lock version`() {
        val digest = catalogJson.approvalDigest(revision)
        // #18049: a write that only bumps the lock version must not change what the approvers bound...
        assertThat(catalogJson.approvalDigest(revision.copy(revision = revision.revision + 7))).isEqualTo(digest)
        // ...and a different revision number must.
        assertThat(catalogJson.approvalDigest(revision.copy(number = revision.number + 1))).isNotEqualTo(digest)
    }

    private companion object {
        const val CONTENT_HASH = "eb677226ecd64ebb77223e44a52475a36f07065c307a3b3785d4d972d8ac0a42"
        const val APPROVAL_DIGEST = "b19f5eeb2337c317797c2db8dae53fa540684b65b221179bcb57c29095fe8457"
        const val APPROVAL_DIGEST_REVISION_NUMBER = "b78d0ea42267482c784d257a766c372f193dba7ea50420fbe080025c8af18c6c"
    }
}
