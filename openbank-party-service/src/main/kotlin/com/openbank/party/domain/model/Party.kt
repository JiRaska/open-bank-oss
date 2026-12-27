// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

import java.time.Instant
import java.util.UUID

enum class PartyType { INDIVIDUAL, SOLE_TRADER, COMPANY, TRUST }

/**
 * Origin classification of a party. Synthetic parties are bank-owned canaries, never an
 * alternative customer type: they must still traverse the same control paths as customers.
 *
 * This is deliberately immutable in [Party]. Turning an existing customer into a synthetic
 * record (or the reverse) would falsify historical regulatory projections and taint lineage.
 * ADR-0252.
 */
enum class PartyClassification { CUSTOMER, SYNTHETIC }

/**
 * [CLOSED] and [MERGED] are both terminal, and deliberately distinct (ADR-0179): CLOSED is written
 * only by GDPR Art. 17 erasure, which anonymizes PII; MERGED retires a duplicate identity and
 * preserves everything, pointing at the survivor via [Party.mergedIntoPartyId].
 */
enum class PartyStatus { PENDING_KYC, ACTIVE, SUSPENDED, CLOSED, MERGED }
enum class DocumentType { NATIONAL_ID, PASSPORT, DRIVING_LICENCE, COMPANY_REGISTRATION, TAX_ID }
enum class DocumentScanStatus { PENDING, CLEAN, INFECTED }

data class Party(
    val id: UUID,
    val partyType: PartyType,
    val classification: PartyClassification = PartyClassification.CUSTOMER,
    val status: PartyStatus,
    val legalName: String,
    val tradingName: String?,
    val dateOfBirth: String?,
    val nationality: String?,
    /**
     * Set on a party being created and in the Art. 15 export only. A party read from the repository
     * always has null here, whether or not a tax id is stored (#16898): see `PartyRepository.revealTaxId`.
     */
    val taxId: String?,
    val registrationNumber: String?,
    /** ADR-0284: register legal-form code (ARES `pravniForma`, ISO 20275 ELF, …) for a COMPANY/SOLE_TRADER; null for a person. */
    val legalForm: String? = null,
    /** ADR-0284: ISO 3166-1 alpha-2 of the register that issued [registrationNumber]. */
    val registrationCountry: String? = null,
    val email: String,
    val phone: String?,
    /** Pay-to-phone findability. Opt-in — see [PhoneDirectory]. */
    val discoverable: Boolean = false,
    val address: Address?,
    val kycStatus: KycStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    val keycloakSub: String? = null,
    /** AML screening outcome — the second key of the KYC+AML activation gate. */
    val amlStatus: AmlStatus = AmlStatus.NOT_SCREENED,
    /** ADR-0072: HMAC-SHA256(pepper, canonical_rc) blind index — null if no RČ or non-Czech. */
    val rcBlindIndex: String? = null,
    val rcIndexKeyVersion: Int? = null,
    /**
     * Onboarding consent capture (mobile app "Agreement" step). Null = not asked / not answered
     * (e.g. operator-created parties). `consentCapturedAt` is stamped whenever either value is
     * present, giving a minimal "when was this consent given" audit trail — it does NOT version
     * the consent text itself; that's a follow-up if the wording needs to change over time.
     */
    val consentGdpr: Boolean? = null,
    val consentMarketing: Boolean? = null,
    val consentCapturedAt: Instant? = null,
    /**
     * Stamped whenever [consentMarketing] changes AFTER onboarding (Profile screen toggle).
     * Null until the customer changes it post-onboarding — [consentCapturedAt] alone covers
     * the original onboarding-time value.
     */
    val consentMarketingUpdatedAt: Instant? = null,
    /**
     * ADR-0179: the surviving party this one was merged into. Non-null iff [status] is
     * [PartyStatus.MERGED] — the DB carries the same biconditional as a CHECK constraint.
     */
    val mergedIntoPartyId: UUID? = null,
    /**
     * Derived from the current personal AML profile ([PartyAmlProfile]); `parties` is the source
     * of truth other services (kyb for business onboarding) read these four facts from. Null /
     * false until the person has declared a profile.
     */
    val pepFlag: Boolean = false,
    val pepCategory: String? = null,
    val fatcaStatus: String? = null,
    val crsStatus: String? = null,
) {
    /**
     * Whether a personal AML profile has been declared. A declaration always writes
     * [fatcaStatus], and nothing else does, so a null [fatcaStatus] means "never declared".
     */
    val amlProfileDeclared: Boolean get() = fatcaStatus != null

    /**
     * The PEP fact as a reader may rely on it: `true` whenever the stored flag is set (a screening
     * may set it before any declaration), `false` ONLY once a declaration said "not a PEP", and
     * `null` — unknown — otherwise. The stored column defaults to false, so exposing it raw would
     * present a person who was never asked as a known non-PEP, and a reader (kyb) would then skip
     * the PEP question for them.
     */
    val knownPepFlag: Boolean? get() = when {
        pepFlag -> true
        amlProfileDeclared -> false
        else -> null
    }
}

data class Address(
    val line1: String,
    val line2: String?,
    val city: String,
    val postalCode: String,
    val countryCode: String,
)

enum class KycStatus { NOT_STARTED, IN_PROGRESS, APPROVED, REJECTED, EXPIRED }

enum class AmlStatus { NOT_SCREENED, CLEARED, BLOCKED }

data class PartyDocument(
    val id: UUID,
    val partyId: UUID,
    val documentType: DocumentType,
    val documentNumber: String,
    val issuingCountry: String,
    val expiryDate: String?,
    val verifiedAt: Instant?,
    val createdAt: Instant,
)

/**
 * A saved payee (uložený příjemce) — a transfer recipient the customer chose to remember so a
 * future payment can start from a tap instead of re-typing the IBAN. Pure convenience data, NOT
 * an authorisation input: sending money to it still goes through the paying account-service's
 * full SCA + Verification-of-Payee path exactly as if the IBAN had been typed fresh. Mirrors the
 * mobile app's own device-local `Payee`/`SavedPayees` shape and rules field-for-field (name/iban/
 * bic, dedup-by-normalised-IBAN, cap 30, newest-first) — this is the server side of the SAME
 * feature (TOP-10 #5, server-synced saved payees), not a new one.
 */
data class Payee(
    val id: UUID,
    val partyId: UUID,
    val name: String,
    val iban: String,
    val bic: String?,
    val createdAt: Instant,
)

data class PartyDocumentFile(
    val id: UUID,
    val partyId: UUID,
    val documentType: DocumentType,
    val fileName: String?,
    val mimeType: String,
    val content: ByteArray,
    val uploadedAt: java.time.Instant,
    val scanStatus: DocumentScanStatus = DocumentScanStatus.PENDING,
    val contentSha256: String? = null,
    val scannedAt: Instant? = null,
    val scanSignature: String? = null,
)
