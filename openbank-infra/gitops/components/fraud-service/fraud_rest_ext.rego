# SPDX-License-Identifier: Apache-2.0
# Fraud-service REST extension (ADR-0034 Phase 5, ADR-0084, issue #266).
# Extends openbank.rest with fraud-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (FraudResource):
#   fraud.score       — POST /api/v1/fraud/score: score a payment intent, return a
#                       verdict (ALLOW/CHALLENGE/REVIEW/DECLINE). The only write
#                       endpoint (ADR-0084 §1).
#   fraud.review.read — GET /api/v1/fraud/review-queue: human analyst work queue.
#                       The action-scoped prohibition below vetoes machine callers.
#   fraud.thresholds.propose / .decide / .read — /api/v1/fraud/thresholds/**: four-eyes
#                       administration of the money-threshold set (ADR-0347). Risk and
#                       compliance staff only; operators and every machine principal are
#                       excluded. maker != checker is enforced in Kotlin from the JWT subject
#                       (FraudThresholdActivationService) and again by a CHECK constraint.
#
# Base rest.rego contributes nothing to fraud.score (a non-read action with no
# resource path parameter), so BOTH write allow paths live in this extension.

package openbank.rest

import rego.v1

# Operators and admins may perform ANY fraud operation — the ops console path
# (manual re-score of a payment intent while investigating an alert; future
# rule-management endpoints inherit the same gate before getting their own
# narrower reasons).
#
# The `service-account-` exclusion IS the load-bearing part of this rule (#3734):
# the realm grants ROLE_OPERATOR to BOTH M2M clients — `openbank-services` (shared
# backend) and `openbank-edge` (customer-facing) — and AuthorizeInterceptor
# classifies every client_credentials principal as HUMAN, never "SERVICE". A
# role-only rule therefore hands the customer-facing edge every present and FUTURE
# fraud.* write — the same escalation class fixed for interest in #3698. The
# shared client's legitimate scoring keeps its own identity-scoped rule below
# (service-fraud-scoring); the edge has NO fraud caller at all (fleet audit: no
# fraudServiceUrl exists anywhere in customer-edge) and is vetoed from fraud.score
# by the prohibition at the bottom of this file, which beats the rules.yaml
# role_action_matrix grant that would otherwise still admit it via matrix-allows.
allowed_reasons contains "operator-fraud-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	startswith(input.action, "fraud.")
	# ADR-0347: changing a fraud control's figures is a risk-function decision, not an ops one.
	not startswith(input.action, "fraud.thresholds.")
}

# ADR-0347: risk/compliance staff administer the threshold set. ROLE_ADMIN is kept for parity
# with the resource's @RolesAllowed; the four-eyes rule itself is not a role question.
allowed_reasons contains "risk-fraud-thresholds" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_RISK", "ROLE_COMPLIANCE", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	input.action in {"fraud.thresholds.propose", "fraud.thresholds.decide", "fraud.thresholds.read"}
}

# M2M payment surfaces calling the real-time scoring gate: fx-service invokes
# POST /score in shadow mode (FraudScoreClient → fraud.score) alongside the
# ADR-0032 sanctions/AML gate; sepa-instant & co. will use the same action once
# wired (payments-services.yaml #1827 note). Deliberately narrow: ONLY
# fraud.score — a future fraud.rules.* management surface must NOT be openable
# by any M2M client, mirroring edge-service-notification's stance that a
# blanket SERVICE allow would open every @Authorize endpoint to any M2M client.
#
# NOTE (found post-merge, issue tracked separately): AuthorizeInterceptor never
# emits principal.type == "SERVICE" — M2M callers authenticate via Keycloak
# client_credentials JWTs, which the interceptor classifies as HUMAN. fx-service
# shares the `openbank-services` client (like nearly every other backend
# service), identity `service-account-openbank-services` — gate on that
# instead. This identity is not unique to fx-service; any other backend
# service sharing the client would also match this rule for fraud.score.
allowed_reasons contains "service-fraud-scoring" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action == "fraud.score"
}

# Proposal approval evidence calls the SAME scoring route under delegation-service's dedicated
# client. The observation is persisted and returned as mcpShadow; this grant opens no new action
# and no customer-edge or summary access.
allowed_reasons contains "service-delegation-fraud-scoring" if {
    input.principal.type == "HUMAN"
    machine_named("service-account-openbank-delegation")
    input.action == "fraud.score"
}

# Fail-closed veto for the customer-edge M2M identity on fraud.score (#3734). The
# service-account exclusion on operator-fraud-write is NOT sufficient by itself:
# rules.yaml's role_action_matrix grants fraud.score to ROLE_OPERATOR, and base
# matrix-allows would still admit `service-account-openbank-edge` through that
# path. Checked at the allow head, this beats ANY reason, present or future.
# Edge-scoped rather than all-service-accounts because the shared client IS the
# legitimate scoring caller (service-fraud-scoring above) — interest (#3698) could
# prohibit every service-account because no M2M writer exists there; fraud cannot.
prohibited if {
	machine_named("service-account-openbank-edge")
	input.action == "fraud.score"
}

# Analyst review is staff-only, including when a generic read grant matches.
# Reuse the phase-two classifier: absent or invalid markers are not staff.
# Other services' generic reads and the named fraud.score grant are unchanged.
prohibited if {
	input.action == "fraud.review.read"
	principal_is_machine
}

# No machine principal may propose, approve or even read the threshold set (ADR-0347) — checked
# at the allow head, so it beats a future role_action_matrix grant or a generic read reason.
prohibited if {
	startswith(input.action, "fraud.thresholds.")
	principal_is_machine
}
