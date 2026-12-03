// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.calendar

import com.openbank.account.application.port.out.AccountSnapshot
import com.openbank.account.application.port.out.EnforcementRestrictionPort
import com.openbank.account.domain.model.AccountStatus
import jakarta.enterprise.context.ApplicationScoped

/**
 * Interim, fail-closed reading: any FROZEN account counts as restricted. The shared restriction
 * model (openbank-libs-restriction, #18037) is not on main yet; once it is, this adapter reads the
 * enforcement-scoped restriction instead of the coarse status. Over-approximating is the safe
 * direction — a frozen non-enforcement account merely needs a court-designated notice.
 */
@ApplicationScoped
class AccountStatusEnforcementRestrictionAdapter : EnforcementRestrictionPort {
    override fun isUnderEnforcement(account: AccountSnapshot): Boolean = account.status == AccountStatus.FROZEN
}
