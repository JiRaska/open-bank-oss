// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.domain.model

import com.openbank.fraud.domain.mcp.McpShadowAssessment
import com.openbank.libs.fincrime.CounterpartyAccount
import com.openbank.libs.fincrime.FraudRiskEvidence
import com.openbank.libs.fincrime.InitiationChannel
import com.openbank.libs.fincrime.InitiationMode
import java.math.BigDecimal
import java.util.UUID

/**
 * The verdict contract (ADR-0084). Output of fraud scoring is a *verdict*, not a raw score the
 * caller must interpret. The four payment-execution surfaces honour the verdict per the rollout
 * phase (shadow → challenge → enforce); Phase 1 here is inert and not yet wired into any surface.
 *
 * - [ALLOW]     — proceed.
 * - [CHALLENGE] — require (re-)SCA / step-up before execution.
 * - [REVIEW]    — hold the payment, open an operator review case (four-eyes release, ADR-0068).
 * - [DECLINE]   — reject with a customer-safe reason code.
 *
 * Declared once in `openbank-libs-fincrime` (ADR-0353 D4), shared with the rails. Its consumer-only
 * value `UNKNOWN` is never produced here and never put on the wire (FraudResource refuses it).
 */
typealias FraudVerdict = com.openbank.libs.fincrime.FraudVerdict

/**
 * Payment context handed to the scorer. Pure value object — the four payment surfaces populate it
 * after SCA, alongside the ADR-0032 sanctions/AML screening call. Phase 2 enriches this with
 * per-account rolling velocity counters read from the async signal plane (ADR-0084 §2).
 */
data class ScoreRequest(
    val amount: BigDecimal,
    val currency: String,
    val rail: String,
    val accountId: UUID? = null,
    val counterpartyId: UUID? = null,
    // ADR-0084 §2: rolling velocity counters read from the async signal plane before scoring
    val velocityH1Count: Long = 0,
    val velocityH24Count: Long = 0,
    // ADR-0084 §3 v3: rolling 1h total transacted amount for this account/currency bucket, read
    // from the same VelocityAggregate the counters above come from (VelocityAggregate.totalAmount
    // was already persisted by the signal plane in V2__create_velocity_aggregates.sql; this just
    // surfaces it to the rule engine — no new migration). Zero when no aggregate exists yet (no
    // signal has arrived) — same silent-on-zero contract as the counters above.
    val velocityH1TotalAmount: BigDecimal = BigDecimal.ZERO,
    // ADR-0084 §3 v4: whether counterpartyId has never been paid from accountId before, read from
    // the new payee_history signal (V3__create_payee_history.sql / PayeeHistoryRepository) —
    // server-enriched the same way the velocity fields above are, never accepted from the caller
    // (FraudScoringService.enrichWithPayeeHistory). Defaults false (== "established payee") when no
    // accountId/counterpartyId pair is present to look up, matching the fail-silent-until-enriched
    // contract the velocity fields already established.
    val isNewPayee: Boolean = false,
    // ADR-0377 D3: the caller's normalised payee account (personal data, toString redacted). Only
    // FraudScoringService reads it, keys it into [counterpartyRef] and then drops it, so the raw
    // identifier never reaches persistence, the hold service or the shadow log.
    val counterparty: CounterpartyAccount? = null,
    // The keyed pseudonym of [counterparty] (`cp2:<keyId>:<hmac hex>`), set server-side only.
    // Preferred over counterpartyId as the payee-history key when present.
    val counterpartyRef: String? = null,
    val initiationMode: InitiationMode? = null,
    val channel: InitiationChannel? = null,
    /** Typed origin evidence and server-derived synthetic taint for delegated customer proposals. */
    val evidence: FraudRiskEvidence = FraudRiskEvidence(channel = channel),
    val synthetic: Boolean = false,
) {
    /** The payee-history key: the typed [counterpartyRef] when sent, else the legacy [counterpartyId]. */
    val payeeKey: String? get() = counterpartyRef ?: counterpartyId?.toString()
}

/**
 * Scoring result. [score] is a deterministic numeric risk score (0 = no risk); [verdict] is the
 * mapped contract outcome; [reasons] explain which rules fired; [ruleVersion] pins the exact
 * versioned rule set that produced this verdict for the audit trail and RTS Art. 18 baseline;
 * [thresholdSetVersion] pins the money-threshold set it was evaluated against (ADR-0347), null when
 * none was active (the fail-closed path). Together they reconstruct any verdict.
 */
data class FraudScore(
    val verdict: FraudVerdict,
    val score: Int,
    val reasons: List<String>,
    val ruleVersion: String,
    val thresholdSetVersion: Int? = null,
    /** Additive observation only; never participates in the ordinary verdict above. */
    val mcpShadow: McpShadowAssessment? = null,
)
