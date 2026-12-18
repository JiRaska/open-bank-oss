// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.account.infrastructure.elevation

import com.openbank.libs.authz.RemoteAdminElevation
import io.quarkus.security.identity.AuthenticationRequestContext
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.identity.SecurityIdentityAugmentor
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant

/**
 * ADR-0406 slice 2: an ADMIN reaches protected-account actions only while legal-process holds a
 * live elevation for their verified `sub`. The roles come from that server-side record (asked over
 * this service's own machine identity), never from a header or a token claim. Fail closed:
 * flag off, not a human ADMIN, no record, a record for someone else, expired, or legal-process
 * unreachable ⇒ the identity is returned untouched, and an ADMIN holds no legal role.
 */
@ApplicationScoped
class AdminElevationAugmentor(
    private val settings: AdminElevationSettings,
    private val verifier: AdminElevationVerifier,
) : SecurityIdentityAugmentor {
    /** Replaced only by tests that need to move time past an expiry. */
    internal var clock: Clock = Clock.systemUTC()

    override fun augment(identity: SecurityIdentity, context: AuthenticationRequestContext): Uni<SecurityIdentity> {
        if (!RemoteAdminElevation.eligible(settings.enabled, identity)) return Uni.createFrom().item(identity)
        val subject = RemoteAdminElevation.subject(identity) ?: return Uni.createFrom().item(identity)
        return verifier.live(subject)
            .map { RemoteAdminElevation.elevate(identity, it, Instant.now(clock)) }
            .onFailure().recoverWithItem { e ->
                log.warnf(
                    "admin elevation unverifiable (legal-process unreachable?), not elevating: %s",
                    e.javaClass.simpleName,
                )
                identity
            }
    }

    private companion object {
        val log: Logger = Logger.getLogger(AdminElevationAugmentor::class.java)
    }
}
