// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.contract

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.productcatalog.CountryPackFixtureScope
import com.openbank.productcatalog.canonicalCountryPack
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.verifyStoredCountryPack
import jakarta.enterprise.context.ApplicationScoped
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** Provider-state data only; every fixture uses a separate aggregate so Pact order is irrelevant. */
@ApplicationScoped
class CatalogPactProviderFixtures(
    private val dataSource: DataSource,
    private val mapper: ObjectMapper,
    private val catalogJson: CatalogJson,
) {
    fun specificationCodeIsAvailable() = dataSource.connection.use { connection ->
        connection.prepareStatement("DELETE FROM catalog_specifications WHERE code = ?").use { statement ->
            statement.setString(1, "PACT_STUDIO_SPEC")
            statement.executeUpdate()
        }
    }

    fun offeringPrerequisiteExists() = dataSource.connection.use { connection ->
        insertSpecification(connection, OFFERING_SPECIFICATION_ID, "PACT_OFFERING_PREREQUISITE")
        connection.prepareStatement("DELETE FROM catalog_offerings WHERE code = ?").use { statement ->
            statement.setString(1, "PACT_STUDIO_OFFER")
            statement.executeUpdate()
        }
    }

    fun draftPrerequisiteOfferingExists() = dataSource.connection.use { connection ->
        insertSpecification(connection, DRAFT_SPECIFICATION_ID, "PACT_DRAFT_PREREQUISITE")
        insertOffering(connection, DRAFT_OFFERING_ID, DRAFT_SPECIFICATION_ID, "PACT_DRAFT_OFFERING")
        deleteRevisionsForOffering(connection, DRAFT_OFFERING_ID)
    }

    fun editableDraftExists() = dataSource.connection.use { connection ->
        insertSpecification(connection, UPDATE_SPECIFICATION_ID, "PACT_UPDATE_PREREQUISITE")
        insertOffering(connection, UPDATE_OFFERING_ID, UPDATE_SPECIFICATION_ID, "PACT_UPDATE_OFFERING")
        deleteRevisionsForOffering(connection, UPDATE_OFFERING_ID)
        insertDraft(connection, UPDATE_REVISION_ID, UPDATE_OFFERING_ID, "pact-original-author")
    }

    fun independentlyCheckableDraftExists(): Map<String, Any> = dataSource.connection.use { connection ->
        // Broker verification may replay this interaction. A published revision cannot be
        // deleted or turned back into a draft, so give each current replay its own aggregate.
        // Historical Admin UI Pacts have no path generator and still request these fixed IDs.
        // Keep their draft available without resetting an already published revision.
        insertSpecification(connection, PUBLISH_SPECIFICATION_ID, "PACT_PUBLISH_PREREQUISITE")
        insertOffering(connection, PUBLISH_OFFERING_ID, PUBLISH_SPECIFICATION_ID, "PACT_PUBLISH_OFFERING")
        insertDraft(connection, PUBLISH_REVISION_ID, PUBLISH_OFFERING_ID, "pact-independent-author")
        val offeringId = UUID.randomUUID()
        val revisionId = UUID.randomUUID()
        val offeringCode = "PACT_PUBLISH_OFFERING_${offeringId.toString().replace("-", "").uppercase()}"
        insertOffering(connection, offeringId, PUBLISH_SPECIFICATION_ID, offeringCode)
        insertDraft(connection, revisionId, offeringId, "pact-independent-author")
        mapOf("publishOfferingId" to offeringId.toString(), "publishRevisionId" to revisionId.toString())
    }

    /** Immutable fixed-rate banking revision consumed by interest-service's catalog adapter Pact. */
    fun publishedFixedRateDepositRevisionExists() = dataSource.connection.use { connection ->
        // The cursor endpoint is globally ordered. Isolate this state so `limit=1` proves the
        // event the interest consumer will actually acknowledge, not a pack-install side event.
        connection.createStatement().use { it.executeUpdate("DELETE FROM catalog_outbox") }
        connection.createStatement().use {
            it.execute("SELECT setval('catalog_outbox_cursor_position_seq', 1, false)")
        }
        insertSpecification(connection, INTEREST_SPECIFICATION_ID, "PACT_INTEREST_DEPOSIT")
        insertOffering(connection, INTEREST_OFFERING_ID, INTEREST_SPECIFICATION_ID, "PACT_INTEREST_OFFERING")
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 2, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            val now = FIXTURE_TIME
            statement.setObject(1, INTEREST_REVISION_ID)
            statement.setObject(2, INTEREST_OFFERING_ID)
            statement.setString(3, DEPOSIT_SCHEMA_ID)
            statement.setString(4, INTEREST_REVISION_CONTENT)
            statement.setObject(5, OffsetDateTime.parse("2027-01-01T00:00:00Z"))
            statement.setString(6, "pact-interest-author")
            statement.setString(7, "pact-interest-checker")
            statement.setString(8, "published fixed-rate fixture")
            statement.setString(9, "a".repeat(64))
            statement.setObject(10, now)
            statement.setObject(11, now)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO catalog_outbox " +
                "(id, aggregate_type, aggregate_id, event_type, schema_version, occurred_at, " +
                "headers, payload, created_at) " +
                "VALUES (?, 'catalog.revision', ?, 'com.openbank.catalog.revision_published', 1, ?, " +
                "'{}'::jsonb, '{}'::jsonb, ?) ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            val now = FIXTURE_TIME
            statement.setObject(1, INTEREST_EVENT_ID)
            statement.setObject(2, INTEREST_REVISION_ID)
            statement.setObject(3, now)
            statement.setObject(4, now)
            statement.executeUpdate()
        }
    }

    /**
     * Immutable published revision of the offering mapped to the seeded CURRENT_PERSONAL product (prod-003),
     * shaped like the lossless v1 projection a deposit account is priced from today: a `productType`, the
     * embedded v1 document carrying fee `f1`'s identity and waiver rule, and the fee amount as a v2 price
     * component under the code the catalog derives from `f1`. Consumed by billing-service's pinned-revision
     * Pact (ADR-0341); the revision id is FIXED because the Pact declares its by-id path as a literal.
     */
    fun publishedLegacyDepositRevisionExists() = dataSource.connection.use { connection ->
        val offeringId = connection.prepareStatement(
            "SELECT default_offering_id FROM bank_v1_product_mapping WHERE product_id = ?",
        ).use { statement ->
            statement.setObject(1, UUID.nameUUIDFromBytes("openbank-product:prod-003".toByteArray()))
            statement.executeQuery().use { rows ->
                check(rows.next()) { "CURRENT_PERSONAL (prod-003) has no v1 mapping; the seed did not run" }
                rows.getObject(1, UUID::class.java)
            }
        }
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1000, ?, 1, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, BILLING_LEGACY_REVISION_ID)
            statement.setObject(2, offeringId)
            statement.setString(3, LEGACY_SCHEMA_ID)
            statement.setString(4, BILLING_LEGACY_REVISION_CONTENT)
            statement.setObject(5, OffsetDateTime.parse("2026-01-01T00:00:00Z"))
            statement.setString(6, "pact-billing-author")
            statement.setString(7, "pact-billing-checker")
            statement.setString(8, "published v1-projected deposit fixture")
            statement.setString(9, "b".repeat(64))
            statement.setObject(10, FIXTURE_TIME)
            statement.setObject(11, FIXTURE_TIME)
            statement.executeUpdate()
        }
    }

    /**
     * ADR-0405 D6: exactly one CZ offering whose PUBLISHED revision declares the protected-account
     * capability, for account-service's `GET /api/v2/qualifying-offerings`. Inserted as rows, like
     * every published fixture here: the CZ jurisdiction pack is a `design` pack, which the publish
     * path refuses, and this state describes the catalog after that refusal is lifted.
     */
    fun publishedProtectedAccountOfferingQualifies() = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "INSERT INTO catalog_specifications " +
                "(id, code, schema_id, schema_version, created_at, lock_version) VALUES (?, ?, ?, 1, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PROTECTED_SPECIFICATION_ID)
            statement.setString(2, "PACT_PROTECTED_ACCOUNT")
            statement.setString(3, PROTECTED_SCHEMA_ID)
            statement.setObject(4, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO catalog_offerings (id, specification_id, code, market, lock_version) " +
                "VALUES (?, ?, ?, '{\"countries\":[\"CZ\"]}'::jsonb, 0) ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PROTECTED_OFFERING_ID)
            statement.setObject(2, PROTECTED_SPECIFICATION_ID)
            statement.setString(3, "PACT_PROTECTED_ACCOUNT")
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 1, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PROTECTED_REVISION_ID)
            statement.setObject(2, PROTECTED_OFFERING_ID)
            statement.setString(3, PROTECTED_SCHEMA_ID)
            statement.setString(4, PROTECTED_REVISION_CONTENT)
            statement.setObject(5, LOAN_FIXTURE_TIME)
            statement.setString(6, "pact-protected-author")
            statement.setString(7, "pact-protected-checker")
            statement.setString(8, "published protected-account fixture")
            statement.setString(9, "e".repeat(64))
            statement.setObject(10, LOAN_FIXTURE_TIME)
            statement.setObject(11, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
    }

    /** Published loan revision consumed by lending before an application is persisted. */
    fun publishedPricedLoanRevisionExists() = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "INSERT INTO catalog_specifications " +
                "(id, code, schema_id, schema_version, created_at, lock_version) VALUES (?, ?, ?, 2, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, LOAN_SPECIFICATION_ID)
            statement.setString(2, "PACT_PRICED_LOAN")
            statement.setString(3, LOAN_SCHEMA_ID)
            statement.setObject(4, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
        insertOffering(connection, LOAN_OFFERING_ID, LOAN_SPECIFICATION_ID, "PACT_PRICED_LOAN_OFFERING")
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 2, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, LOAN_REVISION_ID)
            statement.setObject(2, LOAN_OFFERING_ID)
            statement.setString(3, LOAN_SCHEMA_ID)
            statement.setString(4, LOAN_REVISION_CONTENT)
            statement.setObject(5, LOAN_FIXTURE_TIME)
            statement.setString(6, "pact-loan-author")
            statement.setString(7, "pact-loan-checker")
            statement.setString(8, "published priced loan fixture")
            statement.setString(9, "b".repeat(64))
            statement.setObject(10, LOAN_FIXTURE_TIME)
            statement.setObject(11, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
    }

    /** Synthetic published DIP revision with two immutable, role-qualified approvals. */
    fun publishedPensionStrategyApprovalsExist() = dataSource.connection.use { connection ->
        val content = mapper.readTree(PENSION_REVISION_CONTENT)
        val approvalDigest = pensionApprovalDigest(content)
        connection.prepareStatement(
            "INSERT INTO catalog_specifications " +
                "(id, code, schema_id, schema_version, created_at, lock_version) VALUES (?, ?, ?, 2, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PENSION_SPECIFICATION_ID)
            statement.setString(2, "PACT_PENSION_DIP_STRATEGY")
            statement.setString(3, PENSION_SCHEMA_ID)
            statement.setObject(4, PENSION_FIXTURE_TIME)
            statement.executeUpdate()
        }
        insertOffering(connection, PENSION_OFFERING_ID, PENSION_SPECIFICATION_ID, "PACT_PENSION_DIP_OFFERING")
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "effective_to, maker_id, checker_id, reason, content_hash, approval_digest, " +
                "created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 2, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PENSION_REVISION_ID)
            statement.setObject(2, PENSION_OFFERING_ID)
            statement.setString(3, PENSION_SCHEMA_ID)
            statement.setString(4, PENSION_REVISION_CONTENT)
            statement.setObject(5, OffsetDateTime.parse("2026-10-01T00:00:00Z"))
            statement.setObject(6, OffsetDateTime.parse("2026-11-01T00:00:00Z"))
            statement.setString(7, "pact-pension-maker")
            statement.setString(8, "pact-pension-checker")
            statement.setString(9, "independently reviewed DIP strategy fixture")
            statement.setString(10, catalogJson.sha256(content))
            statement.setString(11, approvalDigest)
            statement.setObject(12, PENSION_FIXTURE_TIME)
            statement.setObject(13, PENSION_FIXTURE_TIME)
            statement.executeUpdate()
        }
        listOf("LEGAL_COUNSEL", "PRODUCT_OWNER").forEachIndexed { index, role ->
            connection.prepareStatement(
                "INSERT INTO catalog_revision_role_approvals " +
                    "(id, revision_id, role, issuer, subject, digest, reason, approved_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
            ).use { statement ->
                statement.setObject(1, if (index == 0) PENSION_LEGAL_APPROVAL_ID else PENSION_PRODUCT_APPROVAL_ID)
                statement.setObject(2, PENSION_REVISION_ID)
                statement.setString(3, role)
                statement.setString(4, "pact-fixture")
                statement.setString(5, "pact-$role")
                statement.setString(6, approvalDigest)
                statement.setString(7, "independent $role review")
                statement.setObject(8, OffsetDateTime.parse("2026-10-08T${10 + index}:00:00Z"))
                statement.executeUpdate()
            }
        }
    }

    /** ADR-0341: a published pension-savings v2 revision a fund pins; its fee schedule is 0.80 percent. */
    fun publishedPensionFundFeeRevisionExists() = dataSource.connection.use { connection ->
        connection.prepareStatement(
            "INSERT INTO catalog_specifications " +
                "(id, code, schema_id, schema_version, created_at, lock_version) VALUES (?, ?, ?, 2, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, FUND_FEE_SPECIFICATION_ID)
            statement.setString(2, "PACT_PENSION_FUND_FEE")
            statement.setString(3, PENSION_SCHEMA_ID)
            statement.setObject(4, PENSION_FIXTURE_TIME)
            statement.executeUpdate()
        }
        insertOffering(connection, FUND_FEE_OFFERING_ID, FUND_FEE_SPECIFICATION_ID, "PACT_PENSION_FUND_FEE_OFFERING")
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 2, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, FUND_FEE_REVISION_ID)
            statement.setObject(2, FUND_FEE_OFFERING_ID)
            statement.setString(3, PENSION_SCHEMA_ID)
            statement.setString(4, FUND_FEE_REVISION_CONTENT)
            statement.setObject(5, OffsetDateTime.parse("2026-10-01T00:00:00Z"))
            statement.setString(6, "pact-fund-fee-maker")
            statement.setString(7, "pact-fund-fee-checker")
            statement.setString(8, "published pension fund fee fixture")
            statement.setString(9, "b".repeat(64))
            statement.setObject(10, PENSION_FIXTURE_TIME)
            statement.setObject(11, PENSION_FIXTURE_TIME)
            statement.executeUpdate()
        }
    }

    private fun pensionApprovalDigest(content: JsonNode) = catalogJson.sha256(
        mapper.createObjectNode().apply {
            put("offeringId", PENSION_OFFERING_ID.toString())
            put("revisionId", PENSION_REVISION_ID.toString())
            put("revisionNumber", 0)
            put("schemaId", PENSION_SCHEMA_ID)
            put("schemaVersion", 2)
            put("effectiveFrom", "2026-10-01T00:00:00Z")
            put("effectiveTo", "2026-11-01T00:00:00Z")
            set<JsonNode>("content", content)
        },
    )

    /**
     * A consumed OPEN permit under an approved FOS grant for account-service's passport receipt and
     * context Pact. Rows are inserted directly with FIXED ids (the Pact pins all six lookup fields);
     * the admission path itself is exercised by `PassportPermitFenceTest`. Idempotent for replays.
     */
    fun consumedAccountPassportPermitExists() = dataSource.connection.use { connection ->
        insertSpecification(connection, PASSPORT_SPECIFICATION_ID, "PACT_PASSPORT_ACCOUNT")
        connection.prepareStatement(
            "INSERT INTO catalog_offerings (id, specification_id, code, market, lock_version) " +
                "VALUES (?, ?, 'PACT_PASSPORT_OFFERING', '{\"countries\":[\"SK\"]}'::jsonb, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PASSPORT_OFFERING_ID)
            statement.setObject(2, PASSPORT_SPECIFICATION_ID)
            statement.executeUpdate()
        }
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, effective_from, " +
                "maker_id, checker_id, reason, content_hash, created_at, updated_at, lock_version) " +
                "VALUES (?, ?, 1, ?, 1, 'PUBLISHED', CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PASSPORT_REVISION_ID)
            statement.setObject(2, PASSPORT_OFFERING_ID)
            statement.setString(3, SCHEMA_ID)
            statement.setString(4, REVISION_CONTENT)
            statement.setObject(5, LOAN_FIXTURE_TIME)
            statement.setString(6, "pact-passport-author")
            statement.setString(7, "pact-passport-checker")
            statement.setString(8, "published passport account fixture")
            statement.setString(9, "c".repeat(64))
            statement.setObject(10, LOAN_FIXTURE_TIME)
            statement.setObject(11, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
        insertPassportGrantAndConsumedPermit(connection)
    }

    private fun insertPassportGrantAndConsumedPermit(connection: Connection) {
        connection.prepareStatement(
            "INSERT INTO passport_grants (id, bank_id, establishment_id, host_country, mode, offering_id, " +
                "channel, customer_segment, pack_set_digest, evidence_ref, proposed_by, approved_by, " +
                "approved_at, approval_reason, effective_from, effective_until, home_country) " +
                "VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', ?, 'synthetic-proof', ?, ?, ?, " +
                "'synthetic approval', ?, ?, 'CZ') ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PASSPORT_GRANT_ID)
            statement.setObject(2, PASSPORT_BANK_ID)
            statement.setObject(3, PASSPORT_ESTABLISHMENT_ID)
            statement.setObject(4, PASSPORT_OFFERING_ID)
            statement.setString(5, PASSPORT_PACK.digest)
            statement.setObject(6, UUID.fromString("0191c0de-0000-7000-8000-00000000c007"))
            statement.setObject(7, UUID.fromString("0191c0de-0000-7000-8000-00000000c008"))
            statement.setObject(8, LOAN_FIXTURE_TIME)
            statement.setObject(9, LOAN_FIXTURE_TIME)
            statement.setObject(10, OffsetDateTime.parse("2099-01-01T00:00:00Z"))
            statement.executeUpdate()
        }
        insertApprovedCountryPackManifest(connection)
        check(verifyStoredCountryPack(connection, PASSPORT_PACK.digest))
        connection.prepareStatement(
            "INSERT INTO passport_account_permits (id, grant_id, operation, operation_id, party_id, " +
                "product_revision_id, binding_digest, expires_at, consumed_at) " +
                "VALUES (?, ?, 'OPEN', ?, ?, ?, ?, ?, ?) ON CONFLICT (operation, operation_id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, UUID.fromString("0191c0de-0000-7000-8000-00000000c009"))
            statement.setObject(2, PASSPORT_GRANT_ID)
            statement.setObject(3, PASSPORT_CONSUMED_OPERATION_ID)
            statement.setObject(4, PASSPORT_PARTY_ID)
            statement.setObject(5, PASSPORT_REVISION_ID)
            statement.setString(6, "c".repeat(64))
            statement.setObject(7, OffsetDateTime.parse("2026-01-01T00:01:00Z"))
            statement.setObject(8, LOAN_FIXTURE_TIME)
            statement.executeUpdate()
        }
        // Live subject evidence lets the admit interaction issue and consume its own permit; a
        // re-replay finds that permit consumed and recovers the same receipt (204 again).
        connection.prepareStatement(
            "INSERT INTO passport_grant_subject_evidence (grant_id, party_id, evidence_ref, valid_until) " +
                "VALUES (?, ?, 'synthetic-proof', ?) ON CONFLICT (grant_id, party_id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PASSPORT_GRANT_ID)
            statement.setObject(2, PASSPORT_PARTY_ID)
            statement.setObject(3, OffsetDateTime.parse("2099-01-01T00:00:00Z"))
            statement.executeUpdate()
        }
    }

    private fun insertApprovedCountryPackManifest(connection: Connection) {
        connection.prepareStatement(
            "INSERT INTO country_pack_manifests (id, bank_id, establishment_id, host_country, mode, offering_id, " +
                "channel, customer_segment, digest, snapshot, proposed_by, approved_by, approved_at, effective_from, " +
                "effective_until, approved_snapshot_hash, signature_key_id, signature_algorithm, signature_value, " +
                "signing_input_profile, pack_references_verified) VALUES (?, ?, ?, 'SK', 'FOS', ?, 'WEB', 'RETAIL', " +
                "?, ?, ?, ?, ?, ?, NULL, " +
                "encode(public.digest(convert_to(?, 'UTF8'), 'sha256'), 'hex'), ?, ?, ?, ?, TRUE) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, PASSPORT_GRANT_ID)
            statement.setObject(2, PASSPORT_BANK_ID)
            statement.setObject(3, PASSPORT_ESTABLISHMENT_ID)
            statement.setObject(4, PASSPORT_OFFERING_ID)
            statement.setString(5, PASSPORT_PACK.digest)
            statement.setString(6, PASSPORT_PACK.snapshot)
            statement.setObject(7, UUID.fromString("0191c0de-0000-7000-8000-00000000c007"))
            statement.setObject(8, UUID.fromString("0191c0de-0000-7000-8000-00000000c008"))
            statement.setObject(9, LOAN_FIXTURE_TIME)
            statement.setObject(10, PASSPORT_PACK.manifest.envelope.effectiveFrom.atOffset(ZoneOffset.UTC))
            statement.setString(11, PASSPORT_PACK.snapshot)
            statement.setString(12, PASSPORT_PACK.manifest.signature!!.keyId)
            statement.setString(13, PASSPORT_PACK.manifest.signature!!.algorithm)
            statement.setString(14, PASSPORT_PACK.manifest.signature!!.value)
            statement.setString(15, PASSPORT_PACK.manifest.signature!!.signingInputProfile)
            statement.executeUpdate()
        }
    }

    /** The pact-pinned operation id is never admitted by any fixture; assert it before the 404 replays. */
    fun noConsumedPassportPermitExists() = dataSource.connection.use { connection ->
        connection.prepareStatement("SELECT count(*) FROM passport_account_permits WHERE operation_id = ?")
            .use { statement ->
                statement.setObject(1, PASSPORT_UNADMITTED_OPERATION_ID)
                statement.executeQuery().use { rows ->
                    rows.next()
                    check(rows.getInt(1) == 0) { "the unadmitted Pact operation has a permit" }
                }
            }
    }

    private fun insertSpecification(connection: Connection, id: UUID, code: String) {
        connection.prepareStatement(
            "INSERT INTO catalog_specifications " +
                "(id, code, schema_id, schema_version, created_at, lock_version) VALUES (?, ?, ?, 1, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, id)
            statement.setString(2, code)
            statement.setString(3, SCHEMA_ID)
            statement.setObject(4, OffsetDateTime.now())
            statement.executeUpdate()
        }
    }

    private fun insertOffering(connection: Connection, id: UUID, specificationId: UUID, code: String) {
        connection.prepareStatement(
            "INSERT INTO catalog_offerings (id, specification_id, code, market, lock_version) " +
                "VALUES (?, ?, ?, '{}'::jsonb, 0) ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            statement.setObject(1, id)
            statement.setObject(2, specificationId)
            statement.setString(3, code)
            statement.executeUpdate()
        }
    }

    private fun insertDraft(connection: Connection, id: UUID, offeringId: UUID, makerId: String) {
        connection.prepareStatement(
            "INSERT INTO catalog_revisions " +
                "(id, offering_id, revision_no, schema_id, schema_version, state, content, maker_id, " +
                "created_at, updated_at, lock_version) VALUES (?, ?, 1, ?, 1, 'DRAFT', CAST(? AS jsonb), ?, ?, ?, 0) " +
                "ON CONFLICT (id) DO NOTHING",
        ).use { statement ->
            val now = OffsetDateTime.now()
            statement.setObject(1, id)
            statement.setObject(2, offeringId)
            statement.setString(3, SCHEMA_ID)
            statement.setString(4, REVISION_CONTENT)
            statement.setString(5, makerId)
            statement.setObject(6, now)
            statement.setObject(7, now)
            statement.executeUpdate()
        }
    }

    private fun deleteRevisionsForOffering(connection: Connection, offeringId: UUID) {
        connection.prepareStatement("DELETE FROM catalog_revisions WHERE offering_id = ?").use { statement ->
            statement.setObject(1, offeringId)
            statement.executeUpdate()
        }
    }

    private companion object {
        const val SCHEMA_ID = "org.openbank.insurance.term-life"
        const val DEPOSIT_SCHEMA_ID = "org.openbank.banking.deposit"
        const val LEGACY_SCHEMA_ID = "org.openbank.banking.legacy-product"
        val BILLING_LEGACY_REVISION_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000b111")
        const val BILLING_LEGACY_REVISION_CONTENT =
            """{"name":{"en":"Billing pact v1 deposit"},"attributes":{"productType":"CURRENT","currency":"CZK","legacyDocument":"{\"fees\":[{\"id\":\"f1\",\"name\":\"Monthly maintenance\",\"type\":\"MONTHLY\",\"amount\":150.0,\"currency\":\"CZK\",\"waivable\":false}]}"},"prices":[{"code":"FEE_F1_3F524CDC07A11D7C6220","kind":"AMOUNT","value":"150.00","currency":"CZK","unit":"monthly","cadence":"MONTHLY","taxTreatment":"UNSPECIFIED"}],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        val OFFERING_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000001")
        val DRAFT_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000002")
        val UPDATE_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000003")
        val PUBLISH_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000004")
        val DRAFT_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000001")
        val UPDATE_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000002")
        val PUBLISH_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000003")
        val UPDATE_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000001")
        val PUBLISH_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000002")
        val INTEREST_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000010")
        val INTEREST_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000010")
        val INTEREST_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000010")
        val INTEREST_EVENT_ID: UUID = UUID.fromString("40000000-0000-0000-0000-000000000010")
        val LOAN_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000011")
        val LOAN_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000011")
        val LOAN_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000011")
        val PENSION_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000084")
        val PENSION_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000084")
        val PENSION_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000084")
        val PENSION_LEGAL_APPROVAL_ID: UUID = UUID.fromString("40000000-0000-0000-0000-000000000084")
        val PENSION_PRODUCT_APPROVAL_ID: UUID = UUID.fromString("40000000-0000-0000-0000-000000000085")
        const val PENSION_SCHEMA_ID = "org.openbank.retirement.pension-savings"
        val FUND_FEE_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000341")
        val FUND_FEE_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000341")
        val FUND_FEE_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000341")
        const val FUND_FEE_REVISION_CONTENT =
            """{"name":{"en":"Pact fund fee"},"attributes":{"productLine":"DIP","jurisdictionPackId":"CZ/DIP","fundStrategy":"DYNAMIC","reviewStatus":"LEGAL_AND_COMMERCIAL_REVIEWED","instrumentClasses":["BOND_FUNDS"],"feeSchedule":{"managementFeeAnnualPercent":"0.80","performanceFeePercent":"0"}},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        val PENSION_FIXTURE_TIME: OffsetDateTime = OffsetDateTime.parse("2026-10-08T09:00:00Z")
        const val PENSION_REVISION_CONTENT =
            """{"name":{"en":"Pact DIP strategy"},"attributes":{"productLine":"DIP","jurisdictionPackId":"CZ/DIP","fundStrategy":"DYNAMIC","reviewStatus":"LEGAL_AND_COMMERCIAL_REVIEWED","instrumentClasses":["BOND_FUNDS","EQUITY_FUNDS"]},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        val FIXTURE_TIME: OffsetDateTime = OffsetDateTime.parse("2027-01-01T00:00:00Z")
        val PASSPORT_SPECIFICATION_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c00a")
        val PASSPORT_OFFERING_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c00b")
        val PASSPORT_GRANT_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c001")
        val PASSPORT_CONSUMED_OPERATION_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c002")
        val PASSPORT_UNADMITTED_OPERATION_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c0ff")
        val PASSPORT_PARTY_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c003")
        val PASSPORT_REVISION_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c004")
        val PASSPORT_BANK_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c005")
        val PASSPORT_ESTABLISHMENT_ID: UUID = UUID.fromString("0191c0de-0000-7000-8000-00000000c006")
        val PASSPORT_PACK = canonicalCountryPack(
            CountryPackFixtureScope(PASSPORT_BANK_ID, PASSPORT_ESTABLISHMENT_ID, offering = PASSPORT_OFFERING_ID),
        )
        val LOAN_FIXTURE_TIME: OffsetDateTime = OffsetDateTime.parse("2026-01-01T00:00:00Z")
        const val REVISION_CONTENT =
            """{"name":{"en":"Term life"},"attributes":{"coverage":{"amount":"100000","currency":"EUR"},"termYears":20,"premiumModel":"CALCULATED"},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        const val INTEREST_REVISION_CONTENT =
            """{"name":{"en":"Interest pact deposit"},"attributes":{"currency":"EUR","productType":"SAVINGS","interest":{"rateType":"FIXED","dayCount":"ACT_365","payoutFrequency":"MONTHLY","annualRate":"0.012345678901234567"}},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        const val LOAN_SCHEMA_ID = "org.openbank.banking.loan"
        const val PROTECTED_SCHEMA_ID = "org.openbank.banking.statutory-protection"
        val PROTECTED_SPECIFICATION_ID: UUID = UUID.fromString("10000000-0000-0000-0000-000000000405")
        val PROTECTED_OFFERING_ID: UUID = UUID.fromString("20000000-0000-0000-0000-000000000405")
        val PROTECTED_REVISION_ID: UUID = UUID.fromString("30000000-0000-0000-0000-000000000405")
        const val PROTECTED_REVISION_CONTENT =
            """{"name":{"en":"Protected account"},"attributes":{"currency":"CZK","capability":"legal.protected-account","features":{"debitCard":true,"overdraft":false,"onlineBanking":true},"accountingClass":"CUSTOMER_DEPOSIT_DEMAND","regulatoryClass":{"finrepInstrument":"DEPOSITS_OVERNIGHT","counterpartySector":"HOUSEHOLDS"}},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
        const val LOAN_REVISION_CONTENT =
            """{"name":{"en":"Lending pact loan"},"attributes":{"productType":"INSTALLMENT_LOAN","currency":"EUR","tenorMonths":12,"amortizationMethod":"ANNUITY","nominalAnnualRate":"0.0699","accrualBasis":"ACT_365","allocationOrder":["INTEREST","PRINCIPAL"],"minPrincipalAmount":"1000","maxPrincipalAmount":"50000"},"prices":[],"eligibility":[],"relationships":[],"documentCodes":[]}"""
    }
}
