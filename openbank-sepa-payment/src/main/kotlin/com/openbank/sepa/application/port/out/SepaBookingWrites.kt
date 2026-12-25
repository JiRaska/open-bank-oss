// SPDX-License-Identifier: Apache-2.0
package com.openbank.sepa.application.port.out

import com.openbank.sepa.domain.model.SepaPayment
import java.time.Instant

interface SepaBookingWrites {
    /**
     * Commits PROCESSING on the scheme's acceptance. [dueAt] starts the booking clock: the acceptance
     * itself, or the time of the submission when an acceptance recorded earlier is finished later.
     */
    suspend fun acceptForBooking(payment: SepaPayment, outbox: SepaPaymentOutboxMessage, dueAt: Instant): SepaPayment
}
