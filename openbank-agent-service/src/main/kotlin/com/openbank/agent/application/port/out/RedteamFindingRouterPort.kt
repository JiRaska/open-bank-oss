// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application.port.out

import com.openbank.agent.domain.proposal.RoutedFinding

/**
 * Outbound port: fire the ADR-0404 git-native hand-off for an accepted finding. The adapter decides
 * the transport (a GitHub `repository_dispatch` that drives the router workflow). Fail-closed: when
 * routing is not configured, [dispatch] returns false and sends nothing — it must NEVER fall back
 * to any public channel of its own.
 */
interface RedteamFindingRouterPort {
    /** @return true when the hand-off was dispatched; false when routing is not configured. */
    fun dispatch(finding: RoutedFinding): Boolean
}
