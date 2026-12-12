// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application.port.`in`

import com.openbank.agent.domain.proposal.RouteOutcome
import java.util.UUID

/**
 * Inbound port: hand an ACCEPTED `security-finding` proposal to the ADR-0404 router. Separate from
 * the disposition path: it only reads the queue and fires the hand-off, so it does not touch the
 * money-path-adjacent decide logic.
 */
interface RouteApprovedFindingUseCase {
    fun route(proposalId: UUID): RouteOutcome
}
