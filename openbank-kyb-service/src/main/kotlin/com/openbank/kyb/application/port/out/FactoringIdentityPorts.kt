// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.kyb.application.port.out

import com.openbank.kyb.domain.model.BusinessOnboardingCase
import java.util.UUID

/** Do not use the initiator/signer index or silently take the newest of two entity matches. */
fun interface FactoringCases {
    suspend fun uniqueEntityCase(partyId: UUID): BusinessOnboardingCase?
}

/** No party-service PII crosses this port. Absence and mismatch deny, transport failures propagate. */
fun interface FactoringPartyCheck {
    suspend fun matchesActiveEntity(partyId: UUID, ico: String, soleTrader: Boolean): Boolean
}
