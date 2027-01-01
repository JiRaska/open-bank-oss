// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.workflow

import io.temporal.activity.ActivityInterface
import java.util.UUID

/** The step of [SepaCustomerNoticeWorkflow]. */
@ActivityInterface
interface SepaCustomerNoticeActivities {
    /**
     * Tells the owner of the debtor account that the payment was rejected. Fails, and is repeated, while the
     * owner cannot be read. Does nothing for a payment that is not REJECTED,
     * or that was rejected by a screening or AML decision.
     */
    fun notifyPaymentRejected(paymentId: UUID)
}
