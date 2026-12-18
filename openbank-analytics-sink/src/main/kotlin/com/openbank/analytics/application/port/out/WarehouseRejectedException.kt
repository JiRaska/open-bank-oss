// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.port.out

/**
 * The warehouse answered with an error status. The message has the status and the ClickHouse error code,
 * never the response text: it can quote the row being written, and an exception message reaches the
 * log of every retry and the headers of a dead-lettered record.
 */
class WarehouseRejectedException(val httpStatus: Int, errorCode: String?) :
    IllegalStateException("ClickHouse request failed: HTTP $httpStatus, error code ${errorCode ?: "unknown"}") {

    companion object {
        /** ClickHouse's own error number, e.g. 60 for an unknown table. */
        const val ERROR_CODE_HEADER = "X-ClickHouse-Exception-Code"
    }
}
