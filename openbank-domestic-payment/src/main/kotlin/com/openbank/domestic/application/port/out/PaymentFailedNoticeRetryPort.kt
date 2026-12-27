// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import java.util.UUID

/**
 * Takes over a "payment failed" notice whose recipient could not be resolved or that
 * could not be handed over, and keeps trying to send it.
 */
interface PaymentFailedNoticeRetryPort {
    /** Blocks on a remote call: call it off the event loop. Repeating it for one payment changes nothing. */
    fun schedule(paymentId: UUID)
}
