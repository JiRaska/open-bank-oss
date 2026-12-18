// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.config

import com.openbank.transaction.application.port.out.RecordOnlyPolicy
import com.openbank.transaction.domain.model.RecordOnlyProducer
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/**
 * `require-journal-origin` defaults to false: flipped only after interest and billing both send
 * `origin` (ADR-0392). `factoring-accounts` is the comma-separated closed set of synthetic pockets
 * factoring may record against; absent or empty means none.
 */
@ApplicationScoped
class ConfiguredRecordOnlyPolicy(
    @ConfigProperty(name = "openbank.transaction.record-only.require-journal-origin", defaultValue = "false")
    private val requireJournalOrigin: Boolean,
    @ConfigProperty(name = "openbank.transaction.record-only.factoring-accounts")
    factoringAccounts: Optional<List<String>>,
) : RecordOnlyPolicy {
    // Parsed at construction, so a malformed id fails loudly instead of matching nothing.
    private val factoringPockets: Set<UUID> =
        factoringAccounts.orElse(emptyList()).map { UUID.fromString(it.trim()) }.toSet()

    override fun requireJournalOrigin(): Boolean = requireJournalOrigin

    override fun mayRecordAgainst(producer: RecordOnlyProducer, accountId: UUID): Boolean =
        !producer.syntheticOnly || accountId in factoringPockets
}
