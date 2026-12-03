// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.calendar

import com.openbank.account.application.port.out.CourtNoticeVerificationPort
import com.openbank.account.domain.model.protectedaccount.NoticeVerification
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/**
 * Fail-closed stand-in: the inbound data-box store lives in the legal-process service, which is
 * not on main yet (#18064). Until it is, every notice is UNVERIFIED, so with
 * `openbank.protected-account.require-verified-notice=true` (the production default) no protected
 * account can be opened on a self-attested notice.
 */
@ApplicationScoped
class UnverifiedCourtNoticeAdapter : CourtNoticeVerificationPort {
    override suspend fun verify(
        sourceMessageId: String,
        courtReference: String,
        debtorPartyId: UUID,
    ): NoticeVerification = NoticeVerification.UNVERIFIED
}
