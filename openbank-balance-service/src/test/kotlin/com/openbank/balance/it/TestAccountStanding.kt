// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.it

import com.openbank.balance.application.port.out.AccountStandingPort
import io.quarkus.arc.profile.IfBuildProfile
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Test standing for credit ITs. The real client would call account-service, which these
 * tests do not run. Default is creditable so existing credit cases keep their previous
 * answer; a case that needs a refusal or an unreadable standing records that first.
 */
@Alternative
@Priority(1)
@IfBuildProfile("test")
@ApplicationScoped
class TestAccountStanding : AccountStandingPort {
    override suspend fun mayCredit(accountId: UUID): Boolean? = when (answers[accountId]) {
        Answer.REFUSED -> false
        Answer.UNAVAILABLE -> null
        Answer.CREDITABLE, null -> true
    }

    enum class Answer { CREDITABLE, REFUSED, UNAVAILABLE }

    companion object {
        val answers = ConcurrentHashMap<UUID, Answer>()
    }
}
