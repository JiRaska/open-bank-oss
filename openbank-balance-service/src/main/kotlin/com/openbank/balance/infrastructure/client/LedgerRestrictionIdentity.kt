// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.Optional

/**
 * Whether balance's OWN Keycloak client (`openbank-balance`, named oidc-client `ledger-restriction`)
 * has a credential (ADR-0397 D2, #16324).
 *
 * The deployed secret ref is `optional: true`, so a gitops sync that lands before the KV entry is
 * seeded boots balance normally instead of pinning it at CreateContainerConfigError. The price of
 * that is a quiet degradation, so this bean makes it loud and eager: `@Startup` (an
 * `@ApplicationScoped` bean is otherwise lazy and would warn on the first request, or never), a WARN
 * at boot, and the gauge `openbank_balance_ledger_restriction_identity_configured` (0/1) to alert on.
 * The restriction permit path then fails CLOSED: [LedgerRestrictionPermitAdapter] refuses every call
 * before it reaches the ledger, which the callers already treat as an outage (no permit, hold kept).
 */
@Startup
@ApplicationScoped
class LedgerRestrictionIdentity(
    @ConfigProperty(name = "quarkus.oidc-client.ledger-restriction.credentials.secret")
    secret: Optional<String>,
    registry: MeterRegistry,
) {
    val configured: Boolean = secret.map { it.isNotBlank() }.orElse(false)

    init {
        Gauge.builder(GAUGE, this) { if (it.configured) 1.0 else 0.0 }
            .description("1 when balance's own ledger-restriction client credential is present, 0 when absent")
            .register(registry)
        if (!configured) {
            LOG.warn(
                "ledger-restriction: no credential for Keycloak client openbank-balance " +
                    "(OIDC_M2M_CLIENT_SECRET unset) — every ledger restriction inspect/permit/revoke " +
                    "call is refused (fail closed) until it is seeded",
            )
        }
    }

    /** Throws before any ledger call when the credential is absent. */
    fun requireConfigured() {
        check(configured) { "ledger-restriction identity not configured: permit path refused (fail closed)" }
    }

    private companion object {
        const val GAUGE = "openbank.balance.ledger.restriction.identity.configured"
        val LOG: Logger = Logger.getLogger(LedgerRestrictionIdentity::class.java)
    }
}
