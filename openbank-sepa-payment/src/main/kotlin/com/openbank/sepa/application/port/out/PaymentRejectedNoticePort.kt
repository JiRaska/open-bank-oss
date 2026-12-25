// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.out

import java.util.UUID

/** Takes over the notice that a payment was rejected at submission, and keeps trying to send it. */
fun interface PaymentRejectedNoticePort {
    /** Blocks on a remote call: call it off the event loop. Repeating it for one payment changes nothing. */
    fun schedule(paymentId: UUID)
}
