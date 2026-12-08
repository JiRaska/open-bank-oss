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
# HostedBankCustody's pin set (mcp-hosted-oauth-site bankSigningKeys) holds no RSA key. Every one of
# those preconditions is three-state: a value it could not READ refuses, never proceeds.
# `rsa-enc-generated` (an ENCRYPTION key) is out of scope and left alone.
#
# Usage (owner, from a shell with kubectl access to the cluster):
#   openbank-infra/scripts/keycloak-es256-cutover.sh plan       # read-only: current state
#   openbank-infra/scripts/keycloak-es256-cutover.sh apply      # steps 1-3, then verify
#   openbank-infra/scripts/keycloak-es256-cutover.sh verify     # read-only: assert the end state
#   openbank-infra/scripts/keycloak-es256-cutover.sh rollback   # defaultSignatureAlgorithm=RS256
#   openbank-infra/scripts/keycloak-es256-cutover.sh hosted-es256  # bank-hosted clients -> ES256
#   openbank-infra/scripts/keycloak-es256-cutover.sh remove-customer-rsa  # disable customers RSA signing key
#   openbank-infra/scripts/keycloak-es256-cutover.sh remove-customer-rsa --dry-run  # read-only: what it would do
#
# Afterwards, mirror the change into the OpenBao realm-import blobs (runbook 0009) so a
# disaster-recovery cold start keeps it.
set -euo pipefail

MODE="${1:-plan}"
ARG2="${2:-}"
NS_KC="${NS_KC:-iam}"
ISSUER_BASE="${ISSUER_BASE:-https://kc.open-bank.tech}"
CFG=/tmp/kcadm-es256-cutover.config
EC_PROVIDER=ecdsa-p256-token-signing
REALMS=(openbank openbank-customers)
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
  # The password travels over stdin and reaches kcadm as KC_CLI_PASSWORD (Keycloak 26 reads it when
  # --password is absent), so it is never an argv entry visible in the container's process list.
  # Reading it from stdin as a prompt does not work under `exec -i` ("Console is not active").
  printf '%s\n' "$pw" | kexec sh -c \
    'read -r KC_CLI_PASSWORD; export KC_CLI_PASSWORD; exec /opt/keycloak/bin/kcadm.sh config credentials \
       --config "$2" --server http://localhost:8080 --realm master --user "$1"' sh "$user" "$CFG" >/dev/null
  unset pw
}

hosted_clients() { local raw; raw="$(kc get clients -r openbank-customers)" || return 1; printf '%s' "$raw" | python3 -c '
import sys,json
for c in json.load(sys.stdin):
    a=c.get("attributes") or {}
    if a.get("openbank.mcp.profile")=="bank-hosted-v2":
        print(c["id"], c["clientId"], a.get("access.token.signed.response.alg",""))'; }

hosted_not_es256() { local h; h="$(hosted_clients)" || return 1; awk '$3!="ES256"{print $2}' <<<"$h" | paste -sd' ' -; }

# ── Strict readers ────────────────────────────────────────────────────────────────────────────
# Every precondition below is answered by one of THREE states: yes / no / could-not-read. A read
# failure (kubectl, secret, base64, JSON, curl) must never collapse into "no" — that is how a
# refusal turns into a go-ahead. Readers therefore return non-zero on any failure and are always
# called as `if ! var="$(reader)"`, never as an `if` condition whose failure means "false"
# (inside a condition `set -e` is off). pipefail (set above) makes a failed producer fail the
# whole substitution.

# The public JWKS of a realm, raw. Fails on transport error, non-2xx, empty body or no `keys` list.
fetch_jwks() {
  local out
  out="$(curl -fsS --max-time 15 "$ISSUER_BASE/realms/$1/protocol/openid-connect/certs")" || return 1
  printf '%s' "$out" | python3 -c 'import sys,json;k=json.load(sys.stdin)["keys"];assert isinstance(k,list)' \
    >/dev/null 2>&1 || return 1
  printf '%s' "$out"
}

# Sorted signing algorithms a realm publishes, one line. Non-zero when the JWKS could not be read.
jwks_algs() {
  local j
  j="$(fetch_jwks "$1")" || return 1
  printf '%s' "$j" | python3 -c 'import sys,json;print(" ".join(sorted(k.get("alg","?") for k in json.load(sys.stdin)["keys"] if k.get("use")=="sig")))'
}

# Kids of a given key type/alg in a realm's JWKS. $2 = python predicate over k.
jwks_kids() {
  local j
  j="$(fetch_jwks "$1")" || return 1
  printf '%s' "$j" | PRED="$2" python3 -c 'import os,sys,json
pred=eval("lambda k: "+os.environ["PRED"])
print(" ".join(k["kid"] for k in json.load(sys.stdin)["keys"] if pred(k)))'
}

# HostedBankCustody's pin set as "kid kty" lines. Non-zero when it could not be read — including a
# secret without a bankSigningKeys map (an unknown shape is not "nothing pinned").
# Local test path (KC_DOCKER): HOSTED_SITE_JSON_FILE=<site.json> exercises the real parser and its
# failure modes; HOSTED_PINNED_KIDS="kid ..." is the older shortcut (kty unknown).
read_bank_pins() {
  local raw
  if [[ -n "${KC_DOCKER:-}" && -z "${HOSTED_SITE_JSON_FILE:-}" ]]; then
    local k; for k in ${HOSTED_PINNED_KIDS:-}; do printf '%s ?\n' "$k"; done; return 0
  fi
  if [[ -n "${KC_DOCKER:-}" ]]; then
    raw="$(cat "$HOSTED_SITE_JSON_FILE")" || return 1
  else
    raw="$(kubectl -n platform get secret mcp-hosted-oauth-site -o jsonpath='{.data.site\.json}')" || return 1
    [[ -n "$raw" ]] || return 1
    raw="$(printf '%s' "$raw" | base64 -d)" || return 1
  fi
  [[ -n "$raw" ]] || return 1
  printf '%s' "$raw" | python3 -c '
import sys,json
import base64,binascii,re
keys=json.load(sys.stdin)["bankSigningKeys"]
if not isinstance(keys,dict): sys.exit(1)
# Live pins are kid -> base64 DER SubjectPublicKeyInfo. The key TYPE is read from the algorithm OID
# inside the SPKI; a JWK-shaped value is read from its kty. A value that does not decode exits
# non-zero (could-not-read); an unrecognised algorithm prints "?" (unknown, refused by the caller).
OIDS={bytes.fromhex("06092a864886f70d010101"):"RSA",   # rsaEncryption
      bytes.fromhex("06092a864886f70d01010a"):"RSA",   # RSASSA-PSS
      bytes.fromhex("06072a8648ce3d0201"):"EC",        # id-ecPublicKey
      bytes.fromhex("06032b6570"):"OKP"}               # Ed25519
for k,v in keys.items():
    if isinstance(v,dict):
        print(k, v.get("kty") or "?"); continue
    if not isinstance(v,str): sys.exit(1)
    body=re.sub(r"-----[A-Z ]+-----|\s","",v)
    try: der=base64.b64decode(body+"="*(-len(body)%4), validate=True)
    except (binascii.Error,ValueError): sys.exit(1)
    if not der or der[0]!=0x30: sys.exit(1)
    found=[t for oid,t in OIDS.items() if oid in der]
    print(k, found[0] if len(set(found))==1 else "?")'
}

# yes | no | unreadable — is the live ES256 kid of openbank-customers in HostedBankCustody's pin set?
ec_pin_state() {
  local kids pins
  if ! kids="$(jwks_kids openbank-customers 'k.get("use")=="sig" and k.get("alg")=="ES256"')"; then echo unreadable; return; fi
  if ! pins="$(read_bank_pins)"; then echo unreadable; return; fi
  [[ -n "$kids" ]] || { echo no; return; }
  local k
  for k in $kids; do grep -q "^$k " <<<"$pins" && { echo yes; return; }; done
  echo no
}

# yes | no | unreadable | unknown — does HostedBankCustody pin an RSA key (by the key type decoded
# from the pin, or by a currently published RSA kid)? A pin whose key type cannot be determined is
# `unknown`, and the caller refuses on it exactly like on `yes`.
rsa_pin_state() {
  local rsa pins kid kty
  if ! rsa="$(jwks_kids openbank-customers 'k.get("kty")=="RSA" and k.get("use")=="sig"')"; then echo unreadable; return; fi
  if ! pins="$(read_bank_pins)"; then echo unreadable; return; fi
  local unknown=0
  while read -r kid kty; do
    [[ -n "$kid" ]] || continue
    if [[ "$kty" == RSA || " $rsa " == *" $kid "* ]]; then echo yes; return; fi
    [[ "$kty" == "?" ]] && unknown=1
  done <<<"$pins"
  if (( unknown )); then echo unknown; else echo no; fi
}

# Customer clients whose BANK-signed algorithm attribute is set to anything but ES256 (one line).
# Non-zero when the client list could not be read.
customer_bank_signed_not_es256() {
  local raw
  raw="$(kc get clients -r openbank-customers)" || return 1
  printf '%s' "$raw" | CLIENT_SIGNED="$CLIENT_SIGNED_ATTRS" python3 -c '
import os,sys,json
client_signed=set(os.environ["CLIENT_SIGNED"].split())
clients=json.load(sys.stdin)
if not isinstance(clients,list) or not clients: sys.exit(1)
bad=[]
for c in clients:
    for k,v in (c.get("attributes") or {}).items():
        if not k.endswith(".alg") or k in client_signed:
            continue
        if k.endswith(("signed.response.alg","signature.alg","signing.alg")) and v not in ("","ES256"):
            bad.append(c["clientId"]+":"+k+"="+v)
print(" ".join(bad))'
}

# Every RSA SIGNING key provider in a realm as "id name providerId enabled active" lines: the
# generated RSA key (`rsa-generated`), imported RSA keys (`rsa`, `java-keystore` with RS*/PS*) and
# Keycloak's auto-created `fallback-RS*` key. Never `rsa-enc-generated` (an encryption key).
# Non-zero when the component list could not be read; empty output then genuinely means "none".
rsa_signing_providers() {
  local raw
  raw="$(kc get components -r "$1" -q type=org.keycloak.keys.KeyProvider)" || return 1
  printf '%s' "$raw" | python3 -c '
import sys,json
comps=json.load(sys.stdin)
if not isinstance(comps,list): sys.exit(1)
for c in comps:
    if c.get("providerType") not in (None,"org.keycloak.keys.KeyProvider"): continue
    pid=c.get("providerId") or ""
    cfg=c.get("config") or {}
    first=lambda k,d: (cfg.get(k) or [d])[0]
    RSA_SIG={"RS256","RS384","RS512","PS256","PS384","PS512"}
    if pid=="rsa-enc-generated" or first("keyUse","sig").lower()=="enc": continue
    # an RSA provider with no algorithm configured signs with the Keycloak default, RS256
    alg=first("algorithm","RS256" if pid in ("rsa-generated","rsa","java-keystore") else "")
    name=str(c.get("name",""))
    if name.startswith("fallback-") and not alg: alg=name[len("fallback-"):]
    rsa = alg in RSA_SIG and (pid in ("rsa-generated","rsa","java-keystore") or name.startswith("fallback-"))
    if rsa:
        print(c["id"], c.get("name","?"), pid, first("enabled","true"), first("active","true"))'
}

# Names of Keycloak fallback-* key providers (auto-created when something requests an algorithm the
# realm has no active key for). Non-zero when unreadable.
fallback_providers() {
  local raw
  raw="$(kc get components -r "$1" -q type=org.keycloak.keys.KeyProvider)" || return 1
  printf '%s' "$raw" | python3 -c '
import sys,json
out=[]
for c in json.load(sys.stdin):
    n=str(c.get("name",""))
    if n.startswith("fallback-"):
        on=((c.get("config") or {}).get("enabled") or ["true"])[0]!="false"
        out.append(n+("" if on else "(disabled)"))
print(" ".join(out))'
}

realm_id() { kc get "realms/$1" --fields id --format csv --noquotes; }

client_id() { kc get clients -r "$1" -q "clientId=$2" --fields id --format csv --noquotes | head -1; }

ec_provider_id() {
  kc get components -r "$1" -q "name=$EC_PROVIDER" --fields id,providerType --format csv --noquotes \
    | awk -F, '$2=="org.keycloak.keys.KeyProvider"{print $1; exit}'
}

show() {
  local realm="$1" cid line client attr
  echo "== $realm"
  echo "   defaultSignatureAlgorithm: $(kc get "realms/$realm" --fields defaultSignatureAlgorithm --format csv --noquotes)"
  echo "   EC provider component:     ${2:-$(ec_provider_id "$realm")}"
  echo "   published signing algs:    $(jwks_algs "$realm" || echo 'COULD NOT READ JWKS')"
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
    local algs fb
    if ! algs="$(jwks_algs "$realm")"; then
      echo "FAIL $realm: could not read the public JWKS"; fail=1; algs=""
    else
      [[ " $algs " == *" ES256 "* ]] || { echo "FAIL $realm: no ES256 key in the public JWKS"; fail=1; }
      if rs256_required "$realm"; then
        [[ " $algs " == *" RS256 "* ]] \
          || { echo "FAIL $realm: RS256 key no longer published — pinned clients and live tokens need it"; fail=1; }
      else
        [[ " $algs " != *" RS"* && " $algs " != *" PS"* ]] \
          || { echo "FAIL $realm: still publishes an RSA signing key [$algs] (run remove-customer-rsa)"; fail=1; }
      fi
    fi
    # Keycloak auto-creates fallback-<ALG> when something requests an algorithm with no active key.
    if ! fb="$(fallback_providers "$realm")"; then
      echo "FAIL $realm: could not read the key providers"; fail=1
    elif [[ -n "$fb" ]]; then
      # Named either way; an ENABLED one in a realm that must not sign RSA fails verify.
      if ! rs256_required "$realm" && [[ " $fb " =~ \ fallback-[^\ \(]+\  ]]; then
        echo "FAIL $realm: enabled fallback key provider(s) (something requested a missing algorithm): $fb"; fail=1
      else
        echo "NOTE $realm: fallback key provider(s) present: $fb"
      fi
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
  local unpinned hosted
  if ! hosted="$(hosted_clients)"; then
    echo "FAIL openbank-customers: could not read the bank-hosted clients"; fail=1
  elif [[ -z "$hosted" ]]; then
    # zero clients carry the marker: "every hosted client is ES256" would be vacuously true
    echo "FAIL openbank-customers: no client carries openbank.mcp.profile=bank-hosted-v2 — nothing to verify"; fail=1
  elif ! unpinned="$(hosted_not_es256)"; then
    echo "FAIL openbank-customers: could not read the bank-hosted clients"; fail=1
  elif [[ -n "$unpinned" ]]; then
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
    case "$(ec_pin_state)" in
      yes) ;;
      no) echo "REFUSED: add the ES256 pin to HostedBankCustody first (mcp-service docs, 05-operations)." >&2; exit 1 ;;
      *) echo "REFUSED: could not read the JWKS or HostedBankCustody's pin set — not proceeding." >&2; exit 1 ;;
    esac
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
      || { echo "REFUSED: $realm defaultSignatureAlgorithm is not ES256 (or could not be read; run apply first)" >&2; refuse=1; }
    if ! bad="$(customer_bank_signed_not_es256)"; then
      echo "REFUSED: could not read the $realm clients" >&2; refuse=1
    elif [[ -n "$bad" ]]; then
      echo "REFUSED: customer client(s) still request non-ES256 bank signing: $bad" >&2; refuse=1
    fi
    case "$(rsa_pin_state)" in
      no) ;;
      yes) echo "REFUSED: HostedBankCustody (mcp-hosted-oauth-site bankSigningKeys) still pins an RSA key" >&2; refuse=1 ;;
      unknown) echo "REFUSED: a HostedBankCustody pin has an unrecognised key type — cannot prove it is not RSA" >&2; refuse=1 ;;
      *) echo "REFUSED: could not read the JWKS or HostedBankCustody's pin set — cannot prove no RSA key is pinned" >&2; refuse=1 ;;
    esac
    if [[ "$ARG2" == --dry-run ]]; then
      # Read-only: the preconditions above, and exactly which components a real run would disable.
      if ! providers="$(rsa_signing_providers "$realm")"; then
        echo "remove-customer-rsa --dry-run: could not read the $realm key providers" >&2; exit 1
      fi
      echo "== remove-customer-rsa --dry-run ($realm) — nothing is changed"
      [[ -n "$providers" ]] || echo "   no RSA signing key provider"
      while read -r comp name pid enabled active; do
        [[ -n "$comp" ]] || continue
        if [[ "$enabled" == false && "$active" == false ]]; then echo "   already disabled: $comp $name ($pid)"
        else echo "   WOULD DISABLE:    $comp $name ($pid) enabled=$enabled active=$active"; fi
      done <<<"$providers"
      if (( refuse )); then echo "   preconditions: REFUSED (see above)"; exit 1; fi
      echo "   preconditions: OK"; exit 0
    fi
    (( refuse == 0 )) || exit 1
    if ! providers="$(rsa_signing_providers "$realm")"; then
      echo "remove-customer-rsa: FAILED, could not read the $realm key providers" >&2; exit 1
    fi
    if [[ -z "$providers" ]]; then
      echo "==> $realm: no RSA signing key provider — nothing to disable"
    fi
    while read -r comp name pid enabled active; do
      [[ -n "$comp" ]] || continue
      if [[ "$enabled" == false && "$active" == false ]]; then
        echo "==> $realm: $name ($pid) already disabled (no-op)"
      else
        echo "==> $realm: disabling $name ($pid) — enabled=false, active=false; re-enable to roll back"
        kc update "components/$comp" -r "$realm" -s 'config.enabled=["false"]' -s 'config.active=["false"]'
      fi
    done <<<"$providers"
    if ! algs="$(jwks_algs "$realm")"; then
      echo "remove-customer-rsa: FAILED, could not read the $realm JWKS after the change" >&2; exit 1
    fi
    [[ " $algs " == *" ES256 "* ]] \
      || { echo "remove-customer-rsa: FAILED, $realm publishes no ES256 key [$algs]" >&2; exit 1; }
    [[ " $algs " != *" RS"* && " $algs " != *" PS"* ]] \
      || { echo "remove-customer-rsa: FAILED, $realm still publishes an RSA signing key [$algs]" >&2; exit 1; }
    echo "remove-customer-rsa: OK — $realm publishes: $algs" ;;
  rollback)
    # Once resource servers pin ES256 (QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM), switching the realms
    # back to RS256 makes every service reject every new token. Unpin the services FIRST.
    if [[ -z "${KC_DOCKER:-}" && "${FORCE_ROLLBACK:-}" != 1 ]]; then
      if ! pinned="$(kubectl get deploy,rollouts.argoproj.io -A -o json | python3 -c '
import sys,json
for i in json.load(sys.stdin)["items"]:
    for c in i["spec"]["template"]["spec"].get("containers",[]):
        for e in c.get("env") or []:
            if e.get("name")=="QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM" and e.get("value"):
                print(i["metadata"]["namespace"]+"/"+i["metadata"]["name"]); break' | sort -u)"; then
        echo "REFUSED: could not list the workloads to check for verifier pins (FORCE_ROLLBACK=1 to override)." >&2
        exit 1
      fi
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
