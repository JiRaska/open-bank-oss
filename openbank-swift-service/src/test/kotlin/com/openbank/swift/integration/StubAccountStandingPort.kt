// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.swift.application.port.out.AccountStandingPort
import com.openbank.swift.application.port.out.DebtorStanding
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Every `@QuarkusTest` boots without account-service, and the MT103 debtor check fails closed. This
 * stub answers ALLOWED unless a test says otherwise, per account or for all. Enabled globally by
 * `@Priority`, like [ClearSanctionsScreeningPort].
 */
@Alternative
@Priority(1)
@ApplicationScoped
class StubAccountStandingPort : AccountStandingPort {
    override suspend fun debtorStanding(accountId: UUID): DebtorStanding {
        calls.incrementAndGet()
        return answers[accountId]?.invoke() ?: everyAccount
    }

    companion object {
        val answers = ConcurrentHashMap<UUID, () -> DebtorStanding>()
        val calls = AtomicInteger()

        @Volatile
        var everyAccount = DebtorStanding.ALLOWED
    }
}
