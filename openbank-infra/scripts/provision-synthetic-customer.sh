#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Provision the bank-owned canary customer of ADR-0331 in the LIVE sandbox: the owner step the
# repository cannot do, because the customers realm is imported from Vault on cold start only.
#
#   ./openbank-infra/scripts/provision-synthetic-customer.sh            # persona "retail"
# Transfer requires explicit owner approval and an existing active dedicated party; see the
# synthetic-transfer fixture README. The transfer persona never creates a party.
#
# What it does, in order, and why each step is here:
#   1. Creates the SYNTHETIC party in party-service (ROLE_ADMIN), unless SYNTHETIC_PARTY_ID is
#      given. The party holds no personal data (ADR-0252); its email is a bank-owned address.
#   2. Creates the client from customers-realm-template.json WITHOUT its secret placeholder, so
#      Keycloak generates the secret. Then shapes the service-account user: realm role
#      ROLE_CUSTOMER and nothing else, attribute party_id = the party from step 1.
#   3. Stores the generated secret in OpenBao (openbank/keycloak/synthetic-<persona>,
#      client_secret) for the journey CronJob's ExternalSecret.
#   4. Adds the same client and service-account user, with the real secret and party id, to the
#      realm-import JSON in OpenBao, so a cold-started realm keeps the identity (runbook 0009).
#   5. Mints a token through the PUBLIC issuer (customer-edge pins it) and prints the claims that
#      matter. It never prints the secret or the token.
#
# Needs: kubectl on the sandbox cluster, jq, curl, python3, and run from the repo root.
#   - party-service needs an operator holding ROLE_ADMIN. The script signs you in through the
#     browser with the operator CLI client openbank-ops-cli (PKCE, loopback redirect, #10905)
#     and keeps the token in memory only. PARTY_ADMIN_TOKEN skips the browser.
#   - The Keycloak admin user/password default to the keycloak-bootstrap Secret
#     (KC_ADMIN_USER/KC_ADMIN_PASSWORD override).
#   - OpenBao: with a local `bao` CLI the script signs you in through the browser with the
#     narrow SSO role openbank-sso-writer (runbook 0027: MFA, 15-minute token, write on
#     keycloak/* and the realm-import blobs only) over a port-forward. VAULT_TOKEN/BAO_TOKEN
#     skip the sign-in. The break-glass root token is not needed and should not be used.
#
# Re-running is safe: an existing client is reused, its secret is not rotated, and the
# realm-import entry is replaced rather than duplicated.
set -euo pipefail

PERSONA="${PERSONA:-retail}"
CLIENT_ID="openbank-synthetic-${PERSONA}"
SA_USER="service-account-${CLIENT_ID}"
REALM="openbank-customers"
TEMPLATE="openbank-infra/gitops/components/keycloak/customers-realm-template.json"
if [[ "$PERSONA" == transfer ]]; then TEMPLATE="openbank-infra/sandbox/synthetic-transfer/customer-persona.json"; fi
DEFAULT_PUBLIC_ISSUER="https://kc.open-bank.tech/realms/${REALM}"
PUBLIC_ISSUER="${PUBLIC_ISSUER:-$DEFAULT_PUBLIC_ISSUER}"
KV_SECRET_PATH="openbank/keycloak/synthetic-${PERSONA}"
KV_REALM_PATH="openbank/keycloak-customers-realm-import"
REALM_FIELD="openbank-customers-realm.json"
NS_KC=iam NS_VAULT=vault NS_PARTY=party
OPERATOR_REALM_URL="${OPERATOR_REALM_URL:-https://kc.open-bank.tech/realms/openbank}"

for tool in kubectl jq curl python3; do command -v "$tool" >/dev/null || { echo "ERROR: $tool not found" >&2; exit 1; }; done
[[ -f "$TEMPLATE" ]] || { echo "ERROR: run from the repo root ($TEMPLATE not found)" >&2; exit 1; }

prompt_secret() { # var_name prompt_text
  local __var="$1" __prompt="$2" __val
  if [[ -n "${!__var:-}" ]]; then return; fi
  read -r -s -p "$__prompt: " __val
  echo >&2
  printf -v "$__var" '%s' "$__val"
}

CLIENT_JSON="$(jq -c --arg id "$CLIENT_ID" '.clients[] | select(.clientId == $id) | del(.secret)' "$TEMPLATE")"
[[ -n "$CLIENT_JSON" ]] || { echo "ERROR: $CLIENT_ID is not declared in $TEMPLATE" >&2; exit 1; }

TRANSFER_UNBOUND_PARTY="00000000-0000-0000-0000-000000000000"
if [[ "${ENABLE_TRANSFER_PERSONA:-0}" == 1 && "$PERSONA" != transfer ]]; then
  echo "ERROR: ENABLE_TRANSFER_PERSONA=1 requires PERSONA=transfer" >&2
  exit 1
fi
if [[ "$PERSONA" == transfer ]]; then
  [[ "${ENABLE_TRANSFER_PERSONA:-0}" == 1 ]] || { echo "ERROR: transfer persona requires ENABLE_TRANSFER_PERSONA=1 after owner approval" >&2; exit 1; }
  [[ "${SYNTHETIC_PARTY_ID:-}" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ &&
    "$SYNTHETIC_PARTY_ID" != "$TRANSFER_UNBOUND_PARTY" ]] || { echo "ERROR: an existing transfer SYNTHETIC_PARTY_ID is required" >&2; exit 1; }
  [[ -n "${PARTY_ADMIN_TOKEN:-}" ]] || { echo "ERROR: PARTY_ADMIN_TOKEN is required to verify the transfer fixture party" >&2; exit 1; }
  [[ "$PUBLIC_ISSUER" == "$DEFAULT_PUBLIC_ISSUER" ]] || { echo "ERROR: transfer persona requires the sandbox customers issuer" >&2; exit 1; }
  [[ "${SKIP_OPENBAO:-0}" != 1 ]] || { echo "ERROR: transfer persona requires persistent realm configuration" >&2; exit 1; }
  [[ "$(kubectl config current-context)" == openbank-sandbox ]] ||
    { echo "ERROR: transfer persona provisioning requires the openbank-sandbox context" >&2; exit 1; }
  kubectl() { command kubectl --context openbank-sandbox "$@"; }

  kubectl -n "$NS_PARTY" port-forward svc/party-service 18111:8111 >/dev/null 2>&1 &
  PF=$!
  trap 'kill "$PF" 2>/dev/null || true' EXIT
  party="$(printf 'Authorization: Bearer %s\n' "$PARTY_ADMIN_TOKEN" | curl -fsS --retry 4 \
    --retry-connrefused --retry-delay 1 -m 10 -H @- "http://127.0.0.1:18111/api/v1/parties/$SYNTHETIC_PARTY_ID")"
  kill "$PF" 2>/dev/null || true
  wait "$PF" 2>/dev/null || true
  trap - EXIT
  jq -e --arg id "$SYNTHETIC_PARTY_ID" '
    .id == $id and .classification == "SYNTHETIC" and .status == "ACTIVE" and
    .partyType == "INDIVIDUAL" and .legalName == "OpenBank Synthetic Customer transfer"
  ' <<<"$party" >/dev/null || { echo "ERROR: party is not the active dedicated transfer fixture" >&2; exit 1; }
  unset party PARTY_ADMIN_TOKEN
fi

KC_POD="$(kubectl -n "$NS_KC" get pods -l app.kubernetes.io/name=keycloak -o jsonpath='{.items[0].metadata.name}')"
# kcadm keeps its session in a file; /tmp because the pod's root filesystem may be read-only.
kc() { kubectl -n "$NS_KC" exec -i "$KC_POD" -- /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm-synthetic.config; }

# Operator sign-in through the browser: authorization code + PKCE with the public operator CLI
# client, redirect to a one-shot loopback listener. Prints only the sign-in URL; the token goes
# to stdout of this function and nowhere else.
operator_token() {
  python3 - "$OPERATOR_REALM_URL" <<'PY'
import base64, hashlib, http.server, json, os, secrets, subprocess, sys, urllib.parse, urllib.request
realm = sys.argv[1]
verifier = secrets.token_urlsafe(64)
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
state = secrets.token_urlsafe(16)
result = {}
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        ok = q.get("state", [""])[0] == state and "code" in q
        if ok: result["code"] = q["code"][0]
        self.send_response(200); self.send_header("Content-Type", "text/plain"); self.end_headers()
        self.wfile.write(b"Signed in; you can close this tab." if ok else b"Sign-in failed.")
srv = http.server.HTTPServer(("127.0.0.1", 0), H)
redirect = f"http://127.0.0.1:{srv.server_port}/callback"
url = realm + "/protocol/openid-connect/auth?" + urllib.parse.urlencode({
    "client_id": "openbank-ops-cli", "response_type": "code", "scope": "openid",
    "redirect_uri": redirect, "code_challenge": challenge, "code_challenge_method": "S256", "state": state})
print("==> sign in as an operator holding ROLE_ADMIN:", url, file=sys.stderr)
subprocess.run(["open", url], check=False, stderr=subprocess.DEVNULL) if sys.platform == "darwin" else None
import time
deadline = time.monotonic() + 300
srv.timeout = 5
while "code" not in result and time.monotonic() < deadline:
    srv.handle_request()
if "code" not in result:
    sys.exit("ERROR: no sign-in completed within 5 minutes")
body = urllib.parse.urlencode({"grant_type": "authorization_code", "client_id": "openbank-ops-cli",
    "code": result["code"], "redirect_uri": redirect, "code_verifier": verifier}).encode()
with urllib.request.urlopen(realm + "/protocol/openid-connect/token", body, timeout=20) as resp:
    print(json.load(resp)["access_token"])
PY
}

# --- 0. kcadm session, and the operator CLI client ------------------------------------------
if [[ -z "${KC_ADMIN_USER:-}" ]]; then
  KC_ADMIN_USER="$(kubectl -n "$NS_KC" get secret keycloak-bootstrap -o jsonpath='{.data.admin-username}' | base64 -d)"
fi
if [[ -z "${KC_ADMIN_PASSWORD:-}" ]]; then
  KC_ADMIN_PASSWORD="$(kubectl -n "$NS_KC" get secret keycloak-bootstrap -o jsonpath='{.data.admin-password}' | base64 -d)"
fi
echo "==> logging kcadm in (inside the Keycloak pod)"
# The password goes over stdin and is read INSIDE the pod: `kubectl exec` arguments travel in the
# API request URL, where the API server's audit log can record them, so no secret may be one.
printf '%s\n' "$KC_ADMIN_PASSWORD" | kubectl -n "$NS_KC" exec -i "$KC_POD" -- sh -c \
  'read -r PW; exec /opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm-synthetic.config \
     --server http://localhost:8080 --realm master --user "$1" --password "$PW"' sh "$KC_ADMIN_USER" >/dev/null
unset KC_ADMIN_PASSWORD

# openbank-ops-cli (#10905) is declared in realm-template.json and held to its shape by the
# ops-cli-client-contract gate, but the live realm predates it, so a browser sign-in would get
# "Client not found". Create it from that reviewed template entry if it is missing.
if [[ -z "${PARTY_ADMIN_TOKEN:-}" && -z "${SYNTHETIC_PARTY_ID:-}" ]]; then
  OPS_CID="$(kc get clients -r openbank -q clientId=openbank-ops-cli --fields id --format csv --noquotes | head -1)"
  if [[ -z "$OPS_CID" ]]; then
    echo "==> creating the operator CLI client openbank-ops-cli in realm openbank (from realm-template.json)"
    jq -c '.clients[] | select(.clientId == "openbank-ops-cli")' openbank-infra/gitops/components/keycloak/realm-template.json \
      | kc create clients -r openbank -f - >/dev/null
  fi
fi

# --- 1. the SYNTHETIC party -------------------------------------------------------------
if [[ -z "${SYNTHETIC_PARTY_ID:-}" ]]; then
  if [[ -z "${PARTY_ADMIN_TOKEN:-}" ]]; then
    PARTY_ADMIN_TOKEN="$(operator_token)"
  fi
  ROLES="$(cut -d. -f2 <<<"$PARTY_ADMIN_TOKEN" | tr '_-' '/+' | awk '{ l=length($0)%4; if (l) $0=$0 substr("===",1,4-l); print }' \
    | base64 -d 2>/dev/null | jq -c '.realm_access.roles // []')"
  jq -e 'index("ROLE_ADMIN")' <<<"$ROLES" >/dev/null || { echo "ERROR: the signed-in operator does not hold ROLE_ADMIN" >&2; exit 1; }
  echo "==> creating the SYNTHETIC party"
  kubectl -n "$NS_PARTY" port-forward svc/party-service 18111:8111 >/dev/null 2>&1 &
  PF=$!
  trap 'kill $PF 2>/dev/null || true' EXIT
  sleep 4
  BODY="$(jq -nc --arg p "$PERSONA" '{partyType:"INDIVIDUAL", legalName:("OpenBank Synthetic Customer " + $p),
    email:("canary-" + $p + "@synthetic.open-bank.tech"), classification:"SYNTHETIC",
    consentGdpr:false, consentMarketing:false}')"
  RESP="$(printf 'Authorization: Bearer %s\n' "$PARTY_ADMIN_TOKEN" | curl -sS -m 20 -X POST \
    -H @- -H 'Content-Type: application/json' -H "Idempotency-Key: synthetic-customer-${PERSONA}" \
    -d "$BODY" -w '\n%{http_code}' http://127.0.0.1:18111/api/v1/parties)"
  CODE="${RESP##*$'\n'}"
  [[ "$CODE" == 201 || "$CODE" == 200 ]] || { echo "ERROR: party-service answered $CODE" >&2; exit 1; }
  SYNTHETIC_PARTY_ID="$(jq -r '.id' <<<"${RESP%$'\n'*}")"
  [[ "$(jq -r '.classification' <<<"${RESP%$'\n'*}")" == SYNTHETIC ]] || { echo "ERROR: party is not SYNTHETIC" >&2; exit 1; }
  kill $PF 2>/dev/null || true
  wait $PF 2>/dev/null || true
  unset PARTY_ADMIN_TOKEN
fi
echo "    party: $SYNTHETIC_PARTY_ID"

# --- 2. the client and its service-account user -----------------------------------------

find_customer_client() {
  kc get clients -r "$REALM" -q clientId="$CLIENT_ID" --fields id,clientId |
    jq -er --arg id "$CLIENT_ID" '[.[] | select(.clientId == $id) | .id] |
      if length > 1 then error("duplicate exact client IDs") else (.[0] // "") end'
}

CID="$(find_customer_client)"
if [[ -z "$CID" ]]; then
  echo "==> creating client $CLIENT_ID (Keycloak generates the secret)"
  printf '%s' "$CLIENT_JSON" | kc create clients -r "$REALM" -f - >/dev/null
  CID="$(find_customer_client)"
  [[ -n "$CID" ]] || { echo "ERROR: created client was not returned by the issuer" >&2; exit 1; }
else
  echo "==> client $CLIENT_ID exists; reusing it and its secret"
fi
if [[ "$PERSONA" == transfer ]]; then
  transfer_user="$(kc get "clients/$CID/service-account-user" -r "$REALM")"
  bound_party="$(jq -er '(.attributes.party_id // []) |
      if length > 1 then error("multiple party bindings") else (.[0] // "") end' <<<"$transfer_user")"
  [[ -z "$bound_party" || "$bound_party" == "$TRANSFER_UNBOUND_PARTY" || "$bound_party" == "$SYNTHETIC_PARTY_ID" ]] ||
    { echo "ERROR: transfer client is already bound to another party" >&2; exit 1; }
  transfer_client="$(kc get "clients/$CID" -r "$REALM")"
  jq -e --arg id "$CLIENT_ID" '
    .clientId == $id and .protocol == "openid-connect" and .publicClient == false and
    .fullScopeAllowed == false and .standardFlowEnabled == false and .implicitFlowEnabled == false and
    .directAccessGrantsEnabled == false and .serviceAccountsEnabled == true and
    (.authorizationServicesEnabled != true) and
    (.attributes["client_credentials.use_refresh_token"] == "false") and
    (.attributes["standard.token.exchange.enabled"] != "true") and (.enabled | type == "boolean")
  ' <<<"$transfer_client" >/dev/null || { echo "ERROR: transfer client settings differ from the approved scope" >&2; exit 1; }
  transfer_client_enabled="$(jq -r '.enabled' <<<"$transfer_client")"
  transfer_user_enabled="$(jq -er '.enabled | select(type == "boolean") | tostring' <<<"$transfer_user")"
  if [[ "$transfer_client_enabled" == true && ( "$bound_party" != "$SYNTHETIC_PARTY_ID" || "$transfer_user_enabled" != true ) ]]; then
    echo "ERROR: enabled transfer client is not already bound to the approved fixture" >&2
    exit 1
  fi
  unset transfer_client transfer_user
  realm_scope="$(kc get "clients/$CID/scope-mappings/realm" -r "$REALM" | jq -c '[.[].name] | sort')"
  if [[ "$realm_scope" == '[]' && "$transfer_client_enabled" == false ]]; then
    customer_role="$(kc get roles/ROLE_CUSTOMER -r "$REALM" | jq -ec '[{id, name}]')"
    printf '%s\n' "$customer_role" | kc create "clients/$CID/scope-mappings/realm" -r "$REALM" -f - >/dev/null
  else
    [[ "$realm_scope" == '["ROLE_CUSTOMER"]' ]] || { echo "ERROR: transfer client has unexpected realm scope" >&2; exit 1; }
  fi
  for scope_kind in default-client-scopes optional-client-scopes; do
    assignments="$(kc get "clients/$CID/$scope_kind" -r "$REALM")"
    jq -e 'type == "array" and length == 0' <<<"$assignments" >/dev/null ||
      { echo "ERROR: transfer client has unexpected client scopes" >&2; exit 1; }
  done
  scope_mappings="$(kc get "clients/$CID/scope-mappings" -r "$REALM")"
  jq -e '([(.realmMappings // [])[].name] | sort) == ["ROLE_CUSTOMER"] and
    ((.clientMappings // {}) | length == 0)' <<<"$scope_mappings" >/dev/null ||
    { echo "ERROR: transfer client has unexpected scope mappings" >&2; exit 1; }
fi
# An existing client keeps its mappers from the day it was created; add any the template has
# gained since (e.g. preferred-username, which the trust list depends on). Never removes one.
LIVE_MAPPERS="$(kc get "clients/$CID/protocol-mappers/models" -r "$REALM" --fields name --format csv --noquotes)"
while IFS= read -r mapper; do
  name="$(jq -r .name <<<"$mapper")"
  if ! grep -qxF "$name" <<<"$LIVE_MAPPERS"; then
    if [[ "$PERSONA" == transfer && "$transfer_client_enabled" == true ]]; then
      echo "ERROR: enabled transfer client is missing an approved mapper" >&2; exit 1
    fi
    echo "==> adding protocol mapper $name to $CLIENT_ID"
    printf '%s' "$mapper" | kc create "clients/$CID/protocol-mappers/models" -r "$REALM" -f - >/dev/null
  fi
done < <(jq -c '.protocolMappers[]' <<<"$CLIENT_JSON")
live_mappers="$(kc get "clients/$CID/protocol-mappers/models" -r "$REALM")"
# An existing mapper keeps the config from the day it was created. A stale
# included.client.audience value names a client this realm does not have, so Keycloak
# drops the audience. The provisioner never rewrites that mapper; the owner deletes it.
if ! jq -ne --argjson template "$CLIENT_JSON" --argjson live "$live_mappers" '
  def audience_keys: (.config // {}) | with_entries(select(.key | test("audience")));
  [$template.protocolMappers[] | select(.name | test("audience$"))] as $wanted |
  all($wanted[];
    . as $mapper |
    ($live | map(select(.name == $mapper.name)) | first) as $found |
    $found != null and ($found | audience_keys) == ($mapper | audience_keys)
  )
' >/dev/null; then
  echo "ERROR: $CLIENT_ID still has a stale audience mapper" >&2
  echo "ERROR: delete the stale openbank-edge-audience mapper, then re-run provisioning" >&2
  exit 1
fi
if [[ "$PERSONA" == transfer ]]; then
  jq -e --argjson template "$CLIENT_JSON" '
    def mapper_shape: map({name, protocol, protocolMapper, consentRequired: (.consentRequired // false), config}) | sort_by(.name);
    mapper_shape == ($template.protocolMappers | mapper_shape)
  ' <<<"$live_mappers" >/dev/null || {
    echo "ERROR: transfer client mappers differ from the approved scope" >&2
    echo "ERROR: delete the stale openbank-edge-audience mapper, then re-run provisioning" >&2
    exit 1
  }
fi
SA_ID="$(kc get "clients/$CID/service-account-user" -r "$REALM" --fields id --format csv --noquotes)"
kc add-roles -r "$REALM" --uid "$SA_ID" --rolename ROLE_CUSTOMER >/dev/null
kc update "users/$SA_ID" -r "$REALM" -s "attributes.party_id=[\"$SYNTHETIC_PARTY_ID\"]" >/dev/null
EXTRA="$(kc get "users/$SA_ID/role-mappings/realm" -r "$REALM" --fields name --format csv --noquotes \
  | grep -vxE 'ROLE_CUSTOMER|default-roles-openbank-customers|offline_access|uma_authorization' || true)"
[[ -z "$EXTRA" ]] || { echo "ERROR: $SA_USER holds extra realm roles: $EXTRA" >&2; exit 1; }
SECRET="$(kc get "clients/$CID/client-secret" -r "$REALM" --fields value --format csv --noquotes)"
[[ -n "$SECRET" ]] || { echo "ERROR: could not read the generated client secret" >&2; exit 1; }

verify_customer_token() {
  echo "==> minting a token through $PUBLIC_ISSUER and checking its claims"
  TOKEN="$(printf 'grant_type=client_credentials&client_id=%s&client_secret=%s' "$CLIENT_ID" "$SECRET" \
    | curl -fsS -m 20 -d @- "$PUBLIC_ISSUER/protocol/openid-connect/token" | jq -r '.access_token // empty')"
  [[ -n "$TOKEN" ]] || { echo "ERROR: no token from the public issuer" >&2; exit 1; }
  PAYLOAD="$(cut -d. -f2 <<<"$TOKEN" | tr '_-' '/+' | awk '{ l=length($0)%4; if (l) $0=$0 substr("===",1,4-l); print }' | base64 -d 2>/dev/null)"
  unset TOKEN
  jq '{iss, preferred_username, party_id, roles: .realm_access.roles}' <<<"$PAYLOAD"
  FAIL=0
  [[ "$(jq -r .iss <<<"$PAYLOAD")" == "$PUBLIC_ISSUER" ]] || { echo "!! iss is not the public issuer"; FAIL=1; }
  [[ "$(jq -r .party_id <<<"$PAYLOAD")" == "$SYNTHETIC_PARTY_ID" ]] || { echo "!! party_id mismatch"; FAIL=1; }
  jq -e '.realm_access.roles | index("ROLE_CUSTOMER")' <<<"$PAYLOAD" >/dev/null || { echo "!! ROLE_CUSTOMER missing"; FAIL=1; }
  [[ "$(jq -r .preferred_username <<<"$PAYLOAD")" == "$SA_USER" ]] || { echo "!! preferred_username is not $SA_USER"; FAIL=1; }
  if [[ "$PERSONA" == transfer ]]; then
    jq -e --arg client "$CLIENT_ID" '
      .azp == $client and (.sub | type == "string" and length > 0) and
      (.realm_access.roles | sort == ["ROLE_CUSTOMER"]) and
      (.aud | if type == "string" then [.] else . end) == ["openbank-edge"]
    ' <<<"$PAYLOAD" >/dev/null || { echo "ERROR: transfer token scope does not match the approved identity" >&2; FAIL=1; }
  fi
  [[ $FAIL == 0 ]] || return 1
}

# --- 3 + 4. OpenBao ------------------------------------------------------------------------
# SKIP_OPENBAO=1 re-runs only the Keycloak shaping and the claims check, e.g. after the template
# gained a mapper, without a second OpenBao sign-in. The secret is unchanged by such a run.
BAO_PF=""
transfer_pending_activation=0
cleanup_provisioning() {
  local result=$?
  if [[ "$transfer_pending_activation" == 1 ]]; then
    kc update "clients/$CID" -r "$REALM" -s "enabled=$transfer_client_enabled" >/dev/null ||
      echo "ERROR: failed to restore the transfer client enabled state" >&2
    kc update "users/$SA_ID" -r "$REALM" -s "enabled=$transfer_user_enabled" >/dev/null ||
      echo "ERROR: failed to restore the transfer user enabled state" >&2
  fi
  if [[ -n "$BAO_PF" ]]; then kill "$BAO_PF" 2>/dev/null || true; fi
  return "$result"
}
trap cleanup_provisioning EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
if [[ "${SKIP_OPENBAO:-0}" != 1 ]]; then
if [[ -z "${VAULT_TOKEN:-}" && -n "${BAO_TOKEN:-}" ]]; then VAULT_TOKEN="$BAO_TOKEN"; fi
if command -v bao >/dev/null; then
  # Local CLI over a port-forward (OpenBao has no ingress). The token lives in this process's
  # environment only, never in a `kubectl exec` command line.
  kubectl -n "$NS_VAULT" port-forward svc/openbao 18200:8200 >/dev/null 2>&1 &
  BAO_PF=$!
  sleep 4
  # #18710: every OpenBao listener is TLS; the cert carries a 127.0.0.1 SAN, so trusting the
  # issuing CA (from the listener's own Secret) is enough to verify it through the port-forward.
  BAO_CA_FILE="$(mktemp)"
  kubectl -n "$NS_VAULT" get secret openbao-tls -o jsonpath='{.data.ca\.crt}' | base64 -d >"$BAO_CA_FILE"
  export BAO_ADDR=https://127.0.0.1:18200 BAO_CACERT="$BAO_CA_FILE"
  if [[ -z "${VAULT_TOKEN:-}" ]]; then
    echo "==> signing in to OpenBao as openbank-sso-writer (browser, MFA)"
    VAULT_TOKEN="$(command bao login -method=oidc -token-only role=openbank-sso-writer)"
  fi
  # Stdin protocol kept identical to the in-pod variant below: first line is the token.
  bao() { local t; IFS= read -r t; BAO_TOKEN="$t" command bao "$@"; }
else
  prompt_secret VAULT_TOKEN "OpenBao token with write on openbank/keycloak/*"
  # The token is the FIRST stdin line, read inside the pod (never an exec argument, see above);
  # whatever follows on stdin is left for bao itself, e.g. a `key=-` value.
  bao() { kubectl -n "$NS_VAULT" exec -i openbao-0 -- sh -c 'read -r BAO_TOKEN; export BAO_TOKEN; exec bao "$@"' sh "$@"; }
fi

echo "==> reading the realm-import JSON at $KV_REALM_PATH"
# Read-modify-write of the WHOLE entry: openbank-sso-writer grants create/update/read but not
# patch (runbook 0027), and a plain put replaces every field, so the other fields are carried.
REALM_ENTRY="$(printf '%s\n' "$VAULT_TOKEN" | bao kv get -format=json "$KV_REALM_PATH")"
ENTRY="$(jq -ce '.data.data' <<<"$REALM_ENTRY")"
REALM_VERSION="$(jq -er '.data.metadata.version | select(type == "number" and . > 0)' <<<"$REALM_ENTRY")"
CURRENT="$(jq -r --arg f "$REALM_FIELD" '.[$f]' <<<"$ENTRY")"
if [[ "$PERSONA" == transfer ]]; then
  jq -e --arg id "$CLIENT_ID" --arg user "$SA_USER" --arg party "$SYNTHETIC_PARTY_ID" --arg unbound "$TRANSFER_UNBOUND_PARTY" '
    [.clients[] | select(.clientId == $id)] as $clients |
    [(.users // [])[] | select(.username == $user or .serviceAccountClientId == $id)] as $users |
    ($clients | length <= 1) and ($users | length <= 1) and
    all($users[]; .username == $user and .serviceAccountClientId == $id and
        ((.attributes.party_id // []) as $ids | $ids == [] or $ids == [$party] or $ids == [$unbound]))
  ' <<<"$CURRENT" >/dev/null || { echo "ERROR: persisted transfer identity is already bound differently" >&2; exit 1; }
  if [[ "$transfer_client_enabled" == false ]]; then
    transfer_pending_activation=1
    kc update "users/$SA_ID" -r "$REALM" -s enabled=true >/dev/null
    kc update "clients/$CID" -r "$REALM" -s enabled=true >/dev/null
  fi
  verify_customer_token
  IMPORT_SCOPE="$(jq -ce --arg id "$CLIENT_ID" '.scopeMappings[] | select(.client == $id)' "$TEMPLATE")"
  CLIENT_JSON="$(jq -c '.enabled = true' <<<"$CLIENT_JSON")"
else
  IMPORT_SCOPE=null
fi
UPDATED="$(jq -c --argjson client "$CLIENT_JSON" --arg secret "$SECRET" --arg party "$SYNTHETIC_PARTY_ID" \
  --arg id "$CLIENT_ID" --arg user "$SA_USER" --argjson scope "$IMPORT_SCOPE" '
  .clients = ([.clients[] | select(.clientId != $id)] + [$client + {secret: $secret}])
  | .users = ([(.users // [])[] | select(.username != $user)]
      + [{username: $user, enabled: true, serviceAccountClientId: $id,
          realmRoles: ["ROLE_CUSTOMER"], attributes: {party_id: [$party]}}])
  | if $scope == null then . else
      .scopeMappings = ([(.scopeMappings // [])[] | select(.client != $id)] + [$scope])
    end' <<<"$CURRENT")"
NEW_ENTRY="$(jq -c --arg f "$REALM_FIELD" --arg v "$UPDATED" '.[$f] = $v' <<<"$ENTRY")"
echo "==> storing the client secret at $KV_SECRET_PATH"
printf '%s\n%s' "$VAULT_TOKEN" "$SECRET" | bao kv put "$KV_SECRET_PATH" client_secret=- >/dev/null
echo "==> recording the current identity in the realm import"
printf '%s\n%s' "$VAULT_TOKEN" "$NEW_ENTRY" | bao kv put -cas="$REALM_VERSION" "$KV_REALM_PATH" - >/dev/null
transfer_pending_activation=0
unset ENTRY CURRENT UPDATED NEW_ENTRY REALM_ENTRY
fi

if [[ "$PERSONA" != transfer ]]; then verify_customer_token; fi
unset SECRET
echo "OK — $SA_USER is a SYNTHETIC customer (party $SYNTHETIC_PARTY_ID). customer-edge honours its taint wherever OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS lists it (customer-edge.yaml), once that manifest is deployed."
