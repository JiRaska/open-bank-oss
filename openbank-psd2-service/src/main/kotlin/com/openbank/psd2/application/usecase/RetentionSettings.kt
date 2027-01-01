// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * What the retention job may do (ADR-0118, #15016). Deleting needs two deliberate values: `enabled` exactly
 * `true` and `dry-run` exactly `false`. Everything else, a typing error included, deletes nothing. The period
 * may be longer than the five years of `governance.yaml`, never shorter.
 */
@ApplicationScoped
class RetentionSettings(
    @ConfigProperty(name = "openbank.retention.psd2.enabled", defaultValue = "false")
    private val enabledValue: String,
    @ConfigProperty(name = "openbank.retention.psd2.dry-run", defaultValue = "true")
    private val dryRunValue: String,
    @ConfigProperty(name = "openbank.retention.psd2.retention-years", defaultValue = "5")
    val years: Int,
    @ConfigProperty(name = "openbank.retention.psd2.batch-size", defaultValue = "500")
    val batchSize: Int,
    @ConfigProperty(name = "openbank.retention.psd2.max-batches-per-run", defaultValue = "100")
    val maxBatches: Int,
) {
    init {
        require(years in MIN_YEARS..MAX_YEARS) {
            "openbank.retention.psd2.retention-years must be between $MIN_YEARS and $MAX_YEARS"
        }
        require(batchSize > 0) { "openbank.retention.psd2.batch-size must be positive" }
        require(maxBatches > 0) { "openbank.retention.psd2.max-batches-per-run must be positive" }
    }

    val counts: Boolean get() = enabledValue == "true"

    val deletes: Boolean get() = counts && dryRunValue == "false"

    private companion object {
        const val MIN_YEARS = 5
        const val MAX_YEARS = 30
    }
}
