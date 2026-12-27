// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.rest

import com.openbank.vulnintel.application.port.VulnIntelStatePort
import com.openbank.vulnintel.domain.LastRun
import com.openbank.vulnintel.domain.RecordedFinding
import com.openbank.vulnintel.domain.VulnIntelRunResult
import com.openbank.vulnintel.infrastructure.config.VulnIntelConfig
import com.openbank.vulnintel.infrastructure.schedule.VulnIntelRunner
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType

/**
 * What the agent found, and whether it is looking at all: an empty [findings] means "nothing to
 * report" only together with a recent successful [lastRun].
 */
data class VulnIntelReport(val enabled: Boolean, val lastRun: LastRun?, val findings: List<RecordedFinding>)

@Path("/api/v1/vuln-intel-watcher")
@Produces(MediaType.APPLICATION_JSON)
class VulnIntelResource(
    private val runner: VulnIntelRunner,
    private val state: VulnIntelStatePort,
    private val config: VulnIntelConfig,
) {
    /** Which CVE runs in which image is reconnaissance material: the roles of `vulns:detail` only. */
    @GET
    @Path("/findings")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun findings(): VulnIntelReport = VulnIntelReport(
        config.enabled() && !runner.service.killed,
        state.lastRun(),
        state.recordedFindings(MAX_FINDINGS),
    )

    /** Operator trigger for one run, bound by the same limits as the cron (runs_per_day, kill switch, tokens). */
    @POST
    @Path("/run")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun trigger(): VulnIntelRunResult = runner.runOnce("operator")

    private companion object {
        const val MAX_FINDINGS = 200
    }
}
