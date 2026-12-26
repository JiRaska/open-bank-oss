// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval

private const val CUT_SUMMARY_LENGTH = 1024
private const val CUT_MARK = '…'

/**
 * Whether this record was issued by a release that shortened its summary: those stored exactly
 * [CUT_SUMMARY_LENGTH] characters ending in [CUT_MARK]. Its approver could not see the whole request.
 */
internal fun PendingApproval.hasCutSummary(): Boolean =
    summary?.let { it.length == CUT_SUMMARY_LENGTH && it.endsWith(CUT_MARK) } ?: false
