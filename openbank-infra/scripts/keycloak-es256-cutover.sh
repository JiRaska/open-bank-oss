#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# keycloak-es256-cutover.sh — switch the LIVE realms' token signing from RS256 to ES256 (ADR-0391).
#
# Realm import runs on cold start only, so the template change does not reach a running realm.
# This script applies the same change, in the only safe order:
#
#   1. add an ecdsa-generated P-256 key provider (priority 200) — tokens are unchanged by this alone
#   2. pin the relying parties that cannot take ES256 yet:
#        openbank           openbao, openbank-glitchtip        id.token.signed.response.alg=RS256
#   3. set defaultSignatureAlgorithm=ES256
#
# The bank-hosted MCP clients (openbank-customers, mcp-bank-hosted-*) were pinned to RS256 by the
# first cutover. `hosted-es256` moves them to ES256 once HostedBankCustody's pin set
# (secret platform/mcp-hosted-oauth-site, bankSigningKeys) carries the realm's live ES256 kid.
#
# The staff realm's RSA key stays enabled: OpenBao, GlitchTip and GoAlert still take RS256 ID tokens.
# This script does NOT pin resource servers (that is the gitops change, deployed afterwards).
#
# `remove-customer-rsa` retires the RSA SIGNING key of openbank-customers (no customer client needs
# RS256 bank signing). It DISABLES the `rsa-generated` provider (enabled=false, active=false) rather
# than deleting it, so it is reversible; it is idempotent, and it REFUSES unless the realm default is
# ES256, every customer client's bank-signed algorithm attribute is ES256 or unset, and
# HostedBankCustody's pin set (mcp-hosted-oauth-site bankSigningKeys) holds no RSA key.
# `rsa-enc-generated` (an ENCRYPTION key) is out of scope and left alone.
#
# Usage (owner, from a shell with kubectl access to the cluster):
#   openbank-infra/scripts/keycloak-es256-cutover.sh plan       # read-only: current state
#   openbank-infra/scripts/keycloak-es256-cutover.sh apply      # steps 1-3, then verify
#   openbank-infra/scripts/keycloak-es256-cutover.sh verify     # read-only: assert the end state
#   openbank-infra/scripts/keycloak-es256-cutover.sh rollback   # defaultSignatureAlgorithm=RS256
#   openbank-infra/scripts/keycloak-es256-cutover.sh hosted-es256  # bank-hosted clients -> ES256
#   openbank-infra/scripts/keycloak-es256-cutover.sh remove-customer-rsa  # disable customers RSA signing key
#
# Afterwards, mirror the change into the OpenBao realm-import blobs (runbook 0009) so a
# disaster-recovery cold start keeps it.
set -euo pipefail

MODE="${1:-plan}"
NS_KC="${NS_KC:-iam}"
ISSUER_BASE="${ISSUER_BASE:-https://kc.open-bank.tech}"
CFG=/tmp/kcadm-es256-cutover.config
EC_PROVIDER=ecdsa-p256-token-signing
REALMS=(openbank openbank-customers)
RSA_PROVIDER=rsa-generated
# Per realm: must the public JWKS still carry an RS256 signing key?
#   openbank            yes — OpenBao, GlitchTip and GoAlert take RS256 ID tokens (pinned below)
#   openbank-customers  no  — no customer client needs RS256 bank signing (remove-customer-rsa)
rs256_required() { [[ "$1" == openbank ]]; }
# Attributes where the CLIENT signs with its own key; every other *.alg signature attribute is
# bank-signed (same rule as .github/scripts/gen-signing-algorithm-inventory.py).
CLIENT_SIGNED_ATTRS="token.endpoint.auth.signing.alg request.object.signature.alg"

pins_for() {
  case "$1" in
    openbank) printf '%s\n' "openbao id.token.signed.response.alg" "openbank-glitchtip id.token.signed.response.alg" \
      "goalert id.token.signed.response.alg" ;;
  esac
}

# Clients that are pinned in the template but known NOT to exist in this live realm. A missing pinned
# client is otherwise a verify FAILURE: silently skipping it is how verify would pass vacuously
# after a rename. Example: ABSENT_OK="openbank/openbank-glitchtip".
ABSENT_OK="${ABSENT_OK:-}"
absent_ok() { [[ " $ABSENT_OK " == *" $1/$2 "* ]]; }

# KC_DOCKER=<container> runs everything against a local Keycloak container instead of the cluster
# (how this script is tested; pair it with ISSUER_BASE=http://localhost:<port>).
if [[ -n "${KC_DOCKER:-}" ]]; then
  kexec() { docker exec -i "$KC_DOCKER" "$@"; }
else
  KC_POD="$(kubectl -n "$NS_KC" get pods -l app.kubernetes.io/name=keycloak -o jsonpath='{.items[0].metadata.name}')"
  kexec() { kubectl -n "$NS_KC" exec -i "$KC_POD" -- "$@"; }
fi
# Client attributes are read from the WHOLE object: `--fields attributes` returns an empty map on
# Keycloak 26 (caught by the local test run — it made every pin read as unset).
# </dev/null: `exec -i` would otherwise swallow the stdin of the `while read` loops below, and only
# the first pin of each realm would ever be applied or checked (caught by the local test run).
kc() { kexec /opt/keycloak/bin/kcadm.sh "$@" --config "$CFG" </dev/null; }
# The kcadm config holds an admin token; never leave it behind in the pod.
trap 'kexec rm -f "$CFG" </dev/null >/dev/null 2>&1 || true' EXIT

login() {
  local user="${KC_ADMIN_USER:-}" pw="${KC_ADMIN_PASSWORD:-}"
  [[ -n "$user" ]] || user="$(kubectl -n "$NS_KC" get secret keycloak-bootstrap -o jsonpath='{.data.admin-username}' | base64 -d)"
  [[ -n "$pw" ]] || pw="$(kubectl -n "$NS_KC" get secret keycloak-bootstrap -o jsonpath='{.data.admin-password}' | base64 -d)"
  # The password travels over stdin and is read inside the pod, never as an exec argument.
  printf '%s\n' "$pw" | kexec sh -c \
    'read -r PW; exec /opt/keycloak/bin/kcadm.sh config credentials --config "$2" \
       --server http://localhost:8080 --realm master --user "$1" --password "$PW"' sh "$user" "$CFG" >/dev/null
  unset pw
}

hosted_clients() { kc get clients -r openbank-customers | python3 -c '
import sys,json
for c in json.load(sys.stdin):
    a=c.get("attributes") or {}
    if a.get("openbank.mcp.profile")=="bank-hosted-v2":
        print(c["id"], c["clientId"], a.get("access.token.signed.response.alg",""))'; }

hosted_not_es256() { hosted_clients | awk '$3!="ES256"{print $2}' | paste -sd' ' -; }

# The live ES256 kid of openbank-customers must be in HostedBankCustody's pin set before any hosted
# client moves to ES256; otherwise every hosted token fails verification.
hosted_pin_has_ec_kid() {
  local kids pinned
  kids="$(curl -fsS --max-time 15 "$ISSUER_BASE/realms/openbank-customers/protocol/openid-connect/certs" \
    | python3 -c 'import sys,json;print(" ".join(k["kid"] for k in json.load(sys.stdin)["keys"] if k.get("use")=="sig" and k.get("alg")=="ES256"))')"
  [[ -n "$kids" ]] || { echo "no ES256 key published by openbank-customers" >&2; return 1; }
  if [[ -n "${KC_DOCKER:-}" ]]; then
    pinned="${HOSTED_PINNED_KIDS:-}"
  else
    pinned="$(kubectl -n platform get secret mcp-hosted-oauth-site -o jsonpath='{.data.site\.json}' | base64 -d \
      | python3 -c 'import sys,json;print(" ".join((json.load(sys.stdin).get("bankSigningKeys") or {}).keys()))')"
  fi
  local k
  for k in $kids; do [[ " $pinned " == *" $k "* ]] && return 0; done
  echo "ES256 kid(s) [$kids] not in mcp-hosted-oauth-site bankSigningKeys [$pinned]" >&2
  return 1
}

# Customer clients whose BANK-signed algorithm attribute is set to anything but ES256.
customer_bank_signed_not_es256() { kc get clients -r openbank-customers | CLIENT_SIGNED="$CLIENT_SIGNED_ATTRS" python3 -c '
import os,sys,json
client_signed=set(os.environ["CLIENT_SIGNED"].split())
for c in json.load(sys.stdin):
    for k,v in (c.get("attributes") or {}).items():
        if not k.endswith(".alg") or k in client_signed:
            continue
        if k.endswith(("signed.response.alg","signature.alg","signing.alg")) and v not in ("","ES256"):
            print(c["clientId"]+":"+k+"="+v)' | paste -sd' ' -; }

# HostedBankCustody must not pin an RSA key: retiring the RSA key would break every hosted token.
hosted_pin_has_rsa() {
  local rsa_kids pinned
  rsa_kids="$(curl -fsS --max-time 15 "$ISSUER_BASE/realms/openbank-customers/protocol/openid-connect/certs" \
    | python3 -c 'import sys,json;print(" ".join(k["kid"] for k in json.load(sys.stdin)["keys"] if k.get("kty")=="RSA" and k.get("use")=="sig"))')"
  if [[ -n "${KC_DOCKER:-}" ]]; then
    pinned="${HOSTED_PINNED_KIDS:-}"
  else
    pinned="$(kubectl -n platform get secret mcp-hosted-oauth-site -o jsonpath='{.data.site\.json}' | base64 -d \
      | python3 -c '
import sys,json
keys=(json.load(sys.stdin).get("bankSigningKeys") or {})
# a pinned JWK that is itself RSA is refused even when its kid is no longer published
print(" ".join(k if not (isinstance(v,dict) and v.get("kty")=="RSA") else "RSA:"+k for k,v in keys.items()))')"
  fi
  local k
  for k in $pinned; do
    [[ "$k" == RSA:* ]] && { echo "bankSigningKeys pins an RSA JWK (${k#RSA:})" >&2; return 0; }
    [[ " $rsa_kids " == *" $k "* ]] && { echo "bankSigningKeys pins the RSA kid $k" >&2; return 0; }
  done
  return 1
}

rsa_provider() {
  kc get components -r "$1" -q "name=$RSA_PROVIDER" | python3 -c '
import sys,json
for c in json.load(sys.stdin):
    if c.get("providerType")=="org.keycloak.keys.KeyProvider" and c.get("providerId")=="rsa-generated":
        cfg=c.get("config") or {}
        print(c["id"], (cfg.get("enabled") or ["true"])[0], (cfg.get("active") or ["true"])[0]); break'
}

realm_id() { kc get "realms/$1" --fields id --format csv --noquotes; }

client_id() { kc get clients -r "$1" -q "clientId=$2" --fields id --format csv --noquotes | head -1; }

ec_provider_id() {
  kc get components -r "$1" -q "name=$EC_PROVIDER" --fields id,providerType --format csv --noquotes \
    | awk -F, '$2=="org.keycloak.keys.KeyProvider"{print $1; exit}'
}

jwks_algs() { curl -fsS --max-time 15 "$ISSUER_BASE/realms/$1/protocol/openid-connect/certs" \
  | python3 -c 'import sys,json;print(" ".join(sorted(k.get("alg","?") for k in json.load(sys.stdin)["keys"] if k.get("use")=="sig")))'; }

show() {
  local realm="$1" cid line client attr
  echo "== $realm"
  echo "   defaultSignatureAlgorithm: $(kc get "realms/$realm" --fields defaultSignatureAlgorithm --format csv --noquotes)"
  echo "   EC provider component:     ${2:-$(ec_provider_id "$realm")}"
  echo "   published signing algs:    $(jwks_algs "$realm")"
  while read -r line; do
    client="${line% *}"; attr="${line#* }"
    cid="$(client_id "$realm" "$client")"
    if [[ -z "$cid" ]]; then echo "   pin $client: CLIENT NOT FOUND"; continue; fi
    echo "   pin $client $attr = $(kc get "clients/$cid" -r "$realm" \
      | python3 -c "import sys,json;print(json.load(sys.stdin).get('attributes',{}).get('$attr','<unset>'))")"
  done < <(pins_for "$realm")
}

verify() {
  local realm fail=0 line client attr cid got
  for realm in "${REALMS[@]}"; do
    [[ "$(kc get "realms/$realm" --fields defaultSignatureAlgorithm --format csv --noquotes)" == ES256 ]] \
      || { echo "FAIL $realm: defaultSignatureAlgorithm is not ES256"; fail=1; }
    [[ " $(jwks_algs "$realm") " == *" ES256 "* ]] || { echo "FAIL $realm: no ES256 key in the public JWKS"; fail=1; }
    if rs256_required "$realm"; then
      [[ " $(jwks_algs "$realm") " == *" RS256 "* ]] \
        || { echo "FAIL $realm: RS256 key no longer published — pinned clients and live tokens need it"; fail=1; }
    else
      [[ " $(jwks_algs "$realm") " != *" RS256 "* ]] \
        || { echo "FAIL $realm: still publishes an RS256 signing key (run remove-customer-rsa)"; fail=1; }
    fi
    while read -r line; do
      client="${line% *}"; attr="${line#* }"
      cid="$(client_id "$realm" "$client")"
      if [[ -z "$cid" ]]; then
        absent_ok "$realm" "$client" && continue
        echo "FAIL $realm: pinned client $client not found (renamed? list it in ABSENT_OK only if it truly does not exist)"
        fail=1; continue
      fi
      got="$(kc get "clients/$cid" -r "$realm" \
        | python3 -c "import sys,json;print(json.load(sys.stdin).get('attributes',{}).get('$attr',''))")"
      [[ "$got" == RS256 ]] || { echo "FAIL $realm: $client $attr is '$got', expected RS256"; fail=1; }
    done < <(pins_for "$realm")
  done
  # EVERY bank-hosted client (the generator's own marker, not a hand-kept list) must carry an
  # explicit ES256 access-token pin, matching the EC key HostedBankCustody pins.
  local unpinned
  unpinned="$(hosted_not_es256)"
  if [[ -n "$unpinned" ]]; then
    echo "FAIL openbank-customers: bank-hosted client(s) not pinned to ES256 (run hosted-es256): $unpinned"; fail=1
  fi
  if (( fail )); then echo "verify: FAILED"; return 1; fi
  echo "verify: OK — both realms default to ES256 and publish ES256; openbank also RS256 for its pinned"
  echo "        clients, openbank-customers publishes no RS256; every RS256 pin is set,"
  echo "        and every bank-hosted client is pinned to ES256."
  echo "Now sign in to admin-ui and confirm a fresh access token header says \"alg\":\"ES256\"."
}

login
case "$MODE" in
  plan)
    for realm in "${REALMS[@]}"; do show "$realm"; done ;;
  apply)
    for realm in "${REALMS[@]}"; do
      if [[ -z "$(ec_provider_id "$realm")" ]]; then
        echo "==> $realm: adding $EC_PROVIDER"
        kc create components -r "$realm" -s "name=$EC_PROVIDER" -s providerId=ecdsa-generated \
          -s providerType=org.keycloak.keys.KeyProvider -s "parentId=$(realm_id "$realm")" \
          -s 'config.priority=["200"]' -s 'config.enabled=["true"]' -s 'config.active=["true"]' \
          -s 'config.ecdsaEllipticCurveKey=["P-256"]' -s 'config.ecGenerateCertificate=["true"]'
      else
        echo "==> $realm: $EC_PROVIDER already present"
      fi
      while read -r line; do
        client="${line% *}"; attr="${line#* }"
        cid="$(client_id "$realm" "$client")"
        if [[ -z "$cid" ]]; then echo "==> $realm: $client not present — no pin needed"; continue; fi
        echo "==> $realm: pinning $client $attr=RS256"
        kc update "clients/$cid" -r "$realm" -s "attributes.\"$attr\"=RS256"
      done < <(pins_for "$realm")
      echo "==> $realm: defaultSignatureAlgorithm=ES256"
      kc update "realms/$realm" -s defaultSignatureAlgorithm=ES256
    done
    verify ;;
  verify)
    verify ;;
  hosted-es256)
    hosted_pin_has_ec_kid || { echo "REFUSED: add the ES256 pin to HostedBankCustody first (mcp-service docs, 05-operations)." >&2; exit 1; }
    while read -r cid client alg; do
      [[ -n "$cid" ]] || continue
      if [[ "$alg" == ES256 ]]; then echo "==> $client already ES256"; continue; fi
      echo "==> openbank-customers: $client access.token.signed.response.alg ${alg:-<unset>} -> ES256"
      kc update "clients/$cid" -r openbank-customers -s 'attributes."access.token.signed.response.alg"=ES256'
    done < <(hosted_clients)
    [[ -z "$(hosted_not_es256)" ]] || { echo "hosted-es256: FAILED, still not ES256: $(hosted_not_es256)"; exit 1; }
    echo "hosted-es256: OK" ;;
  remove-customer-rsa)
    realm=openbank-customers; refuse=0
    [[ "$(kc get "realms/$realm" --fields defaultSignatureAlgorithm --format csv --noquotes)" == ES256 ]] \
      || { echo "REFUSED: $realm defaultSignatureAlgorithm is not ES256 (run apply first)" >&2; refuse=1; }
    bad="$(customer_bank_signed_not_es256)"
    [[ -z "$bad" ]] || { echo "REFUSED: customer client(s) still request non-ES256 bank signing: $bad" >&2; refuse=1; }
    if hosted_pin_has_rsa; then
      echo "REFUSED: HostedBankCustody (mcp-hosted-oauth-site bankSigningKeys) still pins an RSA key" >&2; refuse=1
    fi
    (( refuse == 0 )) || exit 1
    read -r comp enabled active < <(rsa_provider "$realm") || true
    if [[ -z "${comp:-}" ]]; then
      echo "==> $realm: no $RSA_PROVIDER provider — nothing to disable"
    elif [[ "$enabled" == false && "$active" == false ]]; then
      echo "==> $realm: $RSA_PROVIDER already disabled (no-op)"
    else
      echo "==> $realm: disabling $RSA_PROVIDER (enabled=false, active=false; re-enable to roll back)"
      kc update "components/$comp" -r "$realm" -s 'config.enabled=["false"]' -s 'config.active=["false"]'
    fi
    [[ " $(jwks_algs "$realm") " != *" RS256 "* ]] \
      || { echo "remove-customer-rsa: FAILED, $realm still publishes RS256: $(jwks_algs "$realm")"; exit 1; }
    echo "remove-customer-rsa: OK — $realm publishes: $(jwks_algs "$realm")" ;;
  rollback)
    # Once resource servers pin ES256 (QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM), switching the realms
    # back to RS256 makes every service reject every new token. Unpin the services FIRST.
    if [[ -z "${KC_DOCKER:-}" && "${FORCE_ROLLBACK:-}" != 1 ]]; then
      pinned="$(kubectl get deploy,rollouts.argoproj.io -A -o json 2>/dev/null | python3 -c '
import sys,json
for i in json.load(sys.stdin)["items"]:
    for c in i["spec"]["template"]["spec"].get("containers",[]):
        for e in c.get("env") or []:
            if e.get("name")=="QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM" and e.get("value"):
                print(i["metadata"]["namespace"]+"/"+i["metadata"]["name"]); break' | sort -u)"
      if [[ -n "$pinned" ]]; then
        echo "REFUSED: $(wc -l <<<"$pinned" | tr -d ' ') workload(s) still pin the token algorithm, e.g.:" >&2
        head -5 <<<"$pinned" >&2
        echo "Revert the verifier pin first (unset QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM), or FORCE_ROLLBACK=1." >&2
        exit 1
      fi
    fi
    for realm in "${REALMS[@]}"; do
      echo "==> $realm: defaultSignatureAlgorithm=RS256 (EC key and client pins left in place, harmless)"
      kc update "realms/$realm" -s defaultSignatureAlgorithm=RS256
    done
    for realm in "${REALMS[@]}"; do show "$realm"; done ;;
  *)
    echo "usage: $0 plan|apply|verify|rollback|hosted-es256|remove-customer-rsa" >&2; exit 2 ;;
esac
