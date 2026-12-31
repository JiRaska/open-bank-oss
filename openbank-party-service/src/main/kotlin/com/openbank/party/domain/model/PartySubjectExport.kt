// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

import java.time.Instant

/**
 * What the data subject receives under GDPR Art. 15 (ADR-0118 §6).
 *
 * Every section is an allowlist: a field reaches the subject only when it is named here, so a
 * field added to a model or by another service later stays out until somebody adds it on purpose.
 * The set of sections is fixed.
 *
 * Staff read [PartyGdprExport], the complete record, on a separate audited route.
 */
data class PartySubjectExport(
    val party: Party,
    val documents: List<PartyDocument>,
    /** Null when the card service did not answer: the section is then named in `missingSections`. */
    val cards: List<Map<String, Any?>>?,
    val declaration: PartyAmlProfile?,
    val exportedAt: Instant,
) {
    fun toResponse(): Map<String, Any?> = linkedMapOf(
        "gdprArticle" to "15",
        "subject" to party.subjectView() +
            mapOf("kycStatus" to party.customerKycStatus, "nextStep" to party.customerNextStep),
        "documents" to documents.map { it.subjectView() },
        "declaration" to declaration.subjectView(),
        "cards" to cards?.map { subjectCard(it) },
        "missingSections" to listOfNotNull("cards".takeIf { cards == null }),
        "notice" to NOTICE,
        "exportedAt" to exportedAt,
    )

    companion object {
        /** One standing sentence. */
        val NOTICE: Map<String, String> = mapOf(
            "en" to "Access to some categories of data may be restricted by law; this sentence is the same for " +
                "every customer, and you can ask the bank or the data protection supervisory authority about " +
                "your rights.",
            "cs" to "Přístup k některým kategoriím údajů může omezovat zákon; tato věta je pro všechny " +
                "klienty stejná a na svá práva se můžete zeptat banky nebo dozorového úřadu pro ochranu osobních údajů.",
        )

        /** How a card ended: its end of life or the customer's own closure. Any other value is left empty. */
        val SHOWN_CLOSED_REASONS = setOf(
            "SINGLE_USE_CONSUMED",
            "VALIDITY_EXPIRED",
            "LOST_OR_STOLEN",
            "CUSTOMER_CANCEL",
        )

        /** Reasons the customer gives when blocking a card. Any other value is left empty. */
        val SHOWN_BLOCKED_REASONS = setOf("LOST_OR_STOLEN", "CUSTOMER_REQUEST")

        private val CARD_FIELDS = listOf(
            "id", "accountId", "productCode", "cardType", "network", "maskedPan", "cardholderName",
            "embossedName", "expiryDate", "status", "dailyLimitMinorUnits", "monthlyLimitMinorUnits",
            "currency", "deliveryAddress", "contactlessEnabled", "onlineEnabled", "atmEnabled",
            "abroadEnabled", "delegated", "activatedAt", "createdAt", "expiresAt",
        )

        /** Upstream card fields are JSON scalars; never forward a nested object or array. */
        private fun Any?.asCardScalar(): Any? = when (this) {
            is String, is Boolean, is Number -> this
            else -> null
        }

        private fun subjectCard(card: Map<String, Any?>): Map<String, Any?> =
            CARD_FIELDS.associateWith { card[it].asCardScalar() } +
                ("blockedReason" to (card["blockedReason"] as? String)?.takeIf { it in SHOWN_BLOCKED_REASONS }) +
                ("closedReason" to (card["closedReason"] as? String)?.takeIf { it in SHOWN_CLOSED_REASONS })
    }
}

/**
 * The overall verification state shown to the customer; [customerNextStep] says what to do.
 * customer-edge applies the same mapping.
 */
val Party.customerKycStatus: KycStatus
    get() = when (status) {
        PartyStatus.CLOSED, PartyStatus.MERGED -> KycStatus.NOT_STARTED
        PartyStatus.ACTIVE -> KycStatus.APPROVED
        PartyStatus.SUSPENDED -> KycStatus.IN_PROGRESS
        PartyStatus.PENDING_KYC -> KycStatus.EXPIRED.takeIf { it == kycStatus } ?: KycStatus.IN_PROGRESS
    }

/** What the customer does next; null when there is nothing to do. */
val Party.customerNextStep: String?
    get() = NEXT_STEP_CONTACT_BANK.takeIf { status == PartyStatus.SUSPENDED }

const val NEXT_STEP_CONTACT_BANK = "CONTACT_BANK"

/** The person's own data: what they supplied, their contact data and their choices. */
fun Party.subjectView(): Map<String, Any?> = linkedMapOf(
    "id" to id,
    "partyType" to partyType,
    "status" to status,
    "legalName" to legalName,
    "tradingName" to tradingName,
    "dateOfBirth" to dateOfBirth,
    "nationality" to nationality,
    "taxId" to taxId,
    "registrationNumber" to registrationNumber,
    "registrationCountry" to registrationCountry,
    "legalForm" to legalForm,
    "email" to email,
    "phone" to phone,
    "discoverable" to discoverable,
    "address" to address?.subjectView(),
    "consentGdpr" to consentGdpr,
    "consentCapturedAt" to consentCapturedAt,
    "consentMarketing" to consentMarketing,
    "consentMarketingUpdatedAt" to consentMarketingUpdatedAt,
    "createdAt" to createdAt,
)

fun Address.subjectView(): Map<String, Any?> = linkedMapOf(
    "line1" to line1,
    "line2" to line2,
    "city" to city,
    "postalCode" to postalCode,
    "countryCode" to countryCode,
)

fun PartyDocument.subjectView(): Map<String, Any?> = linkedMapOf(
    "documentType" to documentType,
    "documentNumber" to documentNumber,
    "issuingCountry" to issuingCountry,
    "expiryDate" to expiryDate,
    "verifiedAt" to verifiedAt,
    "createdAt" to createdAt,
)

/** The customer's own answers. */
private fun PartyAmlProfile?.subjectView(): Map<String, Any?> {
    val d = this?.declaration
    return linkedMapOf(
        "declaredAt" to this?.declaredAt,
        "purpose" to d?.purposes?.sorted(),
        "purposeNote" to d?.purposeNote,
        "incomeSources" to d?.incomeSources?.sorted(),
        "incomeNote" to d?.incomeNote,
        "occupation" to d?.occupation,
        "occupationNote" to d?.occupationNote,
        "expectedMonthlyTurnover" to d?.expectedMonthlyTurnover,
        "cashIntensive" to d?.cashIntensive,
        "politicallyExposed" to d?.pep?.isPep,
        "politicallyExposedCategory" to d?.pep?.category,
        "politicallyExposedDetail" to d?.pep?.detail,
        "taxResidencies" to d?.taxResidencies?.map { mapOf("country" to it.country, "tin" to it.tin) },
        "usPerson" to d?.usPerson,
    )
}
