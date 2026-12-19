// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.integration

import com.openbank.finrep.application.port.inbound.GetFinrepTemplateQuery
import com.openbank.finrep.application.port.inbound.GetXbrlCsvPreflightQuery
import com.openbank.finrep.application.usecase.FinrepService
import com.openbank.finrep.application.usecase.XbrlCsvPreflightService
import com.openbank.finrep.domain.model.BalanceVerdict
import com.openbank.finrep.domain.model.FinrepCell
import com.openbank.finrep.domain.model.FinrepTemplate
import com.openbank.finrep.domain.model.XbrlCsvBlocker
import com.openbank.finrep.domain.model.XbrlCsvPreflight
import com.openbank.finrep.domain.model.XbrlCsvPreflightState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusMock
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The template renderer and its preflight, stubbed for submission-lifecycle tests: packaging now
 * freezes the rendered figures, so the stub renders a fixed two-cell template whose preflight
 * passes unless the template id is in [blocked].
 */
object SubmissionDoubles {
    fun install(blocked: Set<String> = emptySet()) {
        val finrep = mockk<FinrepService>()
        coEvery { finrep.getTemplate(any()) } answers {
            val q = firstArg<GetFinrepTemplateQuery>()
            template(q.templateId, q.asOf)
        }
        QuarkusMock.installMockForType(finrep, FinrepService::class.java)

        val preflight = mockk<XbrlCsvPreflightService>()
        coEvery { preflight.getPreflight(any()) } answers {
            val q = firstArg<GetXbrlCsvPreflightQuery>()
            verdict(q.templateId, q.asOf, q.templateId in blocked)
        }
        every { preflight.assess(any()) } answers {
            val t = firstArg<FinrepTemplate>()
            verdict(t.templateId, t.period, t.templateId in blocked)
        }
        QuarkusMock.installMockForType(preflight, XbrlCsvPreflightService::class.java)
    }

    fun template(templateId: String, period: LocalDate) = FinrepTemplate(
        templateId = templateId,
        period = period,
        cells = listOf(
            FinrepCell("r0010", "c0010", BigDecimal("1500.00")),
            FinrepCell("r0020", "c0010", BigDecimal("-1500")),
        ),
        dataGaps = emptyList(),
        isBalanced = true,
        balanceVerdict = BalanceVerdict.AGREED_BALANCED,
    )

    private fun verdict(templateId: String, period: LocalDate, isBlocked: Boolean) = XbrlCsvPreflight(
        templateId = templateId,
        period = period,
        reportingFrameworkVersion = "4.2",
        dpmVersion = "4.2.1",
        taxonomyVersion = "4.2.0.0",
        state = if (isBlocked) XbrlCsvPreflightState.BLOCKED else XbrlCsvPreflightState.READY_FOR_RENDERING,
        blockers = if (isBlocked) listOf(XbrlCsvBlocker("INCOMPLETE_OFFICIAL_MAPPING", "gap")) else emptyList(),
    )
}
