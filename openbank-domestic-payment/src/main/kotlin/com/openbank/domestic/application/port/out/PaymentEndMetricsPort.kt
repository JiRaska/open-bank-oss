// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.application.port.out

import com.openbank.domestic.application.workflow.FailedStep

/** Two ends that somebody has to look at. */
interface PaymentEndMetricsPort {
    /** A payment was rejected because its run had failed at [step], before anything was sent. */
    fun recordAbandonedRejected(step: FailedStep)

    /** The owner of a rejected payment was never told. */
    fun recordNoticeGivenUp()
}
