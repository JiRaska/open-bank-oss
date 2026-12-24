#!/usr/bin/env bash
set -euo pipefail
REPO="$(git rev-parse --show-toplevel)"

REST_REGO=$REPO/openbank-libs/governance/policies/rest.rego
AGENTS_REGO=$REPO/openbank-infra/opa/policies/agents.rego
AGENTS_YAML=$REPO/openbank-libs/governance/agents-opa-data.yaml
RULES_YAML=$REPO/openbank-libs/governance/rules-opa-data.yaml
MANIFEST=$REPO/openbank-infra/opa/bundle.manifest

# Domestic-payment REST extension — CZK payment-rail allow reasons (ADR-0034 Phase 5, issue #266)
DOMESTIC_PAYMENT_REST_EXT=$(cat << 'REGO'
# SPDX-License-Identifier: Apache-2.0
# Domestic-payment REST extension (ADR-0034 Phase 5, issue #266).
# Extends openbank.rest with domestic-payment (CZK rail) allow reasons.
# Mounted alongside rest.rego in the same OPA bundle — OPA merges same-package rules.
#
# Actions gated (DomesticPaymentResource):
#   domestic-payment.create           — create a payment instruction (POST)
#   domestic-payment.read             — get payment by id
#   domestic-payment.list             — list payments
#   domestic-payment.transitionStatus — manual status transition (#paymentId)
#
# The action namespace is the money-path scope from rules.yaml (`domestic-payment.`,
# openbank-domestic-payment normalised) so the base four_eyes rule flags any future
# four-eyes verb (transfer/release/...) on this rail automatically. None of the four
# verbs above is four-eyes today; do NOT add four-eyes logic here — it is the base
# rest.rego's job, surfaced to the handler via AuthzDecision.attributes.
#
# Base rest.rego already grants: operator-read-any / compliance-read-any for
# *.read + *.list (covers the admin-ui BFF, which forwards the operator's own
# bearer token for GET list).

package openbank.rest

import rego.v1

# Human payment-desk writes: operators, admins and the dedicated payments-desk role
# may perform the full domestic-payment lifecycle (create a payment on behalf of a
# customer from the ops console / admin-ui BFF, resolve a stuck payment via
# transitionStatus). ROLE_PAYMENTS is included because the resource's own RBAC
# (@RolesAllowed) already treats it as an equal alternative to operator on every
# endpoint — enforcing OPA must not silently disable a legitimate human role.
allowed_reasons contains "operator-domestic-payment-write" if {
	input.principal.type == "HUMAN"
	some role in {"ROLE_OPERATOR", "ROLE_ADMIN", "ROLE_PAYMENTS"}
	role in input.principal.roles
	startswith(input.action, "domestic-payment.")
	not input.action in edge_only_domestic_actions
}

# Creating a payment BOUND to a delegated spend reservation (#16000) is the customer edge's
# act alone: the edge has already reserved the delegate's headroom and passes the reservation
# reference. No staff role and no other service account may reach it through the broad write
# rule above, whatever roles it holds; the edge is identified by the verified machine marker
# and client id (machine_named), never by a role. The service checks the same identity again.
edge_only_domestic_actions := {"domestic-payment.createDelegated"}

allowed_reasons contains "service-domestic-payment-delegated-create" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action == "domestic-payment.createDelegated"
}

# Read-only viewer path: the resource's RBAC (@RolesAllowed) admits ROLE_VIEWER on
# both GET endpoints (admin-ui read-only console, e.g. the demo viewer account).
# Base rest.rego's operator-read-any covers only OPERATOR/ADMIN, so without this rule
# flipping enforce would silently 403 every viewer read that RBAC admits today.
# Strictly read/list — a viewer can never create or transition a payment.
allowed_reasons contains "viewer-domestic-payment-read" if {
	input.principal.type == "HUMAN"
	"ROLE_VIEWER" in input.principal.roles
	input.action in {
		"domestic-payment.read",
		"domestic-payment.list",
	}
}

# M2M caller on the CZK rail (single verified in-repo caller):
#   - customer-edge (UpstreamClient, client_credentials SERVICE token): creates the
#     payment instruction after its own SCA gate (scaGate consumes the approved
#     challenge BEFORE forwarding, ADR-0021/ADR-0108) and polls the settlement-honest
#     status read (GET /{id}); ownership/IDOR is enforced at the edge.
# Deliberately narrow: domestic-payment.transitionStatus (settlement is driven by the
# in-process Temporal workflow + scheme pipeline, NOT via REST) and .list (admin-ui
# rides the human operator token) have NO in-repo M2M caller and stay human-only.
# standing-order executes via the Kafka standing-order.due.v1 event, not REST.
# A blanket SERVICE allow on a payment rail is forbidden (rules.yaml / ADR-0034).
#
# NOTE (found post-merge, issue tracked separately): AuthorizeInterceptor never
# emits principal.type == "SERVICE" — M2M callers authenticate via Keycloak
# client_credentials JWTs, which the interceptor classifies as HUMAN.
# customer-edge uses its OWN Keycloak client (unlike most backend services,
# which share `openbank-services`) — gate on its verified identity instead.
# ADR-0335 D5 — scoped payment initiators are DATA (rules.yaml: scoped_payment_initiators): the
# declared identity is admitted to the declared actions only. WHICH debtor account it may pay from
# is decided in domestic-payment's domain (InitiatorScope.Scoped), because that account is
# environment configuration, not repo data, and a ROLE_API-only caller with no declaration is
# refused there too (InitiatorScope.Undeclared).
allowed_reasons contains "service-scoped-payment-initiator" if {
	input.principal.type == "HUMAN"
	some initiator in data.rules.scoped_payment_initiators
	initiator.service == "openbank-domestic-payment"
	input.principal.service_account == true
	machine_named(initiator.principal)
	input.action in initiator.actions
}

allowed_reasons contains "service-domestic-payment-m2m" if {
	input.principal.type == "HUMAN"
	machine_named("service-account-openbank-edge")
	input.action in {
		"domestic-payment.create",
		"domestic-payment.read",
	}
}
REGO
)

CHECKSUM=$(printf '%s\n' \
    "$(cat "$REST_REGO")" \
    "$(echo "$DOMESTIC_PAYMENT_REST_EXT")" \
    "$(cat "$AGENTS_REGO")" \
    "$(cat "$AGENTS_YAML")" \
    "$(cat "$RULES_YAML")" \
    "$(cat "$MANIFEST")" | \
  (command -v sha256sum >/dev/null 2>&1 && sha256sum || shasum -a 256) | cut -c1-16)

OUT=$REPO/openbank-infra/gitops/components/payments/domestic-payment-opa-bundle.yaml

{
  echo "# GENERATED by gen-domestic-payment-opa-bundle.sh — do not hand-edit."
  echo "# Source: rest.rego + domestic_payment_rest_ext.rego + agents.rego + agents-opa-data.yaml + rules-opa-data.yaml + bundle.manifest"
  echo "apiVersion: v1"
  echo "kind: ConfigMap"
  echo "metadata:"
  echo "  name: domestic-payment-opa-bundle"
  echo "  namespace: payments"
  echo "  labels:"
  echo "    app.kubernetes.io/name: domestic-payment"
  echo "    app.kubernetes.io/part-of: payments"
  echo "  annotations:"
  echo "    openbank.tech/policy-checksum: \"$CHECKSUM\""
  echo "data:"
  echo "  rest.rego: |"
  sed 's/^/    /' "$REST_REGO" | sed 's/[[:space:]]*$//'
  echo "  domestic_payment_rest_ext.rego: |"
  echo "$DOMESTIC_PAYMENT_REST_EXT" | sed 's/^/    /' | sed 's/[[:space:]]*$//'
  echo "  agents.rego: |"
  sed 's/^/    /' "$AGENTS_REGO" | sed 's/[[:space:]]*$//'
  echo "  agents-data.yaml: |"
  sed 's/^/    /' "$AGENTS_YAML" | sed 's/[[:space:]]*$//'
  echo "  rules-data.yaml: |"
  sed 's/^/    /' "$RULES_YAML" | sed 's/[[:space:]]*$//'
  echo "  manifest.json: |"
  sed 's/^/    /' "$MANIFEST" | sed 's/[[:space:]]*$//'
  printf '\n'
} > "$OUT"

echo "wrote $OUT (checksum $CHECKSUM)"

# Sync the Rollout pod-roll annotation so a policy change always triggers a rollout
# (subPath mounts do NOT hot-reload — same pattern as gen-sca-opa-bundle.sh).
# payments-services.yaml holds SEVERAL payment-rail Rollouts in one file; the sed is
# anchored on the trailing "# domestic-payment-opa-bundle" marker so it can never
# stomp another rail's checksum when sepa/instant/swift get their own bundles.
ROLLOUT=$REPO/openbank-infra/gitops/components/payments/payments-services.yaml
if [ -f "$ROLLOUT" ]; then
  sed -i.bak "s|openbank.tech/policy-checksum: \"[^\"]*\" # domestic-payment-opa-bundle|openbank.tech/policy-checksum: \"$CHECKSUM\" # domestic-payment-opa-bundle|" "$ROLLOUT"
  rm -f "${ROLLOUT}.bak"
  echo "patched $ROLLOUT domestic-payment annotation → $CHECKSUM"
fi
