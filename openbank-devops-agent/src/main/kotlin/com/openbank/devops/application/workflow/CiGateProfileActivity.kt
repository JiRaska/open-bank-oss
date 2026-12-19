// SPDX-License-Identifier: AGPL-3.0-only

package com.openbank.devops.application.workflow

import com.openbank.devops.application.port.out.CiGateProfilePort
import com.openbank.devops.domain.model.CiGateProfileEvidence
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import jakarta.enterprise.context.ApplicationScoped

@ActivityInterface
interface CiGateProfileActivity {
    @ActivityMethod
    fun collectGateProfile(): CiGateProfileEvidence
}

/** Read-only evidence collection; no detector, proposal or release decision is made here. */
@ApplicationScoped
class CiGateProfileActivityImpl(private val port: CiGateProfilePort) : CiGateProfileActivity {
    override fun collectGateProfile(): CiGateProfileEvidence = runOnSafeVertxContext { port.collect() }
}
