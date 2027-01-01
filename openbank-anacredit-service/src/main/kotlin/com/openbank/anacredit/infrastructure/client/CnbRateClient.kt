// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.client

import com.openbank.anacredit.application.port.out.EurRatePort
import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.libs.domain.calendar.BusinessCalendar
import com.openbank.libs.domain.calendar.BusinessDayConvention
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.math.MathContext
import java.time.Instant
import java.time.LocalDate

/** `GET /api/v1/fx/rates/{base}/{quote}`; with `source=CNB` and `asOf` it is the fixing of that day. */
@RegisterRestClient(configKey = "fx-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(OidcClientRequestReactiveFilter::class)
@Path("/api/v1/fx")
@Produces(MediaType.APPLICATION_JSON)
interface CnbRateRestClient {

    @GET
    @Path("/rates/{base}/{quote}")
    fun rate(
        @PathParam("base") base: String,
        @PathParam("quote") quote: String,
        @QueryParam("source") source: String,
        @QueryParam("asOf") asOf: String,
    ): Uni<CnbRateResponse>
}

/** [validFrom] is the start of the day the fixing was published for. */
data class CnbRateResponse(val midRate: BigDecimal, val validFrom: Instant)

/**
 * The fixing quotes every currency in CZK, so another currency goes through CZK.
 *
 * The central bank publishes on Czech working days and a fixing stays valid until the next one, so a month
 * that ends on a weekend or a holiday uses the last working day's. fx-service keeps a fixing for three days
 * only: asked for 31 March 2024 (Easter Sunday) it would answer 404.
 */
@ApplicationScoped
class CnbEurRateAdapter(@RestClient private val client: CnbRateRestClient) : EurRatePort {

    override suspend fun eurPerUnit(currency: String, asOf: LocalDate): BigDecimal? {
        if (currency == EUR) return BigDecimal.ONE
        val fixingDay = BusinessCalendar.certis().roll(asOf, BusinessDayConvention.PRECEDING)
        val czkPerEur = fixing(EUR, fixingDay) ?: return null
        val czkPerUnit = if (currency == CZK) BigDecimal.ONE else fixing(currency, fixingDay) ?: return null
        return czkPerUnit.divide(czkPerEur, MathContext.DECIMAL64)
    }

    /** Null when fx has no fixing published for [day]; an older one that is still valid is not that day's. */
    private suspend fun fixing(currency: String, day: LocalDate): BigDecimal? {
        val answer = readSource(SOURCE) {
            try {
                listOf(client.rate(currency, CZK, "CNB", day.toString()).awaitSuspending())
            } catch (e: WebApplicationException) {
                if (e.response?.status != NOT_FOUND) throw e
                emptyList()
            }
        }.firstOrNull()?.takeIf { it.validFrom == day.atStartOfDay(AccountingClock.BANK_ZONE).toInstant() }
        if (answer != null && answer.midRate.signum() <= 0) throw unusable(SOURCE, "a $currency fixing is not positive")
        return answer?.midRate
    }

    private companion object {
        const val SOURCE = "fx"
        const val EUR = "EUR"
        const val CZK = "CZK"
        const val NOT_FOUND = 404
    }
}
