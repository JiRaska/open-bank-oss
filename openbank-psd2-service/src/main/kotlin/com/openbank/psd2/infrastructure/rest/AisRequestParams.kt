// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.openbank.psd2.application.usecase.Psd2RequestFormatException
import com.openbank.psd2.domain.model.BookingStatus
import java.net.InetAddress
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** Query parameters shared by both AIS flavours; a malformed value is a 400 in the `tppMessages` envelope. */
internal object AisRequestParams {

    fun date(name: String, value: String?): LocalDate? = try {
        value?.let(LocalDate::parse)
    } catch (e: DateTimeParseException) {
        throw Psd2RequestFormatException("$name must be an ISO 8601 date", e)
    }

    /**
     * Whether the TPP states that the PSU is asking now. Absent means no; anything but a literal IP
     * address is an error, so a filler value cannot pass for a PSU. Never resolves a name.
     */
    fun psuPresent(psuIpAddress: String?): Boolean {
        if (psuIpAddress == null) return false
        if (!isIpLiteral(psuIpAddress)) {
            throw Psd2RequestFormatException("PSU-IP-Address must be an IPv4 or IPv6 address")
        }
        return true
    }

    // ofLiteral does no lookup, but it also takes short IPv4 forms ("1") and scoped or bracketed IPv6.
    private fun isIpLiteral(value: String): Boolean = (DOTTED_QUAD.matches(value) || IPV6_CHARS.matches(value)) &&
        runCatching { InetAddress.ofLiteral(value) }.isSuccess

    private val DOTTED_QUAD = Regex("""(0|[1-9]\d{0,2})(\.(0|[1-9]\d{0,2})){3}""")
    private val IPV6_CHARS = Regex("""(?=.*:)[0-9A-Fa-f:.]{2,45}""")

    fun bookingStatus(value: String?): BookingStatus = when (value?.lowercase()) {
        null, "booked" -> BookingStatus.BOOKED
        "pending" -> BookingStatus.PENDING
        "both" -> BookingStatus.BOTH
        else -> throw Psd2RequestFormatException("bookingStatus must be booked, pending or both")
    }
}
