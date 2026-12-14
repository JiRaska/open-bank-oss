// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.util.Optional

/**
 * Whether legal-process's OWN Keycloak client (`openbank-legal-process`, named oidc-client
 * `ledger-restriction`) has a credential (ADR-0397 D5, #16324) — the only identity the ledger admits
 * to `ledger.restriction.apply`.
 *
 * The deployed secret ref is `optional: true`, so a sync before the KV entry is seeded boots the
 * service instead of pinning it at CreateContainerConfigError. That degradation is made loud and
 * eager: `@Startup` (an `@ApplicationScoped` bean is otherwise lazy), a WARN at boot, and the gauge
 * `openbank_legal_process_ledger_restriction_identity_configured` (0/1). The ledger lane then fails
 * CLOSED: [RestrictionOutboxRelay] leaves every confirmed revision undelivered ("effect pending")
 * and never falls back to another identity.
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
            .description("1 when legal-process's own ledger-restriction client credential is present, 0 when absent")
            .register(registry)
        if (!configured) {
            LOG.warn(
                "ledger-restriction: no credential for Keycloak client openbank-legal-process " +
                    "(OIDC_M2M_CLIENT_SECRET unset) — confirmed legal restrictions stay effect-pending " +
                    "and are NOT projected into the ledger fence until it is seeded (fail closed)",
            )
        }
    }

    private companion object {
        const val GAUGE = "openbank.legal.process.ledger.restriction.identity.configured"
        val LOG: Logger = Logger.getLogger(LedgerRestrictionIdentity::class.java)
    }
}
