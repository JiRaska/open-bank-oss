// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.application.usecase.LegalFundsSettings
import com.openbank.balance.domain.legal.EffectivePeriod
import com.openbank.balance.domain.legal.UnseizableAmountSchedule
import com.openbank.libs.domain.calendar.AccountingClock
import io.smallrye.config.ConfigMapping
import io.smallrye.config.WithDefault
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.Optional

/**
 * The CZ jurisdiction-pack parameters this service reads (ADR-0395 D6). The values mirror
 * `openbank-libs/governance/legal-process/CZ.json`, including each period's verification state:
 * an unverified period is refused at use, never silently applied.
 */
@ConfigMapping(prefix = "openbank.balance.legal")
interface LegalFundsConfig {
    @WithDefault("300")
    fun permitTtlSeconds(): Long

    @WithDefault("86400")
    fun holdTtlSeconds(): Long

    /** How long after permit expiry an unbooked authorisation is voided (booking-event lag). */
    @WithDefault("3600")
    fun expiryGraceSeconds(): Long

    fun cz(): Pack

    interface Pack {
        fun currency(): String

        fun unseizableMultiple(): List<Period>

        fun subsistenceMinimum(): List<Period>
    }

    interface Period {
        fun validFrom(): LocalDate

        fun validTo(): Optional<LocalDate>

        fun value(): BigDecimal

        @WithDefault("false")
        fun verified(): Boolean
    }
}

@ApplicationScoped
class LegalFundsConfiguration {
    @Produces
    @ApplicationScoped
    fun legalFundsService(
        config: LegalFundsConfig,
        repo: LegalFundsRepository,
        ledger: LedgerPermitPort,
        balances: BalanceUseCase,
        clock: Clock,
        accountingClock: AccountingClock,
    ): LegalFundsService = LegalFundsService(
        repo = repo,
        ledger = ledger,
        balances = balances,
        schedule = UnseizableAmountSchedule(
            config.cz().unseizableMultiple().map(::period),
            config.cz().subsistenceMinimum().map(::period),
            config.cz().currency(),
        ),
        settings = LegalFundsSettings(config.permitTtlSeconds(), config.holdTtlSeconds(), config.expiryGraceSeconds()),
        clock = clock,
        accountingClock = accountingClock,
    )

    private fun period(p: LegalFundsConfig.Period) = EffectivePeriod(p.validFrom(), p.validTo().orElse(null), p.value(), p.verified())
}
