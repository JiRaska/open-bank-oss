// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.vulnintel.infrastructure.rest

import com.openbank.vulnintel.domain.VulnIntelRunResult
import com.openbank.vulnintel.infrastructure.schedule.VulnIntelRunner
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType

/** Operator trigger for one run, bound by the same limits as the cron (runs_per_day, kill switch, tokens). */
@Path("/api/v1/vuln-intel-watcher")
@Produces(MediaType.APPLICATION_JSON)
class VulnIntelResource(private val runner: VulnIntelRunner) {
    @POST
    @Path("/run")
    @RolesAllowed("ROLE_OPERATOR", "ROLE_ADMIN")
    suspend fun trigger(): VulnIntelRunResult = runner.runOnce("operator")
}
