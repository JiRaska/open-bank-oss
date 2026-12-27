// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.domain.model.PaymentInitiator
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity

/** Who creates a payment with this request, from the verified identity only: no header or body field names them. */
internal fun SecurityIdentity.initiator(): PaymentInitiator =
    PaymentInitiator(account = principal.name, personId = StaffIdentities.personOf(this))
