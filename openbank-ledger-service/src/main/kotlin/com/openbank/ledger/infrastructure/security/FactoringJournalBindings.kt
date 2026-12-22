// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.security

import com.openbank.ledger.domain.model.JournalSide
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.domain.error.Unavailable
import io.quarkus.runtime.Startup
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ForbiddenException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Duration
import java.util.Optional
import java.util.UUID

/**
 * The customer accounts and sides factoring may post to: `openbank.ledger.factoring-bindings`, the
 * comma-separated closed set of `SIDE:account` pairs, for example `CREDIT:<seller>,DEBIT:<debtor>`.
 * Its journals must also be marked synthetic. Otherwise 403, which is final. Lines without a
 * sub-account are not checked, whichever general ledger account they name.
 *
 * Absent, blank or malformed means no pair: our fault, not the caller's, so factoring gets a retryable
 * 503 for every journal. It must not be 403, because factoring would then record a journal that is
 * already posted as failed. No other caller is read or affected. A malformed value is logged as an ERROR
 * naming the property and the bad entries at boot (@Startup).
 */
@Startup
@ApplicationScoped
class FactoringJournalBindings(
    @ConfigProperty(name = "openbank.ledger.factoring-bindings")
    bindings: Optional<List<String>>,
) {
    private val log = Logger.getLogger(FactoringJournalBindings::class.java)

    private val pairs: Set<Pair<JournalSide, UUID>> = parse(bindings.orElse(emptyList()))

    /** [lines] is evaluated for factoring only: the `side` and `subAccountId` of every journal line. */
    fun requireAllowed(identity: SecurityIdentity, synthetic: Boolean, lines: () -> List<Pair<String, UUID?>>) {
        if (ServiceAccountIdentity.verifiedPrincipalName(identity) != FACTORING_PRINCIPAL) return
        if (pairs.isEmpty()) {
            throw Unavailable(
                clientMessage = "Factoring journals are temporarily unavailable",
                retryAfter = RETRY_AFTER,
                internalDetail = "openbank.ledger.factoring-bindings is missing or malformed",
            )
        }
        refusal(synthetic, lines)?.let { throw ForbiddenException(it) }
    }

    private fun refusal(synthetic: Boolean, lines: () -> List<Pair<String, UUID?>>): String? = when {
        !synthetic -> "A factoring journal must be marked synthetic"
        !lines().all(::isAllowed) -> "A factoring journal line is outside the configured accounts"
        else -> null
    }

    private fun isAllowed(line: Pair<String, UUID?>): Boolean {
        val (side, account) = line
        return account == null || pairs.any { it.first.name == side && it.second == account }
    }

    private fun parse(bindings: List<String>): Set<Pair<JournalSide, UUID>> {
        val parsed = bindings.filter { it.isNotBlank() }.associateWith { runCatching { parseBinding(it) } }
        val malformed = parsed.filterValues { it.isFailure }.keys
        if (malformed.isEmpty()) return parsed.values.map { it.getOrThrow() }.toSet()
        log.errorf(
            "openbank.ledger.factoring-bindings has malformed entries %s: factoring journals are unavailable",
            malformed,
        )
        return emptySet()
    }

    private fun parseBinding(binding: String): Pair<JournalSide, UUID> =
        JournalSide.valueOf(binding.substringBefore(':').trim()) to
            UUID.fromString(binding.substringAfter(':').trim())

    private companion object {
        const val FACTORING_PRINCIPAL = "service-account-openbank-factoring"
        val RETRY_AFTER: Duration = Duration.ofSeconds(30)
    }
}
