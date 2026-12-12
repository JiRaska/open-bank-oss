// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped

/** Bounded operation names only: no case, party, evidence, jurisdiction or assignee dimensions. */
@ApplicationScoped
internal class LegalCaseMetrics(private val registry: MeterRegistry) {
    fun operation(operation: LegalCaseOperation) {
        counter(OPERATIONS, operation).increment()
    }

    fun conflict(operation: LegalCaseOperation) {
        counter(CONFLICTS, operation).increment()
    }

    private fun counter(name: String, operation: LegalCaseOperation): Counter =
        Counter.builder(name).tag("operation", operation.name.lowercase()).register(registry)

    private companion object {
        const val OPERATIONS = "openbank.legal.case.operations"
        const val CONFLICTS = "openbank.legal.case.conflicts"
    }
}
