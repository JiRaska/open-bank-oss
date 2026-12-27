// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.domestic.application.workflow.FailedStep

/** What somebody has to look at around the end of a payment. */
interface PaymentEndMetricsPort {
    /** A payment was rejected because its run had failed at [step], before anything was sent. */
    fun recordAbandonedRejected(step: FailedStep)

    /** The state of a payment that may have to be ended could not be established or written; it is tried again. */
    fun recordAbandonedCheckFailed()

    /** The owner of a rejected payment was never told. */
    fun recordNoticeGivenUp()
}
