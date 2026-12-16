// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.legal

import com.openbank.account.application.port.out.RedesignationDeadlinePort
import com.openbank.account.domain.model.protectedaccount.RedesignationDeadline
import com.openbank.libs.legal.deadline.DeadlineAnchor
import com.openbank.libs.legal.deadline.DeadlineResult
import com.openbank.libs.legal.deadline.DeadlineSource
import com.openbank.libs.legal.deadline.LegalDeadlineEvaluator
import com.openbank.libs.legal.deadline.PackDeadline
import com.openbank.libs.legal.deadline.StatutoryLegalCalendars
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.LocalDate

/**
 * The o.s.ř. §304c(4) re-designation deadline, evaluated by the shared [LegalDeadlineEvaluator]
 * (ADR-0395 D3) so counting, calendar binding and provenance match every other legal deadline.
 *
 * The CZ jurisdiction pack (revision 2) carries NO requirement for §304c(4) today, so the rule
 * comes from configuration and its provenance says so: source `config`, verification
 * `unverified`. Default: 14 calendar days after the call, no period-end shift — the reading of the
 * statute pending legal review. Switching to `working-days-after` binds the CZ-STATUTORY calendar.
 * When the pack gains a verified requirement, read it instead of these keys.
 *
 * `@Startup` + an evaluation in `init`: a rule the evaluator cannot honour (unknown rule, bad
 * amount) stops the service from booting rather than failing the first officer's request.
 */
@Startup
@ApplicationScoped
class RedesignationDeadlineAdapter(
    @ConfigProperty(name = "openbank.protected-account.redesignation.deadline-rule", defaultValue = DEFAULT_RULE)
    rule: String,
    @ConfigProperty(name = "openbank.protected-account.redesignation.deadline-amount", defaultValue = DEFAULT_AMOUNT)
    amount: Int,
) : RedesignationDeadlinePort {
    private val evaluator = LegalDeadlineEvaluator()

    private val deadline = PackDeadline(
        rule = rule,
        anchor = ANCHOR,
        zone = ZONE,
        verification = VERIFICATION,
        calendar = StatutoryLegalCalendars.CZ_STATUTORY.takeIf { rule == LegalDeadlineEvaluator.RULE_WORKING_DAYS },
        amount = amount,
    )

    private val source = DeadlineSource(
        requirementId = REQUIREMENT_ID,
        provision = PROVISION,
        jurisdiction = JURISDICTION,
        packRevision = PACK_REVISION,
    )

    init {
        dueBy(BOOT_PROBE)
    }

    override fun dueBy(requestedOn: LocalDate): RedesignationDeadline =
        when (val result = evaluator.evaluate(deadline, source, DeadlineAnchor.OnDate(requestedOn))) {
            is DeadlineResult.Due -> RedesignationDeadline(
                dueBy = result.dueDate,
                basis = "$PROVISION ${deadline.rule} ${deadline.amount}" +
                    (deadline.calendar?.let { " $it" } ?: "") +
                    " (source=$PACK_REVISION, verification=${result.provenance.verification.wire})",
            )

            is DeadlineResult.Unsupported -> error("re-designation deadline unsupported: ${result.reason}")

            is DeadlineResult.Invalid -> error("re-designation deadline invalid: ${result.reason}")

            is DeadlineResult.CourtSetBounds -> error("re-designation deadline cannot be court-set")
        }

    private companion object {
        const val DEFAULT_RULE = LegalDeadlineEvaluator.RULE_CALENDAR_DAYS
        const val DEFAULT_AMOUNT = "14"
        const val ANCHOR = "protected-account-redesignation-call"
        const val ZONE = "Europe/Prague"
        const val VERIFICATION = "unverified"
        const val REQUIREMENT_ID = "protected-account-redesignation"
        const val PROVISION = "o.s.r. s.304c(4)"
        const val JURISDICTION = "CZ"
        const val PACK_REVISION = "config"
        val BOOT_PROBE: LocalDate = LocalDate.of(2026, 1, 5)
    }
}
