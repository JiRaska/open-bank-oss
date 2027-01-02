// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.port.out

/**
 * The IFRS 9 stage codes of lending's reporting API that finrep can place in a template. Lending owns the
 * vocabulary; the clients reject any other code, so a new stage fails a report instead of leaving it short.
 */
object LoanStage {
    const val STAGE_1 = "STAGE_1"
    const val STAGE_2 = "STAGE_2"
    const val STAGE_3 = "STAGE_3"

    val KNOWN = setOf(STAGE_1, STAGE_2, STAGE_3)
}
