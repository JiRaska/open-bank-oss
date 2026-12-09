// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.out.HoldRepository
import com.openbank.balance.application.port.out.LedgerPermitPort
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.LegalProceedingsRepository
import com.openbank.balance.application.port.out.LegalReleaseRepository
import com.openbank.balance.application.port.out.ProvisionalParameterAlarm
import com.openbank.balance.application.usecase.LegalDisbursementReleaseService
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.application.usecase.LegalFundsSettings
import com.openbank.balance.domain.legal.EffectivePeriod
import com.openbank.balance.domain.legal.UnseizableAmountSchedule
import com.openbank.libs.domain.calendar.AccountingClock
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.config.ConfigMapping
import io.smallrye.config.WithDefault
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.Optional

/**
 * The CZ jurisdiction-pack parameters this service reads (ADR-0395 D6). The values mirror
 * `openbank-libs/governance/legal-process/CZ.json`, including each period's verification state:
 * an unverified period is never applied; a date no verified period covers falls back to the
 * nearest verified value, flagged provisional (see [ProtectedAmount]).
 */
@ConfigMapping(prefix = "openbank.balance.legal")
interface LegalFundsConfig {
    @WithDefault("300")
    fun permitTtlSeconds(): Long

    @WithDefault("86400")
    fun holdTtlSeconds(): Long

    /** Reporting grace after permit expiry before an unbooked authorisation is operator-releasable. */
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
        registry: MeterRegistry,
        proceedings: LegalProceedingsRepository,
    ): LegalFundsService = LegalFundsService(
        proceedings = proceedings,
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
        alarm = provisionalAlarm(registry),
    )

    @Produces
    @ApplicationScoped
    fun legalDisbursementReleaseService(
        repo: LegalFundsRepository,
        release: LegalReleaseRepository,
        holds: HoldRepository,
        balances: BalanceUseCase,
        ledger: LedgerPermitPort,
        clock: Clock,
    ): LegalDisbursementReleaseService = LegalDisbursementReleaseService(repo, release, holds, balances, ledger, clock)

    /**
     * A protected amount derived without a verified parameter for its date is still applied
     * (the debtor keeps protection) but counted and logged, so `BalanceLegalParameterProvisional`
     * pages someone to verify the pack.
     */
    private fun provisionalAlarm(registry: MeterRegistry): ProvisionalParameterAlarm {
        val counter = registry.counter(PROVISIONAL_METRIC)
        val log = Logger.getLogger(LegalFundsConfiguration::class.java)
        return ProvisionalParameterAlarm { _, date, amount ->
            counter.increment()
            log.warnf(
                "Protected amount %s for an order delivered %s derived from the nearest VERIFIED pack value: " +
                    "verify the pack",
                amount.toPlainString(),
                date,
            )
        }
    }

    companion object {
        const val PROVISIONAL_METRIC = "openbank.balance.legal.parameter.provisional"
    }

    private fun period(p: LegalFundsConfig.Period) =
        EffectivePeriod(p.validFrom(), p.validTo().orElse(null), p.value(), p.verified())
}
