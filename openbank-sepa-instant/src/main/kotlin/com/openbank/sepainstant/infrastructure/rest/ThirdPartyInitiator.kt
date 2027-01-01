// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.rest

import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.sepainstant.application.usecase.THIRD_PARTY_KEY_PREFIX
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException

/**
 * psd2-service, paying for a PSU who approved the payment at a third party (#15016).
 *
 * It may pay from any account, because the PSU's approval is decided upstream, but only under keys
 * `psd2-payment:<uuid>`. Nobody else may use that namespace, so the key marks a payment as its own,
 * and it may read back no other. The policy admits the caller; it cannot see the key or the payment.
 */
internal object ThirdPartyInitiator {
    const val PRINCIPAL = "service-account-openbank-psd2"
    private val KEY = Regex("^$THIRD_PARTY_KEY_PREFIX[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

    fun isCaller(identity: SecurityIdentity): Boolean = ServiceAccountIdentity.isPrincipal(identity, PRINCIPAL)

    fun requireOwnKey(identity: SecurityIdentity, idempotencyKey: String) {
        val reserved = idempotencyKey.trim().startsWith(THIRD_PARTY_KEY_PREFIX)
        val permitted = if (isCaller(identity)) owns(idempotencyKey) else !reserved
        if (!permitted) throw ForbiddenException("This Idempotency-Key namespace is reserved")
    }

    fun owns(idempotencyKey: String): Boolean = KEY.matches(idempotencyKey)

    /** ROLE_API is held by every service account, so it opens an endpoint to this caller and no other. */
    fun requireStaffRoleOrCaller(identity: SecurityIdentity, roles: List<String>) {
        if (!isCaller(identity) && roles.none(identity::hasRole)) throw ForbiddenException("Caller is not permitted")
    }
}
