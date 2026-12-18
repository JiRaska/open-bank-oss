// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.config

import com.openbank.transaction.application.port.out.RecordOnlyPolicy
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.TransactionType
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/**
 * `require-journal-origin` defaults to false: flipped only after interest and billing both send
 * `origin` (ADR-0392). `factoring-bindings` is the comma-separated closed set of `TYPE:account` pairs
 * factoring may record, for example `CREDIT:<seller>,DEBIT:<debtor>`; absent or empty means none.
 */
@ApplicationScoped
class ConfiguredRecordOnlyPolicy(
    @ConfigProperty(name = "openbank.transaction.record-only.require-journal-origin", defaultValue = "false")
    private val requireJournalOrigin: Boolean,
    @ConfigProperty(name = "openbank.transaction.record-only.factoring-bindings")
    factoringBindings: Optional<List<String>>,
) : RecordOnlyPolicy {
    // Parsed at construction, so a malformed pair fails loudly instead of matching nothing.
    private val factoringPairs: Set<Pair<UUID, TransactionType>> =
        factoringBindings.orElse(emptyList()).map(::parseBinding).toSet()

    override fun requireJournalOrigin(): Boolean = requireJournalOrigin

    override fun mayRecord(producer: RecordOnlyProducer, accountId: UUID, type: TransactionType): Boolean =
        !producer.syntheticOnly || (accountId to type) in factoringPairs

    private fun parseBinding(binding: String): Pair<UUID, TransactionType> {
        val type = TransactionType.valueOf(binding.substringBefore(':').trim())
        require(type in RecordOnlyProducer.FACTORING.allowedTypes) { "factoring may not record $type" }
        return UUID.fromString(binding.substringAfter(':').trim()) to type
    }
}
