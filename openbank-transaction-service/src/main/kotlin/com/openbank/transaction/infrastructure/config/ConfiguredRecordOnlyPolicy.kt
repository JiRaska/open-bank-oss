// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.config

import com.openbank.transaction.application.port.out.RecordOnlyPolicy
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/** Default false: flipped only after interest, billing and settlement all send `origin` (ADR-0392). */
@ApplicationScoped
class ConfiguredRecordOnlyPolicy(
    @ConfigProperty(name = "openbank.transaction.record-only.require-journal-origin", defaultValue = "false")
    private val requireJournalOrigin: Boolean,
) : RecordOnlyPolicy {
    override fun requireJournalOrigin(): Boolean = requireJournalOrigin
}
