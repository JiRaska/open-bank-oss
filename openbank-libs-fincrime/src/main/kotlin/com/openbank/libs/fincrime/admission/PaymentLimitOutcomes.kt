// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.fincrime.admission

/**
 * What a rail learns when it asks to reserve a payment against the account's limits (ADR-0374 D5).
 *
 * [BYPASSED] means the check is switched off or does not apply. [UNAVAILABLE] is neither permission
 * to send nor a reason to refuse.
 */
enum class PaymentLimitAnswer { BYPASSED, RESERVED, REFUSED, UNAVAILABLE }

/** What a rail tells account-service once the fate of a reserved payment is known. */
enum class PaymentLimitSettlement { CONFIRM, RELEASE }
