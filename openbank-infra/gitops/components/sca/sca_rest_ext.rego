# SPDX-License-Identifier: Apache-2.0
# Sca-service REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with SCA-domain allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (ScaResource):
#   scaChallenge.initiate — initiate a challenge (POST /challenges)
#   scaChallenge.read     — get challenge by id
#   scaChallenge.verify   — OTP fallback verification (no in-repo M2M caller today)
#   scaChallenge.decide   — record device-signed approval/denial
#   scaChallenge.consume  — spend an approved challenge (ADR-0021 settlement gate)
#   device.enroll         — enrol a device credential (#partyId)
#   device.list           — list a party's device credentials (#partyId)
#   device.revoke         — revoke a credential and cancel its unconsumed approvals (#partyId);
#                           people only, refused to every machine below
#
# Base rest.rego already grants: operator-read-any / compliance-read-any for
# *.read + *.list, party-self-service for device.list when the JWT sub equals
# the {partyId} path parameter, and edge-service-notification for SERVICE
# principals on the whole device.* family (device.enroll / device.list).

package openbank.rest

import rego.v1

# A customer can revoke their own credential without waiting for a staff checker, and only from
# the bank's own app session (customer_app_session in base rest.rego: token_azp, token_act), never
# with a token issued to another client or an exchanged one. Staff who also hold ROLE_CUSTOMER are
# classified as staff. The second factor is not decided here: sca-service requires and spends an
# approved DEVICE_REVOCATION challenge in the revocation transaction.
allowed_reasons contains "device-self-revocation" if customer_revokes_own_device

four_eyes_exempt if customer_revokes_own_device

customer_revokes_own_device if {
    input.principal.type == "HUMAN"
    not principal_is_machine
    "ROLE_CUSTOMER" in input.principal.roles
    not "ROLE_OPERATOR" in input.principal.roles
    not "ROLE_ADMIN" in input.principal.roles
    input.action == "device.revoke"
    input.principal.id == input.resource.id
    customer_app_session
}

# No machine revokes a device (#19204). Base edge-service-notification grants the edge the whole
# device.* family, and sca-service ignores the step-up header for a caller that is not the party, so
# without this veto an edge route could revoke a customer's device with no second factor. Enrolling
# and listing stay granted. principal_is_machine, not machine_grant_ok: an input without the
# service_account marker counts as a machine here, so a missing marker refuses instead of admitting.
prohibited if {
    input.action == "device.revoke"
    principal_is_machine
}

# Operators and admins may perform ANY SCA challenge lifecycle operation — the ops
# console path (resolve a stuck challenge, service-desk credential reset per the
# ADR-0021 enroll-on-behalf note). device.* writes for operators ride on this too.
#
# The `service-account-` exclusion (#3734): both realm M2M clients carry ROLE_OPERATOR
# and are HUMAN-classified, so the role-only shape admitted them to EVERY
# scaChallenge.*/device.* write — including scaChallenge.verify (the OTP fallback,
# documented below as human-channel-only) and any future action in those families.
# The legitimate M2M callers keep their identity-scoped rules below; the edge's
# device.* access rides base edge-service-notification. No prohibition clause here,
# unlike interest/balance/ledger/fraud: rules.yaml's role_action_matrix grants NO
# scaChallenge.*/device.* write to ROLE_OPERATOR, so base matrix-allows admits
# nothing the exclusion doesn't already close (verified 2026-08-05).
allowed_reasons contains "operator-sca-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN"}
	role in input.principal.roles
	not principal_is_machine
	some family in {"scaChallenge.", "device."}
	startswith(input.action, family)
}

# M2M callers in the SCA ceremony (both verified in-repo).
#
# NOTE (found post-merge, issue tracked separately): AuthorizeInterceptor never
# emits principal.type == "SERVICE" — M2M callers authenticate via Keycloak
# client_credentials JWTs, which the interceptor classifies as HUMAN. Gate on
# the verified client identity instead:
#   - customer-edge uses its own Keycloak client, identity
#     `service-account-openbank-edge` — initiate a challenge for the
#     authenticated customer, poll it (read), record the device decision, and
#     consume the approved challenge as the payment settlement gate (ADR-0021 —
#     scaGate runs before every money-path forward).
#   - consent-service shares the `openbank-services` client (like nearly every
#     other backend service), identity `service-account-openbank-services` —
#     reads a challenge to activate/reject a PENDING_SCA consent
#     (scaChallenge.read only). This identity is NOT unique to consent-service:
#     any other backend service using the shared client would also match this
#     rule — documented limitation, not fixable without a per-service client or
#     audience claim.
#   - scaChallenge.consume on the shared client was added in #3734: delegation-service
#     (ScaChallengeClient.consumeChallenge — the grant-accept ceremony) and
#     document-service (ScaChallengeClient.consume — the DOCUMENT_SIGNING ceremony,
#     ADR-0169 D2) both POST /api/v1/sca/challenges/{id}/consume via the shared
#     client, and until then rode the role-only operator-sca-write hole. Excluding
#     service-accounts from that rule without granting consume here first would have
#     403'd both ceremonies — the "identity-scoped rule FIRST" ordering from the
#     #3734 remediation pattern.
# Deliberately narrow: scaChallenge.verify (the OTP fallback) has NO in-repo M2M
# caller and stays human-channel-only — a blanket allow would open every
# @Authorize endpoint to any M2M client (edge-service-notification's stance).
# device.enroll for the edge is already granted by edge-service-notification in
# base rest.rego — not duplicated here.
allowed_reasons contains "service-sca-edge-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"scaChallenge.initiate",
		"scaChallenge.read",
		"scaChallenge.decide",
		"scaChallenge.consume",
	}
}

allowed_reasons contains "service-sca-shared-client-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-services")
	input.action in {"scaChallenge.read", "scaChallenge.consume"}
}

allowed_reasons contains "service-sca-statutory-delegation" if {
    input.principal.type == "HUMAN"
    machine_named("service-account-openbank-delegation")
    "ROLE_API" in input.principal.roles
    input.action == "scaChallenge.consume.statutory"
}

prohibited if {
    input.action == "scaChallenge.consume.statutory"
    not machine_named("service-account-openbank-delegation")
}

# ADR-0335 D1 — pension-service's own Keycloak client (`openbank-pension`, ROLE_API only) is a
# SCOPED consumer: consume and nothing else. No initiate (customer-edge raises pension challenges),
# no read, no decide, no verify. This rule admits the identity to the action; WHICH challenges it
# may spend is decided in sca-service's domain (ConsumerScope.Reserved(PENSION): APPROVAL purpose,
# device-signed approvalRequestId `pension-<operation>:<ref>`), because the OPA resource is only
# the challenge id and the device-signed namespace exists nowhere but sca-service's database.
# The grant is DATA (rules.yaml: scoped_sca_consumers), not a hard-coded identity.
# Paired with rules.yaml four_eyes.exemptions.scaChallenge.consume (ADR-0280 bar: ceremony-only
# service account, no human path rides on it).
allowed_reasons contains "service-sca-scoped-consumer" if {
	input.principal.type == "HUMAN"
	some consumer in data.rules.scoped_sca_consumers

	# The VERIFIED machine identity, never the display name: machine_named requires the PEP's
	# service_account == true marker AND client_id bound to the fixed name, so a person (or an
	# input without the marker) whose name happens to equal the principal gets nothing. The
	# explicit marker check also closes machine_named's phase-1 (marker-absent) fallback here: a
	# scoped consumer spends customer approvals, so it requires the current PEP ABI.
	input.principal.service_account == true
	machine_named(consumer.principal)
	input.action in consumer.actions
}

# Operator-approval queue (ApprovalResource, /api/v1/sca/approvals, #10041 slice 9b): the queue
# and each record expose the action, the party id and the maker id of every parked four-eyes SCA
# operation. Base operator-read-any is role-only, and both realm M2M clients
# (service-account-openbank-services, service-account-openbank-edge) are classified HUMAN with
# ROLE_OPERATOR in at least one realm, so without this veto both could read the queue. No M2M
# consumer exists (admin-ui forwards the operator's own token; no backend client calls it), so
# reading and deciding are human-operator only. Identity decides, never principal.type (#266).
prohibited if {
	machine_grant_ok
	input.action in {"scaChallenge.approval.read", "scaChallenge.approval.decide"}
}

# Only delegation's verified machine can attest a consumed connect approval.
mcp_connect_receipt_caller if {
    input.principal.service_account == true
    "ROLE_API" in input.principal.roles
    machine_named("service-account-openbank-delegation")
}

allowed_reasons contains "service-sca-mcp-connect-receipt" if {
    input.action == "scaChallenge.readMcpConnectReceipt"
    mcp_connect_receipt_caller
}

# The generic human operator SCA allowance cannot grant access to this projection.
prohibited if {
    input.action == "scaChallenge.readMcpConnectReceipt"
    not mcp_connect_receipt_caller
}
