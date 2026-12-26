// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.rest

import com.openbank.audit.domain.model.AuditEntry

/**
 * What a customer sees of the trail about themselves: their own actions and the plain life of their
 * products, each under a neutral category.
 *
 * [CATEGORIES] is an allowlist, and the query filters by it before the page is cut. An event type
 * added later is absent until it is listed. Who acted and which system recorded the entry are the same
 * for every row. Auditors read the complete trail on the auditor routes.
 */
internal object CustomerAccessLogView {
    const val SOURCE = "openbank"
    const val SUBJECT = "CUSTOMER"

    val CATEGORIES: Map<String, String> = buildMap {
        category("PROFILE", "PARTY_CREATED", "PARTY_UPDATED", "CUSTOMER_REGISTERED")
        category(
            "CONSENT",
            "party.consent.marketing-updated",
            "ConsentGranted",
            "ConsentRevoked",
            "ConsentExpired",
        )
        category("PRIVACY_REQUEST", "party.gdpr-export", "party.gdpr-portability-export")
        category(
            "ACCOUNT",
            "AccountCreated",
            "CUSTOMER_ACCOUNT_OPENED",
            "CUSTOMER_TERM_DEPOSIT_OPENED",
        )
        category(
            "PAYMENT",
            "CUSTOMER_PAYMENT_INITIATED",
            "CUSTOMER_TRANSFER_INITIATED",
            "CUSTOMER_POCKET_CONVERTED",
            "CUSTOMER_POCKET_EXCHANGED",
            "STANDING_ORDER_CREATED",
        )
        category("LOAN", "LOAN_APPLICATION_SUBMITTED")
        category("DEVICE", "SCA_DEVICE_ENROLLED")
    }

    fun row(entry: AuditEntry): Map<String, String?> = mapOf(
        "eventType" to CATEGORIES.getValue(entry.eventType),
        "aggregateType" to SUBJECT,
        "actorType" to null,
        "sourceService" to SOURCE,
        "occurredAt" to entry.occurredAt.toString(),
    )

    private fun MutableMap<String, String>.category(name: String, vararg eventTypes: String) {
        eventTypes.forEach { put(it, name) }
    }
}
