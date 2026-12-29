// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.application.usecase

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.fincrime.AmlCaseSeverity
import com.openbank.libs.fincrime.ScreeningDecision
import com.openbank.libs.fincrime.ScreeningMatchStatus
import com.openbank.libs.fincrime.ScreeningPolicy
import com.openbank.libs.fincrime.ScreeningRole
import com.openbank.swift.application.port.out.SanctionsScreeningPort
import com.openbank.swift.application.port.out.ScreenedName
import com.openbank.swift.application.port.out.ScreeningUnavailableException
import com.openbank.swift.domain.model.ScreeningCaseVerdict
import com.openbank.swift.domain.model.SwiftMessage
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.security.MessageDigest
import java.util.HexFormat

/** What the rail may do with a message after screening. */
enum class SwiftScreeningVerdict {
    /** Every name cleared: the message may be released to the scheme. */
    RELEASE,

    /** A potential hit, or screening could not run: hold the message (fail closed) for a human. */
    HOLD,

    /** A confirmed or high-score hit: the message must be rejected and never released. */
    REJECT,
}

/**
 * Sanctions gate in front of every SWIFT release (ADR-0032, ADR-0353 D4). Swift's compliance doc
 * used to say screening was expected UPSTREAM; nothing upstream did it, so an MT103 reached the
 * scheme gateway with neither party screened. This screens the ordering customer (debtor) and the
 * beneficiary (creditor) through the shared [ScreeningPolicy], the same decision sepa-payment,
 * domestic-payment and fx-service use:
 *
 *  - BLOCK  → [SwiftScreeningVerdict.REJECT] + a CRITICAL AML case;
 *  - REVIEW → [SwiftScreeningVerdict.HOLD] + a hold case that two people decide (ADR-0374);
 *  - sanctions-service unreachable → [SwiftScreeningVerdict.HOLD] + a hold case (fail closed);
 *  - a blank debtor or beneficiary name → [SwiftScreeningVerdict.HOLD] (never screened as "nobody");
 *  - a screening that sanctions-service did not finish (`truncated`) → [SwiftScreeningVerdict.HOLD], also
 *    when the status is CLEAR; a BLOCK stays a BLOCK;
 *  - a match that sanctions-service does not state to be complete (`truncated=false`) → a HOLD that
 *    nobody can clear;
 *  - CLEAR  → [SwiftScreeningVerdict.RELEASE], and so does a REVIEW whose every finding was
 *    already cleared for this message ([SwiftScreeningCases]).
 */
@ApplicationScoped
class SwiftSanctionsScreening(
    private val screeningPort: SanctionsScreeningPort,
    private val cases: SwiftScreeningCases,
) {
    private val log = Logger.getLogger(SwiftSanctionsScreening::class.java)

    suspend fun screen(message: SwiftMessage): SwiftScreeningVerdict {
        // Fail closed on an unscreenable party: a blank name must never mean "skip that side".
        val debtor = message.orderingCustomerName?.takeIf { it.isNotBlank() }
        val creditor = message.beneficiaryName.takeIf { it.isNotBlank() }
        if (debtor == null || creditor == null) {
            log.warnf("SWIFT message %s has a blank party name; holding unscreened", message.id)
            cases.stop(message, hold(AmlCaseSeverity.MEDIUM, ALERT_PARTY_UNSCREENABLE, "blank party name"))
            return SwiftScreeningVerdict.HOLD
        }
        val subjects = listOf(debtor to ScreeningRole.DEBTOR, creditor to ScreeningRole.CREDITOR)
        // One nonce per screening attempt: the adapter's own retries reuse it (dedupe), but a held
        // message screened again gets a FRESH screen, never sanctions-service's stored answer for an
        // old key — which would replay a stale CLEAR after a list update or a name change. Same
        // shape as sdd's CollectionScreeningGate.
        val attempt = "swift-${message.id}-${Ids.randomId()}"
        val results = try {
            subjects.map { (name, role) ->
                screeningPort.screen(name, role, "$attempt:${role.name.lowercase()}")
            }
        } catch (ex: ScreeningUnavailableException) {
            log.warnf(ex, "Sanctions screening unavailable for SWIFT message %s; holding", message.id)
            cases.stop(message, hold(AmlCaseSeverity.MEDIUM, ALERT_SCREENING_UNAVAILABLE, ex.message))
            return SwiftScreeningVerdict.HOLD
        }
        return verdict(message, results)
    }

    private suspend fun verdict(message: SwiftMessage, screened: List<ScreenedName>): SwiftScreeningVerdict {
        val decided = ScreeningPolicy.decide(screened.map { it.result })
        // An unfinished screening clears nobody, whatever its status says.
        val unfinished = decided == ScreeningDecision.CLEAR && screened.any { it.truncated == true }
        val decision = if (unfinished) ScreeningDecision.REVIEW else decided
        if (decision == ScreeningDecision.CLEAR) return SwiftScreeningVerdict.RELEASE
        val found = screened.filter {
            it.truncated == true ||
                (it.result.status != ScreeningMatchStatus.CLEAR && it.result.status != ScreeningMatchStatus.WHITELISTED)
        }
        val lines = describe(found)
        val notClearable = notClearable(found, lines)
        val findings = if (notClearable == null) findingsOf(found) else emptySet()
        // Two people saw and cleared exactly these findings. A new, changed or stronger one stops the message.
        if (decision == ScreeningDecision.REVIEW && cases.isCleared(message.id, ALERT_SANCTIONS_HIT, findings)) {
            log.infof("SWIFT message %s: every finding was cleared by compliance", message.id)
            return SwiftScreeningVerdict.RELEASE
        }
        val blocked = decision == ScreeningDecision.BLOCK
        cases.stop(
            message,
            ScreeningStop(
                verdict = if (blocked) ScreeningCaseVerdict.REJECT else ScreeningCaseVerdict.HOLD,
                riskLevel = if (blocked) AmlCaseSeverity.CRITICAL else AmlCaseSeverity.HIGH,
                alertCode = ALERT_SANCTIONS_HIT,
                // First, because aml-service cuts a text that is too long at its end.
                details = if (blocked) lines else listOfNotNull(notClearable) + lines,
                matchedEntity = found.flatMap { it.matches }.mapNotNull { it.name?.oneLine() }.distinct()
                    .joinToString("; ").take(MAX_MATCHED_ENTITY).ifBlank { null },
                findings = findings,
            ),
        )
        return if (blocked) SwiftScreeningVerdict.REJECT else SwiftScreeningVerdict.HOLD
    }

    /**
     * One line per list entry that a name matched, with the role, list, entry id, name and score. Whoever
     * clears the case clears all of them, so all of them must be on it.
     */
    private fun describe(found: List<ScreenedName>): List<String> = found.flatMap { screened ->
        val role = screened.result.role
        val status = screened.result.status
        val entries = screened.matches.map { match ->
            "$role $status: list ${match.listType.orUnnamed()}, entry ${match.entryId.orUnnamed()}, " +
                "name ${match.name.orUnnamed()}, score ${match.score ?: UNNAMED}"
        }
        entries.ifEmpty { listOf("$role $status: no list entry named, score ${screened.result.score}") }
    }

    /**
     * Why nobody can clear [found], or null when it can be cleared. Whoever clears a case clears everything
     * behind it, so the case must show everything. The flag of sanctions-service says
     * whether it does, not the number of entries.
     */
    private fun notClearable(found: List<ScreenedName>, lines: List<String>): String? {
        val reason = when {
            found.any { it.truncated != false } -> "the list entries are not confirmed as complete"

            found.any { screened -> screened.matches.isEmpty() || screened.matches.any { it.name.isNullOrBlank() } } ->
                "a match names no list entry"

            lines.sumOf { it.length } > MAX_SHOWN -> "the list entries are too long to be shown completely"

            else -> return null
        }
        return "This case cannot release the message: $reason. $SCREEN_AGAIN"
    }

    /**
     * Hashes, because names do not belong in this table. Everything the case shows is part of a finding, so a
     * changed score is a new one. A stop without findings is never cleared.
     */
    private fun findingsOf(found: List<ScreenedName>): Set<String> = found.flatMap { (result, matches) ->
        matches.map { match ->
            sha256(
                listOf(
                    result.role.name,
                    result.subject,
                    result.status.name,
                    match.listType.orEmpty(),
                    match.entryId.orEmpty(),
                    match.name.orEmpty(),
                    match.score.toString(),
                ),
            )
        }
    }.toSet()

    private fun String?.orUnnamed(): String = this?.oneLine()?.ifEmpty { null } ?: UNNAMED

    private fun String.oneLine(): String = replace(WHITESPACE, " ").trim()

    /** Length prefixes keep two different lists from giving the same text. */
    private fun sha256(parts: List<String>): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256")
            .digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8)),
    )

    private fun hold(riskLevel: AmlCaseSeverity, alertCode: String, detail: String?) =
        ScreeningStop(ScreeningCaseVerdict.HOLD, riskLevel, alertCode, listOfNotNull(detail))

    companion object {
        const val ALERT_SANCTIONS_HIT = "SANCTIONS_HIT"
        const val ALERT_SCREENING_UNAVAILABLE = "SCREENING_UNAVAILABLE"
        const val ALERT_PARTY_UNSCREENABLE = "PARTY_UNSCREENABLE"

        /** aml-service cuts a longer case text (`PaymentHeldConsumer.MAX_DETAIL`); this leaves room for the rest. */
        const val MAX_SHOWN = 12_000

        /** Clearing such a case releases nothing: it only sends the message through screening once more. */
        private const val SCREEN_AGAIN = "The names have to be screened again: clearing this case does only that, " +
            "and what is then found becomes a new case. If that one cannot release the message either, " +
            "reject the message."
        private const val UNNAMED = "not named"

        /** Column width in aml-service. The complete list is in the detail. */
        private const val MAX_MATCHED_ENTITY = 255
        private val WHITESPACE = Regex("\\s+")
    }
}
