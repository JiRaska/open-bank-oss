# SPDX-License-Identifier: Apache-2.0
# delegation-service REST extension (ADR-0232, ADR-0034 Phase 5).
# Extends openbank.rest with delegation-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (DelegationResource):
#   delegation.offer      — POST /delegations (mints capabilities over a product; SCA-bound)
#   delegation.preview    — POST /delegations/preview (same validation, no authority or SCA consume)
#   delegation.read       — GET /delegations/{id}
#   delegation.list       — GET /delegations/{grantor,grantee}/{partyId}
#   delegation.accept     — grantee accepts an OFFERED grant (own SCA)
#   delegation.decline    — grantee refuses it
#   delegation.renounce   — grantee hands an ACTIVE grant back
#   delegation.revoke     — DELETE /delegations/{id} (grantor, or the bank)
#   delegation.suspend    — bank-side fraud/AML signal
#   delegation.reinstate  — bank-side undo of a suspend
#   delegation.check      — "does an active grant cover this?" for services with no projection
#   delegation.mcp-client.resolve — mcp-service only: ACTIVE MCP_CLIENT grants for (party, azp, jkt)
#   delegation.mcp-client.activity.record — mcp-service only: tool-call activity of a connection (#16650)
#   delegation.recertification.read    — customer reads own pending review tasks
#   delegation.recertification.confirm — customer records an authority-neutral review
#   delegation.proposal.create    — mcp-service records a customer MCP client's payment PROPOSAL
#   delegation.proposal.read      — the edge lists/reads the customer's own proposals
#   delegation.proposal.approve   — the edge records the customer's SCA-consumed approval
#   delegation.proposal.reject    — the edge records the customer's rejection
#   delegation.proposal.execution — the edge records the outcome of the customer's own payment
#   delegation.mcpOperator.read / .connections.read — ADR-0384 D4 admin view of the MCP channel
#   delegation.operatorRevoke      — revoke one MCP connection (single actor)
#   delegation.mcpClientSuspend    — client kill switch (single-actor break-glass)
#   delegation.mcpClientUnsuspend / delegation.mcpClientBulkRevoke — four-eyes proposals
#   delegation.mcpClientAction.decide — checker decision on those proposals
#   delegation.mcpBreakglassReview.close — independent post-hoc review of a suspension
#
# WHY THIS FILE IS NARROW. Every backend service authenticates on the shared `openbank-services`
# Keycloak client, and that service account carries ROLE_OPERATOR in the realm — the trap
# consent_rest_ext.rego documents at length. Base rest.rego's operator-read-any therefore already
# reaches delegation.read/list for ANY backend caller, and a role-only write rule here would hand
# every service in the fleet the ability to mint or revoke payment rights over any customer's
# account. So:
#   - the operator write rule EXCLUDES service-account-* identities outright;
#   - the customer path is granted to the edge principal ONLY (which authenticates the human and
#     stamps X-Customer-Party-Id, the header delegation-service scopes every handler by);
#   - `delegation.check` is the one action a plain backend service may call, and it is a
#     read-only yes/no over a (grantee, resource, capability) tuple the caller already holds.
#
# Do NOT gate on input.principal.type == "SERVICE": AuthorizeInterceptor never emits it
# (rules.yaml: authz_policy, issue #266).

package openbank.rest

import rego.v1

# Real staff performing a bank-side delegation act: suspend a grant on a fraud signal, reinstate
# it, revoke on the customer's behalf via the back office. Excludes every service account —
# see the header note; without that exclusion this rule is a fleet-wide write primitive.
allowed_reasons contains "operator-delegation-write" if {
	input.principal.type == "HUMAN"
	not principal_is_machine
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	startswith(input.action, "delegation.")
    not startswith(input.action, "delegation.approval.")
    not startswith(input.action, "delegation.signing.")
    not startswith(input.action, "delegation.proposal.")
    not input.action in mcp_operator_actions
    input.action != "delegation.recertification.confirm"
}

# ADR-0384 D4 — the bank's operator surface over the customer MCP channel. Enumerated (not the
# broad `delegation.` prefix above) and vetoed for every machine below: a kill switch or a bulk
# revoke must only ever be a named human's act, and the shared backend identity is classified
# HUMAN + ROLE_OPERATOR, so a role-only rule would hand it to every service in the fleet.
mcp_operator_actions := {
    "delegation.mcpOperator.read",
    "delegation.mcpOperator.connections.read",
    "delegation.operatorRevoke",
    "delegation.mcpClientSuspend",
    "delegation.mcpClientUnsuspend",
    "delegation.mcpClientBulkRevoke",
    "delegation.mcpClientAction.decide",
    "delegation.mcpBreakglassReview.close",
}

allowed_reasons contains "operator-mcp-channel" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
    role in input.principal.roles
    input.action in mcp_operator_actions
}

prohibited if {
    machine_grant_ok
    input.action in mcp_operator_actions
}

# Durable lifecycle approvals are enumerated rather than inheriting the broad delegation prefix:
# this is the bank-side capability boundary that eventually replaces direct console writes.
# The mutation handlers also carry a default-false application gate; OPA remains authoritative
# about WHO may reach the read/propose/decide verbs once that gate is deliberately enabled.
allowed_reasons contains "operator-delegation-approval" if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
    role in input.principal.roles
    input.action in {
        "delegation.approval.read",
        "delegation.approval.propose",
        "delegation.approval.decide",
    }
}

# Base rest.rego's operator-read-any sees the shared backend identity as HUMAN + ROLE_OPERATOR and
# would otherwise admit `delegation.approval.read`. Veto the whole approval family for every
# service account at the allow head; an extra allow reason can never bypass this.
prohibited if {
    machine_grant_ok
    startswith(input.action, "delegation.approval.")
}

# The customer-edge proxying the customer's own sharing screens (ADR-0232 D6). The edge
# authenticates the human and injects the authoritative party id under X-Customer-Party-Id;
# delegation-service refuses any handler whose claimed party differs from that header, and
# resource ownership is verified against the owning product service at offer time. So this grant
# cannot act for another party even with a guessed grant id.
#
# Scoped to the exact customer actions — NOT the `delegation.` family: suspend and reinstate are
# bank-side acts and must not be reachable on the edge principal, which has no route for them.
allowed_reasons contains "edge-service-delegation" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"delegation.offer",
        "delegation.preview",
		"delegation.read",
		"delegation.list",
        "delegation.approval-group.read",
        "delegation.approval-group.manage",
		"delegation.accept",
		"delegation.decline",
		"delegation.renounce",
		"delegation.revoke",
        "delegation.recertification.read",
        "delegation.recertification.confirm",
		# ADR-0249 D3. The reservation trio is the customer's own spending path — the edge
		# authenticates the human and injects X-Customer-Party-Id, and delegation-service refuses
		# any handler whose claimed party differs from it, so these carry no more authority than
		# the sharing actions above. They are enumerated rather than folded into a
		# `startswith(input.action, "delegation.")` prefix for the reason this set exists at all:
		# a prefix would also hand the edge suspend/reinstate, which are bank acts.
		"delegation.reserve",
		"delegation.reserve.confirm",
		"delegation.reserve.release",
        # The public magic-link routes terminate at customer-edge. The edge presents its own M2M
        # identity here; no anonymous identity reaches delegation-service.
        "delegation.disclosure.verify",
        "delegation.disclosure.release",
	}
}

# A product service asking whether a grant covers an action it is about to authorize. Read-only,
# and the caller must already hold the grantee, resource and capability to ask — it cannot be
# used to enumerate. This is the ONLY delegation action open to the shared backend identity;
# services with their own event-fed projection (ADR-0232 D3) never call it at all.
allowed_reasons contains "service-delegation-check" if {
	input.principal.type == "HUMAN"
	machine_grant_ok
	input.action == "delegation.check"
}

# ADR-0383 D3: mcp-service resolving a customer's MCP_CLIENT grants from the triple
# (grantor party, client id, DPoP key thumbprint) it has just verified on the customer channel.
# Read-only, and the caller must already hold all three to ask - it cannot enumerate another
# party's grants. Granted to mcp-service's OWN service-account only, never the shared backend
# identity, and vetoed for everyone else below so operator-read-any cannot reach it either.
allowed_reasons contains "mcp-client-grant-resolve" if {
	input.principal.type == "HUMAN"
	# Pinned explicitly: machine_named's legacy branch admits a principal with NO service_account
	# marker by name alone (phase-1 PEPs). This grant must never ride that fallback.
	input.principal.service_account == true
	machine_named("service-account-openbank-mcp")
	input.action == "delegation.mcp-client.resolve"
}

prohibited if {
	input.action == "delegation.mcp-client.resolve"
	not mcp_service_principal
}

# #16650: mcp-service reports customer-channel tool calls for the connection activity view. Keyed on
# the principal ID (machine_named + the service_account marker), never on a principal type.
allowed_reasons contains "mcp-connection-activity-record" if {
	mcp_service_principal
	input.action == "delegation.mcp-client.activity.record"
}

prohibited if {
	input.action == "delegation.mcp-client.activity.record"
	not mcp_service_principal
}

mcp_service_principal if {
	input.principal.service_account == true
	machine_named("service-account-openbank-mcp")
}

mcp_read_issuer_principal if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	machine_named("service-account-openbank-mcp-read-issuer")
}

allowed_reasons contains "mcp-balance-read-issuer" if {
	input.action == "delegation.mcp-client.authorize-balance-read"
	mcp_read_issuer_principal
}

prohibited if {
	input.action == "delegation.mcp-client.authorize-balance-read"
	not mcp_read_issuer_principal
}

prohibited if {
    mcp_read_issuer_principal
    input.action != "delegation.mcp-client.authorize-balance-read"
}

mcp_balance_reader_principal if {
	input.principal.type == "HUMAN"
	input.principal.service_account == true
	machine_named("service-account-openbank-balance-mcp-reader")
}

allowed_reasons contains "mcp-balance-grant-check" if {
	input.action == "delegation.mcp-client.check-balance-grant"
	mcp_balance_reader_principal
}

prohibited if {
	input.action == "delegation.mcp-client.check-balance-grant"
	not mcp_balance_reader_principal
}

prohibited if {
    mcp_balance_reader_principal
    input.action != "delegation.mcp-client.check-balance-grant"
}

mcp_connect_issuer_action if {
    input.action in {
        "delegation.mcp-connect.issuer.register",
        "delegation.mcp-connect.issuer.selection",
        "delegation.mcp-connect.issuer.challenge",
        "delegation.mcp-connect.issuer.stage",
        "delegation.mcp-connect.issuer.staged",
        "delegation.mcp-connect.issuer.activate",
        "delegation.mcp-connect.issuer.family-status",
        "delegation.mcp-connect.issuer.rotate-hosted-refresh",
    }
}

mcp_connect_issuer if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-keycloak-mcp")
}

allowed_reasons contains "mcp-connect-issuer" if {
    mcp_connect_issuer_action
    mcp_connect_issuer
}

prohibited if {
    mcp_connect_issuer_action
    not mcp_connect_issuer
}

mcp_connect_customer_action if {
    input.action in {
        "delegation.mcp-connect.customer.read",
        "delegation.mcp-connect.customer.select",
        "delegation.mcp-connect.customer.revoke",
        # ADR-0400 D4: the spending mandate is the customer's, reached only through the verified edge.
        "delegation.mcp-mandate.customer.read",
        "delegation.mcp-mandate.customer.write",
    }
}

mcp_connect_customer_edge if {
    input.principal.type == "HUMAN"
    input.principal.service_account == true
    machine_named("service-account-openbank-edge")
}

allowed_reasons contains "mcp-connect-customer-edge" if {
    mcp_connect_customer_action
    mcp_connect_customer_edge
}

prohibited if {
    mcp_connect_customer_action
    not mcp_connect_customer_edge
}

mcp_native_handoff_issuer_action if {
    input.action in {
        "delegation.mcp-connect.issuer.native-issue",
        "delegation.mcp-connect.issuer.native-claimed-party",
        "delegation.mcp-connect.issuer.native-attest-selection",
        "delegation.mcp-connect.issuer.native-consume",
    }
}

mcp_native_handoff_customer_action if {
    input.action in {
        "delegation.mcp-connect.customer.native-claim",
        "delegation.mcp-connect.customer.native-selected-binding",
        "delegation.mcp-connect.customer.native-mark-verified",
    }
}

allow_native_handoff_issuer if {
    mcp_connect_issuer
    "ROLE_API" in input.principal.roles
}

allow_native_handoff_edge if {
    mcp_connect_customer_edge
    "ROLE_OPERATOR" in input.principal.roles
}

allowed_reasons contains "mcp-native-handoff-issuer" if {
    mcp_native_handoff_issuer_action
    allow_native_handoff_issuer
}

allowed_reasons contains "mcp-native-handoff-edge" if {
    mcp_native_handoff_customer_action
    allow_native_handoff_edge
}

prohibited if {
    mcp_native_handoff_issuer_action
    not allow_native_handoff_issuer
}

prohibited if {
    mcp_native_handoff_customer_action
    not allow_native_handoff_edge
}

# Only the authenticated customer edge may record a customer's review, regardless of other roles.
prohibited if {
    input.action == "delegation.recertification.confirm"
    not machine_named("service-account-openbank-edge")
}

# ADR-0312 business payment signing. Enumerated, never a prefix, and granted to the customer edge
# ONLY: the edge authenticates the human signer, and delegation-service additionally binds every
# signature to that human's own SCA challenge (linked to approvalId + payloadSha256) and re-reads
# their mandate live. None of these is a staff act — there is no bank-side signing.
#
# `claim` (not `release`) names the single-use release claim deliberately: it is the edge taking
# the already co-signed payment out of the hold, not a second approver's decision — the N-of-M
# round IS the multi-person control here, enforced in the service, not by the four-eyes verb set.
allowed_reasons contains "edge-service-business-signing" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"delegation.signing.evaluate",
		"delegation.signing.policy.read",
		"delegation.signing.policy.propose",
		"delegation.signing.payees.read",
		"delegation.signing.payees.propose",
		"delegation.signing.approval.create",
		"delegation.signing.approval.read",
		"delegation.signing.approval.sign",
		"delegation.signing.approval.reject",
		"delegation.signing.approval.claim",
		"delegation.signing.approval.report",
		"delegation.signing.pending.read",
	}
}

# Base rest.rego's operator-read-any admits the shared backend identity (HUMAN + ROLE_OPERATOR) to
# any read, and a staff operator would otherwise reach these too. Veto the whole signing family
# for every principal except the edge: an extra allow reason can never bypass `prohibited`.
prohibited if {
	startswith(input.action, "delegation.signing.")
	not machine_named("service-account-openbank-edge")
}

# Statutory signing carries two separately authenticated identities from customer-edge.
allowed_reasons contains "edge-service-statutory-delegation" if {
    input.principal.type == "HUMAN"
    machine_named("service-account-openbank-edge")
    "ROLE_API" in input.principal.roles
    input.action in {
        "delegation.statutory.issue",
        "delegation.statutory.accept",
        "delegation.statutory.read",
        "delegation.statutory.sign",
        "delegation.statutory.close",
    }
}

prohibited if {
    startswith(input.action, "delegation.statutory.")
    not machine_named("service-account-openbank-edge")
}

# ADR-0383 D6 — customer MCP proposals. Two callers, two DISJOINT halves, both enumerated:
#   * mcp-service may create and read hosted status for its exact connection. It cannot
#     read full proposal details, approve, reject or record execution.
#   * the customer edge may read and decide, never create — a proposal it could create would be
#     indistinguishable from one the customer typed, which D6 forbids.
# Approving moves no money here; the edge has already consumed the customer's SCA challenge,
# bound to the proposal's payload hash, and initiates the payment through the ordinary path.
mcp_proposal_actions := {
	"delegation.proposal.create",
	"delegation.proposal.hosted-status",
}

allowed_reasons contains "mcp-service-payment-proposal-create" if {
	input.principal.type == "HUMAN"
	# Pinned via mcp_service_principal: machine_named's legacy branch would admit a principal
	# with NO service_account marker by name alone.
	mcp_service_principal
	input.action == "delegation.proposal.create"
}

allowed_reasons contains "mcp-service-hosted-proposal-status" if {
	input.principal.type == "HUMAN"
	mcp_service_principal
	input.action == "delegation.proposal.hosted-status"
}

allowed_reasons contains "edge-service-payment-proposal" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"delegation.proposal.read",
		"delegation.proposal.approve",
		"delegation.proposal.reject",
		"delegation.proposal.execution",
	}
}

# Base rest.rego's operator-read-any admits staff and the shared backend identity to any read, and
# operator-delegation-write excludes this family only by prefix. Veto at the allow head: no other
# allow reason can widen either half.
prohibited if {
	input.action in mcp_proposal_actions
	not mcp_service_principal
}

prohibited if {
	startswith(input.action, "delegation.proposal.")
	not input.action in mcp_proposal_actions
	not machine_named("service-account-openbank-edge")
}
