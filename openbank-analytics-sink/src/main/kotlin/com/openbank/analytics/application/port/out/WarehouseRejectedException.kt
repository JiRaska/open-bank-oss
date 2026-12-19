// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.port.out

import java.net.http.HttpResponse

/**
 * The warehouse answered with an error status. The message has the status and the ClickHouse error code,
 * never the response text: it can quote the row being written, and an exception message reaches the
 * log of every retry and the headers of a dead-lettered record.
 */
class WarehouseRejectedException(val httpStatus: Int, errorCode: String?) :
    IllegalStateException("ClickHouse request failed: HTTP $httpStatus, error code ${errorCode ?: "unknown"}") {

    companion object {
        private const val ERROR_CODE_HEADER = "X-ClickHouse-Exception-Code"
        private val LEADING_CODE = Regex("""^Code: (\d{1,9})\b""")

        /** ClickHouse's own error number (60 is an unknown table): the header, else a leading `Code: N`. */
        fun of(response: HttpResponse<String>): WarehouseRejectedException {
            val header = response.headers().firstValue(ERROR_CODE_HEADER).orElse(null)
            return WarehouseRejectedException(
                response.statusCode(),
                header ?: LEADING_CODE.find(response.body())?.groupValues?.get(1),
            )
        }
    }
}
