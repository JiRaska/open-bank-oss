// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application.port.out

/** An authenticated principal and legal-entity scope must be checked at the service boundary. */
interface EntityScopeAuthorizer {
    suspend fun isAllowed(principalId: String, entityId: String, action: String): Boolean
}
