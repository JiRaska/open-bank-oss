// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.rest

import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.authz.Principal
import com.openbank.libs.authz.ResourceRef
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.governance.StaffIdentity
import com.openbank.libs.security.StaffIdentities
import com.openbank.operationalresilience.application.RegimeEvaluationAuthorization
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.infrastructure.security.EntityGrantLookup
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.jwt.JsonWebToken

@ApplicationScoped
class RegimeAuthorization(
    private val identity: SecurityIdentity,
    private val pdp: PolicyDecisionPoint,
    private val grants: EntityGrantLookup,
) : RegimeEvaluationAuthorization {
    override suspend fun requireEvaluate(scope: EvaluationScope): String =
        requireNotNull(requireAllowed(scope, "evaluate").person)

    override suspend fun requireRead(scope: EvaluationScope) {
        requireAllowed(scope, "read")
    }

    suspend fun requireAllowed(scope: EvaluationScope, action: String): StaffIdentity {
        val jwt = (identity.principal as? JsonWebToken)
            ?.takeIf { ServiceAccountIdentity.isHumanStaff(identity) && !identity.isAnonymous }
        val staff = StaffIdentities.from(jwt)
        val person = staff.person ?: throw AccessDenied()
        val granted = grants.isGranted(person, scope.entityId)
        val query = AuthzQuery(
            Principal(
                requireNotNull(jwt).subject,
                "HUMAN",
                identity.roles.sorted(),
                mapOf("person_id" to person),
                serviceAccount = false,
            ),
            "operationalResilienceRegime.$action",
            ResourceRef("operationalResilienceEntity", scope.entityId),
            mapOf(
                "establishment_id" to scope.establishmentId,
                "arrangement_id" to scope.arrangementId,
                "strong_auth" to staff.strongAuth,
                "entity_grant_valid" to granted,
            ),
        )
        if (!granted || !pdp.allow(query).allow) throw AccessDenied()
        return staff
    }
}
