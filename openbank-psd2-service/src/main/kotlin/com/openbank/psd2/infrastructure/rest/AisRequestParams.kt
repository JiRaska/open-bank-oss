// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.openbank.psd2.application.usecase.Psd2RequestFormatException
import com.openbank.psd2.domain.model.BookingStatus
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Query parameters shared by both AIS flavours; a malformed value is a 400 in the `tppMessages` envelope. */
internal object AisRequestParams {

    fun date(name: String, value: String?): LocalDate? = try {
        value?.let(LocalDate::parse)
    } catch (e: DateTimeParseException) {
        throw Psd2RequestFormatException("$name must be an ISO 8601 date", e)
    }

    fun bookingStatus(value: String?): BookingStatus = when (value?.lowercase()) {
        null, "booked" -> BookingStatus.BOOKED
        "pending" -> BookingStatus.PENDING
        "both" -> BookingStatus.BOTH
        else -> throw Psd2RequestFormatException("bookingStatus must be booked, pending or both")
    }
}
