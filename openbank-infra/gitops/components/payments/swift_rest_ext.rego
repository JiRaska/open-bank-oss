# SPDX-License-Identifier: Apache-2.0
# Swift-service REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with SWIFT-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (SwiftResource):
#   swift.send        — submit a new SWIFT message for dispatch (POST /api/v1/swift)
#   swift.read         — get a message by id
#   swift.list         — list messages (all / by status)
#   swift.acknowledge   — record ACK from the receiving bank
#   swift.reject        — record a rejection from the receiving bank
#   swift.dispatch-resolution.propose / .decide — the scheme's answer about a message that may have been sent
#   swift.dispatch-resolution.read               — its history
#
# Base rest.rego already grants: operator-read-any / compliance-read-any for
# swift.read + swift.list (no tenant/attribute check needed for either). SWIFT
# messages carry no per-resource tenant attribute (unlike sepa/domestic-payment),
# so operator-on-own-tenant never fires here — write actions need their own rule.

package openbank.rest

import rego.v1

# Operators and admins may drive the full SWIFT message lifecycle — send, ack,
# reject (the ops-desk path: manual correspondent-bank ACK/NAK entry, resending
# a held message). Read/list already ride on operator-read-any / compliance-read-any
# in base rest.rego; this rule only needs to cover the WRITE verbs.
allowed_reasons contains "operator-swift-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	some verb in {"send", "acknowledge", "reject"}
	input.action == sprintf("swift.%s", [verb])
}

# The scheme's answer about a message that may have been sent (#15724): one person records it, a
# different one decides. The service enforces "different"; this rule keeps machines out, because service
# accounts arrive typed HUMAN and one of them holds ROLE_OPERATOR.
allowed_reasons contains "operator-swift-dispatch-resolution-write" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	input.action in {"swift.dispatch-resolution.propose", "swift.dispatch-resolution.decide"}
}

# NOTE — deliberately NO M2M rule (residual risk, see PR description): a repo-wide
# sweep found no in-repo REST client or Kafka consumer calling openbank-swift-service
# today (send/list/read/ack/reject all stay human-only).
#
# CORRECTNESS NOTE for whoever adds one later: AuthorizeInterceptor.principalType()
# (openbank-libs-runtime) only ever emits "ANONYMOUS", "AI_AGENT", or "HUMAN" — it
# NEVER emits "SERVICE". A rule gated on `input.principal.type == "SERVICE"` (the
# pattern base rest.rego's own edge-service-notification rule and the sca/consent/
# domestic-payment ext.rego templates all use) is DEAD CODE today — it can never
# match, so it silently grants nothing despite reading like a real M2M allow. OIDC
# client-credentials M2M callers (e.g. customer-edge) DO hit this same interceptor,
# but arrive typed HUMAN with principal.id set to the client's service-account
# subject (commonly "service-account-<client-name>", e.g.
# "service-account-openbank-services" for the shared backend client — most backend
# services share this one client, so it is NOT a strong per-caller identity). A real
# M2M rule here must gate on `input.principal.type == "HUMAN"` AND an identity check
# on `input.principal.id` (plus its roles), NOT `principal.type == "SERVICE"`. Until
# base rest.rego's own SERVICE-gated rules are fixed fleet-wide, do NOT copy that
# pattern from the sca/consent/domestic-payment ext.rego files — they carry the same
# latent bug.
