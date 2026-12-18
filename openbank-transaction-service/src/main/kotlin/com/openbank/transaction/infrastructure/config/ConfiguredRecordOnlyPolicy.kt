// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.config

import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.out.RecordOnlyPolicy
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.TransactionType
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.Optional
import java.util.UUID

/**
 * `require-journal-origin` defaults to false: flipped only after interest and billing both send
 * `origin` (ADR-0392). `factoring-bindings` is the comma-separated closed set of `TYPE:account` pairs
 * factoring may record, for example `CREDIT:<seller>,DEBIT:<debtor>`; absent or blank means none.
 *
 * One malformed pair also means none. Without a pair every new factoring record gets a retryable 503,
 * counted as `producer_not_configured`; interest and billing, which share this bean, go on. An ERROR naming
 * the property and the bad entries is logged at boot (@Startup). A request outside valid pairs is a final
 * 422 `type_not_allowed`.
 */
@Startup
@ApplicationScoped
class ConfiguredRecordOnlyPolicy(
    @ConfigProperty(name = "openbank.transaction.record-only.require-journal-origin", defaultValue = "false")
    private val requireJournalOrigin: Boolean,
    @ConfigProperty(name = "openbank.transaction.record-only.factoring-bindings")
    factoringBindings: Optional<List<String>>,
) : RecordOnlyPolicy {
    private val log = Logger.getLogger(ConfiguredRecordOnlyPolicy::class.java)

    private val factoringPairs: Set<Pair<UUID, TransactionType>> = parse(factoringBindings.orElse(emptyList()))

    override fun requireJournalOrigin(): Boolean = requireJournalOrigin

    override fun isConfigured(producer: RecordOnlyProducer): Boolean =
        !producer.syntheticOnly || factoringPairs.isNotEmpty()

    override fun mayRecord(
        producer: RecordOnlyProducer,
        accountId: UUID,
        type: TransactionType,
        side: PocketSide,
    ): Boolean = !producer.syntheticOnly || (type.name == side.name && (accountId to type) in factoringPairs)

    private fun parse(bindings: List<String>): Set<Pair<UUID, TransactionType>> {
        val parsed = bindings.filter { it.isNotBlank() }.associateWith { runCatching { parseBinding(it) } }
        val malformed = parsed.filterValues { it.isFailure }.keys
        if (malformed.isEmpty()) return parsed.values.map { it.getOrThrow() }.toSet()
        log.errorf(
            "openbank.transaction.record-only.factoring-bindings has malformed entries %s: factoring records are unavailable",
            malformed,
        )
        return emptySet()
    }

    private fun parseBinding(binding: String): Pair<UUID, TransactionType> {
        val type = TransactionType.valueOf(binding.substringBefore(':').trim())
        require(type in RecordOnlyProducer.FACTORING.allowedTypes) { "factoring may not record $type" }
        return UUID.fromString(binding.substringAfter(':').trim()) to type
    }
}
