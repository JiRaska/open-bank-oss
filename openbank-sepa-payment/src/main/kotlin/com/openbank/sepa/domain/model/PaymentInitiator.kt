// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.domain.model

/** Who created a payment: the login account, and the person behind it when the token named one. */
data class PaymentInitiator(val account: String, val personId: String?)
