// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.application.port.out

import com.fasterxml.jackson.databind.JsonNode
import java.util.UUID

interface LendingOfficerReadPort {
    fun dossier(applicationId: UUID): JsonNode
}
