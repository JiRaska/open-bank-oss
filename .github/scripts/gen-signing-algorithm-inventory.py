#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Generate openbank-admin-ui/signing-algorithm-inventory.json — WHERE the platform signs or
verifies tokens with which algorithm, DERIVED from the tree (ADR-0391, issue #17863).

Why derived: a hand-kept list of "who still uses RSA" drifts the day a client is added. Every
row here is read from the artefact that actually configures it:

  * Keycloak realm templates (openbank-infra/gitops/**/*realm-template.json):
      - `defaultSignatureAlgorithm` (ABSENT means Keycloak's own default, RS256 — reported as
        such, never as "unknown"),
      - the signing key providers under `components["org.keycloak.keys.KeyProvider"]` (a realm
        that declares NONE gets Keycloak's generated RSA key — reported as an implicit RS256 key),
      - per-client `*.signed.response.alg` (what the BANK signs for that client) and
        `token.endpoint.auth.signing.alg` (what the CLIENT signs its assertion with).
  * gitops (openbank-infra/gitops/**/*.yaml|yml|json) — every OIDC verifier pin in EVERY form the
    scanner knows: container env (any case; dotted/dashed names normalised), `-Dquarkus.oidc...`
    in args/command, ConfigMap/Secret `data` keys (env form, consumed via envFrom) and
    `.properties` values, JSON6902 patch ops, kustomize `literals`. Per-tenant
    (`QUARKUS_OIDC_<T>_...` / `quarkus.oidc.<t>.token.signature-algorithm`) included. A container
    that configures a verifier (`QUARKUS_OIDC_*`, excluding `QUARKUS_OIDC_CLIENT_*`) and pins
    nothing is an `unpinned` row. FAIL CLOSED: every line naming an OIDC signature-algorithm
    setting the scanner could not place, and every unparseable file mentioning `quarkus.oidc`,
    becomes a row that needs a declaration.
  * service config (openbank-*/src/main/resources/application*.yaml|yml|properties) — every NAMED
    OIDC tenant (and any explicit default-tenant pin), its pin resolved through the service's
    gitops workload env (`${VAR:default}`), its exposure from its auth-server-url realm.

OUT OF SCOPE, deliberately: the docker-compose realm (openbank-infra/docker/keycloak/realm/) and
the CI realm (.github/workflows/keycloak/). Neither is deployed; the inventory describes what the
deployed cluster is configured to do.

Everything here is DECLARED state (what the repo says). It is never presented as measured: the
admin UI measures the live JWKS separately and labels the two apart.

Exposure rule (stated in the output, not implied): anything belonging to the customer realm
`openbank-customers` => `external` — realm rows by realm, verifiers by the realm in their tenant's
auth-server-url. A verifier whose URL is set but cannot be resolved is treated as `external`
(conservative); one with no URL in scope uses the service default, the staff realm => `internal`.

IN-CODE SIGNERS (ADR-0403): every src/main Kotlin/Java file that creates or verifies a signature
(`Signature.getInstance`, a JOSE `alg` literal, a JCA `SHAxxxwith...` name, a KMS signing spec, a
jose4j AlgorithmIdentifiers constant) becomes one `code-signer` row, found by scanning the code —
never from a hand list. Comment lines are ignored; openbank-libs-testing is out (test material).

POST-QUANTUM STATUS (ADR-0403 D6/D7): every row carries `pqStatus` = `dual` | `classical-exception`
| `pending-issuer`. Token rows (Keycloak/OIDC: realm, client, verifier pin, idp, webauthn) are
`pending-issuer` by derivation (D7: tokens wait for the issuer). Code-signer rows take their status
from rules.yaml: signing_algorithm_exceptions.code_signers; a `classical-exception` there must name
its counterparty and a review_date, which the gate enforces. A code row with no declaration has
`pqStatus: null` and fails the gate.

Allowed RSA uses are declared in openbank-libs/governance/rules.yaml: signing_algorithm_exceptions
and joined onto the rows here so the UI can show reason + owner; the enforcement lives in
check-signing-algorithm-exceptions.py, which uses derive() below on the live tree.

Regenerate: python3 .github/scripts/gen-signing-algorithm-inventory.py
Verify:     python3 .github/scripts/gen-signing-algorithm-inventory.py --check
Self-test:  python3 .github/scripts/gen-signing-algorithm-inventory.py --self-test
"""
from __future__ import annotations

import json
import pathlib
import re
import sys
import tempfile
from urllib.parse import quote

import yaml

# The merge train runs the generators with PYTHONSAFEPATH=1, so name this directory explicitly.
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from gatelib import loads_all  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT_REL = "openbank-admin-ui/signing-algorithm-inventory.json"
GITOPS_REL = "openbank-infra/gitops"
RULES_REL = "openbank-libs/governance/rules.yaml"
EXTERNAL_REALMS = {"openbank-customers"}
KEYCLOAK_DEFAULT_ALG = "RS256"  # Keycloak's default when a realm declares none

# Env form, applied to a NORMALISED name (upper case, `.`/`-` -> `_`).
ENV_PIN_RE = re.compile(r"^QUARKUS_OIDC_(?:(.+)_)?TOKEN_SIGNATURE_ALGORITHM$")
ENV_URL_RE = re.compile(r"^QUARKUS_OIDC_(?:(.+)_)?AUTH_SERVER_URL$")
# Property form (properties line, YAML data key, or -D system property). Optional profile prefix.
PROP_PIN_RE = re.compile(
    r"(?:^|\s|-D)(?:%[\w,-]+\.)?quarkus\.oidc\.(?:([\w-]+)\.)?token\.signature-algorithm\s*[=:]\s*([^\s]*)",
    re.IGNORECASE)
PROP_URL_RE = re.compile(
    r"(?:^|\s|-D)(?:%[\w,-]+\.)?quarkus\.oidc\.(?:([\w-]+)\.)?auth-server-url\s*[=:]\s*([^\s]*)", re.IGNORECASE)
# Anything that NAMES an OIDC signature-algorithm setting, in any spelling. Used to fail closed.
RAW_PIN_RE = re.compile(r"quarkus[._-]oidc[._-](?:[\w-]+?[._-])?token[._-]signature[._-]algorithm", re.IGNORECASE)
RAW_OIDC_RE = re.compile(r"quarkus[._-]oidc", re.IGNORECASE)


def norm_env(name: str) -> str:
    return re.sub(r"[.\-]", "_", str(name)).upper()


# Attributes where the CLIENT signs with its own key (the bank only verifies). Explicit, closed list:
# every other `*.alg` attribute that names a signature is bank-signed.
CLIENT_SIGNED_ATTRS = {"token.endpoint.auth.signing.alg", "request.object.signature.alg"}
# Encryption algorithm attributes (not signing). They are not signing rows, but an unknown `*.alg`
# that is neither signing nor in this list still fails closed.
ENCRYPTION_ATTR_HINT = ("encrypted.response.alg", "encrypted.response.enc", "encryption.alg", "encryption.enc")


# Identity-provider config keys carrying an algorithm: (kind, who signs).
IDP_ALG_KEYS = {
    "clientAssertionSigningAlg": ("idp-assertion-signing", "bank"),
    "jwtAuthorizationGrantAssertionSignatureAlg": ("idp-assertion-verification", "external"),
}


def classify_client_attr(attr: str) -> tuple[str, str] | None:
    """(kind, signer) for any algorithm-bearing client attribute; None if it carries no algorithm.
    Client-signed only for the explicit CLIENT_SIGNED_ATTRS; any other signature attribute
    (`*signed.response.alg`, `*signature.alg`, `*signing.alg`) is BANK-signed. Anything else ending
    in `.alg` is `client-unknown-alg`, which the gate treats as needing a declaration."""
    if not attr.endswith(".alg"):
        return None
    if attr in CLIENT_SIGNED_ATTRS:
        return ("client-assertion", "client")
    if attr.endswith(("signed.response.alg", "signature.alg", "signing.alg")):
        return ("client-token-signing", "bank")
    return ("client-unknown-alg", "unknown")


# Key providers that SIGN tokens. rsa-enc / aes are encryption keys, not signing ones.
SIGNING_PROVIDERS = {"rsa-generated", "rsa", "java-keystore", "ecdsa-generated", "eddsa-generated",
                     "hmac-generated", "hmac-generated-hs512"}


def rid(*parts: object) -> str:
    """Row id: every component percent-encoded, so ':' inside a client id or path cannot forge a
    collision, and every id carries its SOURCE FILE so two files can never share one exception."""
    return ":".join(quote(str(p), safe="") for p in parts)


# Files that may legitimately fail to parse as YAML (templating). A file that fails to parse AND
# mentions QUARKUS_OIDC_ and is not listed here becomes an `unparseable` row, which fails closed.
UNPARSEABLE_ALLOWLIST: set[str] = set()


def family(alg: str | None) -> str:
    if not alg:
        return "unpinned"
    a = alg.upper()
    if a.startswith(("RS", "PS")):
        return "RSA"
    if a.startswith("ES") or a in {"EDDSA", "ED25519", "ED448"}:
        return "EC"
    if a.startswith("HS"):
        return "HMAC"
    return "other"


def _realm_rows(path: pathlib.Path, rel: str) -> list[dict]:
    doc = json.loads(path.read_text(encoding="utf-8"))
    realm = doc.get("realm") or path.stem
    exposure = "external" if realm in EXTERNAL_REALMS else "internal"
    rows: list[dict] = []
    base = {"realm": realm, "signer": "bank", "exposure": exposure, "file": rel}
    default = doc.get("defaultSignatureAlgorithm")
    rows.append({**base, "id": rid("realm-default", rel, realm), "kind": "realm-default", "subject": realm,
                 "algorithm": default or KEYCLOAK_DEFAULT_ALG, "implicit": default is None})
    providers = (doc.get("components") or {}).get("org.keycloak.keys.KeyProvider")
    if providers is None:
        rows.append({**base, "id": rid("realm-key", rel, realm, "implicit-rsa-generated"),
                     "kind": "realm-signing-key", "subject": "rsa-generated (Keycloak default, undeclared)",
                     "algorithm": KEYCLOAK_DEFAULT_ALG, "implicit": True})
    for p in providers or []:
        pid = p.get("providerId") or ""
        if pid not in SIGNING_PROVIDERS:
            continue
        cfg = p.get("config") or {}
        def first(k: str, cfg: dict = cfg) -> str | None:  # Keycloak config values are lists
            return (cfg.get(k) or [None])[0]
        if first("enabled") == "false":
            continue  # a DISABLED key is not in the JWKS: it neither signs nor verifies
        # A PASSIVE key (active=false) signs nothing but is still published and still VERIFIES
        # tokens — an RSA one keeps RS256 acceptable, so it is a row and needs a declaration too.
        passive = first("active") == "false"
        if pid.startswith("ecdsa"):
            curve = first("ecdsaEllipticCurveKey") or "P-256"
            alg = {"P-256": "ES256", "P-384": "ES384", "P-521": "ES512"}.get(curve, "ES256")
        elif pid.startswith("eddsa"):
            alg = "EdDSA"
        elif pid.startswith("hmac"):
            alg = first("algorithm") or "HS256"
        else:
            alg = first("algorithm") or "RS256"
        rows.append({**base, "id": rid("realm-key", rel, realm, p.get("name") or pid),
                     "kind": "realm-verification-key" if passive else "realm-signing-key",
                     "subject": p.get("name") or pid, "algorithm": alg, "implicit": False})
    for c in doc.get("clients") or []:
        attrs = c.get("attributes") or {}
        for attr in sorted(attrs):
            cls = classify_client_attr(attr)
            if cls is None:
                continue
            kind, signer = cls
            alg = attrs.get(attr)
            if alg is None or (alg == "" and kind != "client-unknown-alg"):
                continue  # no override: the client inherits the realm default row above
            rows.append({**base, "id": rid("client", rel, realm, c.get("clientId"), attr), "kind": kind,
                         "subject": f"{c.get('clientId')} ({attr})", "algorithm": str(alg),
                         "implicit": False, "signer": signer})
    # Identity providers: every `*Alg` config key. Who signs is explicit per key; an unknown key is
    # `idp-unknown-alg` and needs a declaration (fail closed).
    for idp in doc.get("identityProviders") or []:
        for k, v in sorted((idp.get("config") or {}).items()):
            if not re.search(r"alg$", k, re.IGNORECASE) or v in (None, ""):
                continue
            kind, signer = IDP_ALG_KEYS.get(k, ("idp-unknown-alg", "unknown"))
            rows.append({**base, "id": rid("idp", rel, realm, idp.get("alias"), k), "kind": kind,
                         "subject": f"identity provider {idp.get('alias')} ({k})", "algorithm": str(v),
                         "implicit": False, "signer": signer})
    # Realm-level signature algorithm lists (WebAuthn policies): what authenticators may sign with.
    for k in sorted(doc):
        if re.search(r"SignatureAlgorithms$", k):
            vals = doc[k] if isinstance(doc[k], list) else [doc[k]]
            for v in vals:
                rows.append({**base, "id": rid("realm-attr", rel, realm, k, v), "kind": "realm-webauthn",
                             "subject": f"{k}", "algorithm": str(v), "implicit": False, "signer": "client"})
    return rows


def _containers(node):
    """Every container dict under a workload document, whatever the kind nesting."""
    if isinstance(node, dict):
        for k, v in node.items():
            if k in ("containers", "initContainers") and isinstance(v, list):
                for c in v:
                    if isinstance(c, dict):
                        yield c
            else:
                yield from _containers(v)
    elif isinstance(node, list):
        for v in node:
            yield from _containers(v)


def _load_docs(text: str) -> list:
    return loads_all(text, pure_python=True)


def _configmaps(directory: pathlib.Path, cache: dict) -> dict:
    """name -> data for every ConfigMap declared in the same directory (= kustomization)."""
    if directory not in cache:
        found: dict = {}
        for f in sorted(list(directory.glob("*.yaml")) + list(directory.glob("*.yml")) + list(directory.glob("*.json"))):
            try:
                for d in _load_docs(f.read_text(encoding="utf-8")):
                    if isinstance(d, dict) and d.get("kind") == "ConfigMap":
                        found[(d.get("metadata") or {}).get("name")] = d.get("data") or {}
            except yaml.YAMLError:
                continue
        cache[directory] = found
    return cache[directory]


def _resolve_env_value(e: dict, directory: pathlib.Path, cache: dict) -> str | None:
    """The env entry's value, or None when it cannot be resolved (secretKeyRef, fieldRef, or a
    ConfigMap this directory does not declare)."""
    if "valueFrom" not in e or e.get("valueFrom") is None:
        return "" if e.get("value") is None else str(e.get("value"))
    ref = (e.get("valueFrom") or {}).get("configMapKeyRef") or {}
    data = _configmaps(directory, cache).get(ref.get("name"))
    if data is not None and ref.get("key") in data:
        return str(data[ref["key"]])
    return None


def _strip_default(v: str | None) -> str | None:
    """`${VAR:default}` -> default (recursively); a bare `${VAR}` -> None (unresolvable)."""
    if v is None:
        return None
    m = re.fullmatch(r"\$\{[^:}]+(?::(.*))?\}", v.strip())
    if not m:
        return v
    return _strip_default(m.group(1)) if m.group(1) else None


UNRESOLVABLE = object()


def exposure_for(url) -> str:
    if url is None:
        return "internal"  # no URL in scope: the service default, the staff realm
    if url is UNRESOLVABLE:
        return "external"  # set, but we cannot tell which realm: conservative
    m = re.search(r"/realms/([\w-]+)", _strip_default(url) or "")
    if not m:
        return "external"
    return "external" if m.group(1) in EXTERNAL_REALMS else "internal"


def _tenant(t: str | None) -> str:
    return (t or "default").lower().replace("_", "-")


def _pin_row(rel: str, scope: str, tenant: str, alg: str | None, url, how: str) -> dict:
    return {"id": rid("verifier", rel, scope, tenant), "kind": "verifier-pin", "realm": None, "signer": "bank",
            "exposure": exposure_for(url), "file": rel,
            "subject": f"{scope}" + ("" if tenant == "default" else f" [tenant {tenant}]") + f" ({how})",
            "algorithm": "unresolved" if alg is None else (alg or None), "implicit": False}


def _props_pins(text: str) -> tuple[list[tuple[str, str]], dict]:
    """(tenant, value) for every property-form pin in a text blob, and tenant -> auth-server-url."""
    pins, urls = [], {}
    for line in str(text).splitlines():
        if line.lstrip().startswith(("#", "!")):
            continue
        for m in PROP_PIN_RE.finditer(line):
            pins.append((_tenant(m.group(1)), m.group(2)))
        for m in PROP_URL_RE.finditer(line):
            urls[_tenant(m.group(1))] = m.group(2)
    return pins, urls


def _map_pins(data: dict) -> tuple[list[tuple[str, str, str]], dict]:
    """Pins in a ConfigMap-like map: keys in env or property form, values that are properties blocks.
    Returns (tenant, value, how) and tenant -> url."""
    pins, urls = [], {}
    for k, v in (data or {}).items():
        if not isinstance(k, str):
            continue
        n = norm_env(k)
        if m := ENV_PIN_RE.match(n):
            pins.append((_tenant(m.group(1)), "" if v is None else str(v), "data key"))
            continue
        if m := ENV_URL_RE.match(n):
            urls[_tenant(m.group(1))] = str(v)
            continue
        if isinstance(v, str):
            p, u = _props_pins(v)
            pins += [(t, val, f"properties {k}") for t, val in p]
            urls.update(u)
    return pins, urls


def _scan_value(value, rel: str, scope: str, rows: list, ctx: dict) -> int:
    """Scan an arbitrary patch value (JSON6902 `value`, kustomize literals). Returns pins placed."""
    placed = 0
    if isinstance(value, str):
        p, u = _props_pins(value)
        for t, val in p:
            rows.append(_pin_row(rel, scope, t, val, u.get(t, ctx.get(t)), "properties"))
            placed += 1
    elif isinstance(value, dict):
        if "name" in value and ("value" in value or "valueFrom" in value):
            n = norm_env(value["name"])
            if m := ENV_PIN_RE.match(n):
                v = None if "valueFrom" in value and value.get("valueFrom") else str(value.get("value") or "")
                rows.append(_pin_row(rel, scope, _tenant(m.group(1)), v, None, "env"))
                return 1
        p, u = _map_pins(value)
        for t, val, how in p:
            rows.append(_pin_row(rel, scope, t, val, u.get(t), how))
            placed += 1
        for k, v in value.items():
            if isinstance(v, (dict, list)):
                placed += _scan_value(v, rel, f"{scope}/{k}", rows, ctx)
            elif isinstance(v, str) and not (isinstance(k, str) and (ENV_PIN_RE.match(norm_env(k)) or ENV_URL_RE.match(norm_env(k)))):
                pass  # string values of plain keys were already scanned as properties by _map_pins
    elif isinstance(value, list):
        for i, v in enumerate(value):
            placed += _scan_value(v, rel, f"{scope}[{i}]", rows, ctx)
    return placed


# JSON6902 targets whose effect on a pin is only knowable from the base (positional, wholesale).
POSITIONAL_TARGET_RE = re.compile(r"/(env|envFrom|args|command)(/|$)|(^|/)data(/|$)")
POSITIONAL_SCALAR_RE = re.compile(r"/(env/\d+(/value)?|envFrom(/\d+|/-)?|args(/\d+|/-)?|command(/\d+|/-)?)$")


def _has_yaml_alias(text: str) -> bool:
    """Anchors/aliases/merge keys let one written value stand for several placements (or hide one
    behind another), which defeats the raw-mention-vs-placed count. Files mentioning quarkus.oidc that
    use them are refused (fail closed) instead of being counted."""
    try:
        for tok in yaml.scan(text):
            if isinstance(tok, (yaml.AliasToken, yaml.AnchorToken)):
                return True
            if isinstance(tok, yaml.ScalarToken) and tok.plain and tok.value == "<<":
                return True
    except yaml.YAMLError:
        return False
    return False


def _refused(kind: str, rel: str, why: str) -> dict:
    return {"id": rid(kind, rel), "kind": "unparseable", "realm": None, "signer": "bank", "exposure": "internal",
            "file": rel, "subject": why, "algorithm": None, "implicit": False}


def _raw_pin_count(text: str) -> int:
    return sum(len(RAW_PIN_RE.findall(line)) for line in text.splitlines()
               if not line.lstrip().startswith(("#", "//", "!")))


ENV_TOUCH_RE = re.compile(r"/(env|envFrom|args|command)(/|$)|/containers(/\d+|/-)?$|/spec(/template(/spec)?)?$")


def _patch_can_change_env(pt: dict, directory: pathlib.Path) -> bool:
    """Whether a kustomize `patches:` entry could change a container's env/envFrom/args/command."""
    text = pt.get("patch")
    if text is None:
        f = directory / str(pt.get("path") or "")
        if not pt.get("path") or not f.is_file():
            return True  # cannot read it: assume the worst
        text = f.read_text(encoding="utf-8", errors="replace")
    try:
        docs = _load_docs(str(text))
    except yaml.YAMLError:
        return True
    for d in docs:
        if isinstance(d, list):  # JSON6902
            for op in d:
                if not isinstance(op, dict):
                    return True
                if op.get("op") == "test":
                    continue
                if any(ENV_TOUCH_RE.search(str(t)) for t in (op.get("path", ""), op.get("from", "")) if t):
                    return True
        elif isinstance(d, dict):
            # strategic merge WITHOUT metadata.name (named by target) — its env is not collected by name
            if any(c.get("env") or c.get("envFrom") or c.get("args") or c.get("command")
                   for c in _containers(d.get("spec") or {})):
                return True
    return False


def _patch_is_self_named(pt: dict, directory: pathlib.Path) -> bool:
    """A target-less strategic-merge patch whose every document names its workload."""
    f = directory / str(pt.get("path") or "")
    if pt.get("patch") is not None or not pt.get("path") or not f.is_file():
        return False
    try:
        docs = [d for d in _load_docs(f.read_text(encoding="utf-8")) if d is not None]
    except yaml.YAMLError:
        return False
    return bool(docs) and all(isinstance(d, dict) and (d.get("metadata") or {}).get("name") for d in docs)


def _gitops_rows(path: pathlib.Path, rel: str, cache: dict, wl_env: dict) -> list[dict]:
    text = path.read_text(encoding="utf-8", errors="replace")
    if RAW_OIDC_RE.search(text) and _has_yaml_alias(text):
        return [_refused("yaml-alias", rel, "YAML anchor/alias/merge key in a file naming quarkus.oidc — refused")]
    try:
        docs = _load_docs(text)
    except yaml.YAMLError:
        if RAW_OIDC_RE.search(text) and rel not in UNPARSEABLE_ALLOWLIST:
            return [{"id": rid("unparseable", rel), "kind": "unparseable", "realm": None, "signer": "bank",
                     "exposure": "internal", "file": rel, "subject": rel, "algorithm": None, "implicit": False}]
        return []
    rows: list[dict] = []
    placed = 0
    is_patch = "patch" in path.name
    for doc in docs:
        if isinstance(doc, list):  # JSON6902 patch
            for i, op in enumerate(doc):
                if not isinstance(op, dict):
                    continue
                opath = str(op.get("path", ""))
                scope = f"json6902[{i}] {opath}"
                if "value" not in op:
                    # remove / move / copy: no value to read, so WHAT it does to a pin is only knowable
                    # from the base. Any such op on env, envFrom, args, command or data fails closed.
                    if any(POSITIONAL_TARGET_RE.search(t) for t in (opath, str(op.get("from") or "")) if t):
                        rows.append(_pin_row(rel, f"{scope} ({op.get('op')})", "positional", None, UNRESOLVABLE,
                                             "json6902 positional"))
                    continue
                last = opath.rsplit("/", 1)[-1].replace("~1", "/").replace("~0", "~")
                val = op["value"]
                if isinstance(val, (str, int, float)) or val is None:
                    n = norm_env(last)
                    if m := (ENV_PIN_RE.match(n) or PROP_PIN_RE.match(f"{last}=")):
                        rows.append(_pin_row(rel, scope, _tenant(m.group(1)), "" if val is None else str(val), None, "json6902"))
                        placed += 1
                        continue
                    if POSITIONAL_SCALAR_RE.search(opath) and not _props_pins(str(val))[0]:
                        # A positional env/args edit: WHICH variable it changes is only knowable from the
                        # base, so it cannot be placed. Fail closed: a row that needs a declaration.
                        rows.append(_pin_row(rel, scope, "positional", None, UNRESOLVABLE, "json6902 positional"))
                        continue
                placed += _scan_value(val, rel, scope, rows, {})
            continue
        if not isinstance(doc, dict) or not doc.get("kind"):
            continue
        meta = doc.get("metadata") or {}
        workload = f"{doc['kind']}/{meta.get('name', '?')}"
        for key in ("data", "stringData"):
            if isinstance(doc.get(key), dict):
                p, u = _map_pins(doc[key])
                for t, val, how in p:
                    rows.append(_pin_row(rel, workload, t, val, u.get(t), how))
                    placed += 1
        for gen in (doc.get("configMapGenerator") or []) + (doc.get("secretGenerator") or []):
            for lit in (gen or {}).get("literals") or []:
                k, _, v = str(lit).partition("=")
                p, u = _map_pins({k: v})
                for t, val, _how in p:
                    rows.append(_pin_row(rel, f"{workload}/{gen.get('name')}", t, val, u.get(t), "literal"))
                    placed += 1
        for c in _containers(doc.get("spec") or {}):
            cname = c.get("name")
            scope = f"{workload} / {cname}"
            env = [e for e in (c.get("env") or []) if isinstance(e, dict) and e.get("name")]
            urls: dict = {}
            pins: list[tuple[str, str | None, str]] = []
            configures = False
            for e in env:
                n = norm_env(e["name"])
                if n.startswith("QUARKUS_OIDC_") and not n.startswith("QUARKUS_OIDC_CLIENT_"):
                    configures = True
                if m := ENV_URL_RE.match(n):
                    v = _resolve_env_value(e, path.parent, cache)
                    urls[_tenant(m.group(1))] = UNRESOLVABLE if v is None else v
                if m := ENV_PIN_RE.match(n):
                    pins.append((_tenant(m.group(1)), _resolve_env_value(e, path.parent, cache), "env"))
            for s_ in [str(x) for x in (c.get("args") or []) + (c.get("command") or [])]:
                p, u = _props_pins(s_)
                pins += [(t, v, "-D arg") for t, v in p]
                urls.update(u)
                if RAW_OIDC_RE.search(s_):
                    configures = True
            # envFrom: a ConfigMap in this directory that carries a pin pins this container too.
            for ef in c.get("envFrom") or []:
                ref = (ef or {}).get("configMapRef") or {}
                data = _configmaps(path.parent, cache).get(ref.get("name")) or {}
                p, u = _map_pins(data)
                if p or u or any(norm_env(k).startswith("QUARKUS_OIDC_") for k in data):
                    configures = True
                for t, v, _how in p:
                    pins.append((t, v, f"envFrom {ref.get('name')}"))
                urls.update(u)
            for t, v, how in pins:
                row = _pin_row(rel, scope, t, v, urls.get(t), how)
                if how.startswith("envFrom"):
                    row["id"] = rid("verifier", rel, scope, t, "envFrom")  # the ConfigMap row is separate
                else:
                    placed += 1
                rows.append(row)
            if configures and not any(t == "default" for t, _v, _h in pins) and not is_patch:
                rows.append({**_pin_row(rel, scope, "default", "", urls.get("default"), "no pin"), "implicit": True})
            if meta.get("name"):
                if is_patch:
                    # A strategic-merge patch: remember what it sets, so a ${VAR} can be resolved
                    # THROUGH it (or found ambiguous), never past it.
                    pe = wl_env.setdefault(("patch", meta["name"]), {})
                    for e in env:
                        pe.setdefault(e["name"], set()).add(_resolve_env_value(e, path.parent, cache))
                    if c.get("envFrom"):
                        wl_env.setdefault(("opaque", meta["name"]), True)
                else:
                    entry = wl_env.setdefault(("base", rel, meta["name"]), {"env": {}, "envFrom": False, "kind": doc["kind"]})
                    for e in env:
                        # a SET: the same variable assigned twice (two containers, or a repeated entry)
                        # with different values is ambiguous, never "the last one wins"
                        entry["env"].setdefault(e["name"], set()).add(_resolve_env_value(e, path.parent, cache))
                    entry["envFrom"] = entry["envFrom"] or bool(c.get("envFrom"))
        # kustomize patch targets: resolve THROUGH them. A target patch that can change env, envFrom,
        # args or command (or that cannot be read) makes the target workload OPAQUE to resolution.
        for key in ("patches", "patchesJson6902"):
            for pt in doc.get(key) or []:
                target = (pt or {}).get("target") or {}
                tname = target.get("name")
                if not _patch_can_change_env(pt, path.parent):
                    continue
                if not target and _patch_is_self_named(pt, path.parent):
                    continue  # a strategic patch naming its own workload: its env is collected by name
                broad = (not tname or target.get("labelSelector") or target.get("annotationSelector")
                         or re.search(r"[\^$*+?()\[\]{}|\\]", str(tname)))
                if broad:
                    # selector / regex / unnamed target: every workload of that kind (or all) is opaque
                    wl_env.setdefault(("opaque-kind", target.get("kind") or "*"), True)
                else:
                    wl_env.setdefault(("opaque", tname), True)
    unplaced = _raw_pin_count(text) - placed
    if unplaced > 0:
        rows.append({"id": rid("unplaced", rel), "kind": "unparseable", "realm": None, "signer": "bank",
                     "exposure": "internal", "file": rel, "algorithm": None, "implicit": False,
                     "subject": f"{unplaced} OIDC signature-algorithm mention(s) the scanner could not place"})
    return rows


# First segments under quarkus.oidc.* that configure the DEFAULT tenant. Anything else is a tenant
# name. An unknown default-tenant key therefore shows up as an unpinned "tenant" (fail closed).
DEFAULT_TENANT_KEYS = frozenset("""
auth-server-url client-id client-name credentials token tls enabled tenant-enabled tenant-id
application-type authentication roles logout backchannel-logout frontchannel-logout
introspection-credentials discovery-enabled jwks-path jwks introspection-path public-key
connection-delay connection-retry-count connection-timeout use-blocking-dns-lookup proxy devui
default-token-cache token-cache resolve-tenants-with-issuer tenant-paths provider
cache-user-info-in-idtoken allow-token-introspection-cache allow-user-info-cache user-info-path
authorization-path token-path end-session-path revoke-path registration-path health
certificate-chain code-grant max-pool-size follow-redirects token-state-manager
token-introspection-cache user-info-cache-enabled cache-user-info verify-access-token-with-user-info
""".split())


def _flatten(d, prefix=""):
    if isinstance(d, dict):
        for k, v in d.items():
            yield from _flatten(v, f"{prefix}.{k}" if prefix else str(k))
    else:
        yield prefix, d


def _service_config_rows(path: pathlib.Path, rel: str, wl_env: dict) -> list[dict]:
    text = path.read_text(encoding="utf-8", errors="replace")
    flat: dict[str, str] = {}
    if path.suffix == ".properties":
        for line in text.splitlines():
            if line.lstrip().startswith(("#", "!")) or "=" not in line:
                continue
            k, _, v = line.partition("=")
            flat[k.strip()] = v.strip()
    else:
        if RAW_OIDC_RE.search(text) and _has_yaml_alias(text):
            return [_refused("yaml-alias", rel, "YAML anchor/alias/merge key in a file naming quarkus.oidc — refused")]
        try:
            for d in _load_docs(text):
                for k, v in _flatten(d or {}):
                    flat[k] = "" if v is None else str(v)
        except yaml.YAMLError:
            return [{"id": rid("unparseable", rel), "kind": "unparseable", "realm": None, "signer": "bank",
                     "exposure": "internal", "file": rel, "subject": rel, "algorithm": None, "implicit": False}]
    props: dict[tuple[str, str], str] = {}
    for k, v in flat.items():
        prof = ""
        if k.startswith("%"):
            prof, _, k = k.partition(".")
        if k.lower().startswith("quarkus.oidc.") and not k.lower().startswith("quarkus.oidc-client"):
            props[(prof, k[len("quarkus.oidc."):])] = v
    # ANY quarkus.oidc.<seg>.* key whose first segment is not a default-tenant config key defines
    # tenant <seg> (not just auth-server-url / tenant-enabled).
    tenants = {(prof, key.split(".")[0]) for (prof, key) in props
               if key.count(".") >= 1 and (key.split(".")[0].lower() not in DEFAULT_TENANT_KEYS
                                           or key.split(".", 1)[1] in ("auth-server-url", "tenant-enabled", "tenant-id"))}
    module = path.parts[len(path.parts) - 5] if len(path.parts) >= 5 else ""
    short = module.removeprefix("openbank-")
    bases = [v for k, v in wl_env.items() if k[0] == "base" and k[2] == short]
    ambiguous = len({k[1] for k in wl_env if k[0] == "base" and k[2] == short}) > 1
    base = bases[0] if len(bases) == 1 and not ambiguous else None
    opaque = bool(wl_env.get(("opaque", short)) or wl_env.get(("opaque-kind", "*"))
                  or (base is not None and wl_env.get(("opaque-kind", base.get("kind")))))
    patched = wl_env.get(("patch", short)) or {}
    rows = []

    def resolve(v: str | None):
        if v is None:
            return None, "unset"
        m = re.fullmatch(r"\$\{([^:}]+)(?::(.*))?\}", v.strip())
        if not m:
            return v, "literal"
        var, default = m.group(1), m.group(2) or ""
        if ambiguous:
            return UNRESOLVABLE, f"{var}: several gitops workloads named {short}"
        if base is None:
            return (UNRESOLVABLE, f"{var}: no gitops workload found for this service") if not default \
                else (default, f"default of ${{{var}}} (no gitops workload)")
        if opaque:
            return UNRESOLVABLE, f"{var}: a JSON6902/envFrom patch targets {short}"
        values = set()
        if var in base["env"]:
            values |= base["env"][var]
        elif base["envFrom"]:
            return UNRESOLVABLE, f"{var}: not set literally and {short} has envFrom"
        values |= patched.get(var, set())
        if not values:
            return default, f"default of ${{{var}}}"
        if len(values) != 1 or None in values:
            # Secret/fieldRef (None) or base and overlay disagree: cannot say which one runs.
            return UNRESOLVABLE, f"env {var}: {'unreadable' if None in values else 'base and overlay differ'}"
        return next(iter(values)), f"env {var} from gitops workload"

    pinned_default = {(prof, "default") for (prof, key) in props if key == "token.signature-algorithm"}
    placed_keys = {(prof, ("" if t == "default" else f"{t}.") + "token.signature-algorithm")
                   for prof, t in tenants | pinned_default}
    # Fail closed: every flattened key that NAMES a signature-algorithm setting must be one we placed.
    for k in flat:
        kk = k.partition(".")[2] if k.startswith("%") else k
        prof = k.partition(".")[0][1:] if k.startswith("%") else ""
        if RAW_PIN_RE.search(kk) and (prof, kk[len("quarkus.oidc."):]) not in placed_keys:
            rows.append(_refused("unplaced", f"{rel}#{k}", f"{k}: a signature-algorithm key the scanner could not place"))
    for prof, t in sorted(tenants | pinned_default):
        pre = "" if t == "default" else f"{t}."
        alg, how = resolve(props.get((prof, f"{pre}token.signature-algorithm")))
        url, _ = resolve(props.get((prof, f"{pre}auth-server-url")))
        scope = f"{'%' + prof + ' ' if prof else ''}quarkus.oidc"
        rows.append({**_pin_row(rel, scope, _tenant(t), None if alg is UNRESOLVABLE else (alg or ""), url, how),
                     "implicit": how != "literal"})
    return rows


def load_exceptions(root: pathlib.Path) -> list[dict]:
    rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    block = rules.get("signing_algorithm_exceptions") or {}
    return list(block.get("allowed") or [])


PQ_STATUSES = ("dual", "pending-dual", "classical-exception", "pending-issuer", "symmetric")
CODE_KIND = "code-signer"
CODE_EXCLUDED_MODULES = {"openbank-libs-testing"}  # test material (throwaway listener certs), not a signer
# Source roots scanned for in-code signers. The Keycloak extension is not an `openbank-*/src/main`
# module, so it is listed by hand: a SignatureAlgorithm literal in it would otherwise never be seen.
CODE_EXTRA_ROOTS = ("openbank-infra/docker/keycloak/extension/src/main",)
CODE_FAMILIES = ("EC", "RSA", "EdDSA", "ML-DSA", "HMAC", "other")  # closed: anything unknown is `other`

# ── comment stripping: a real scanner, not a per-line prefix test ───────────────────────────────
def strip_comments(src: str) -> str:
    """Blank out // and (nested) /* */ comments, keep strings and every newline, so offsets and
    line structure survive. Code after a closing `*/` on the same line is kept."""
    out: list[str] = []
    i, n, depth = 0, len(src), 0
    while i < n:
        c = src[i]
        two = src[i:i + 2]
        if depth:
            if two == "/*":
                depth += 1
                i += 2
            elif two == "*/":
                depth -= 1
                i += 2
            else:
                out.append("\n" if c == "\n" else " ")
                i += 1
            continue
        if two == "/*":
            depth = 1
            i += 2
            out.append("  ")
        elif two == "//":
            while i < n and src[i] != "\n":
                i += 1
        elif src.startswith('"""', i):
            end = src.find('"""', i + 3)
            end = n if end < 0 else end + 3
            out.append(src[i:end])
            i = end
        elif c == '"':
            j = i + 1
            while j < n and src[j] != '"' and src[j] != "\n":
                j += 2 if src[j] == "\\" else 1
            out.append(src[i:j + 1])
            i = j + 1
        elif c == "'" and i + 2 < n and (src[i + 2] == "'" or (src[i + 1] == "\\" and "'" in src[i + 2:i + 5])):
            j = src.find("'", i + 2 if src[i + 1] != "\\" else i + 3)
            j = i + 2 if j < 0 else j
            out.append(src[i:j + 1])
            i = j + 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


# Anything that CREATES or VERIFIES a signature, in any spelling the tree uses. A hit with no
# resolvable algorithm becomes an `unresolved` row (still needs a classification): fail closed.
_SIGNING_MARKERS = [
    re.compile(r"\.\s*init(?:Sign|Verify)\s*\("),                                   # JCA, any alias
    re.compile(r"\bimport\s+java\.security\.Signature\b"),
    re.compile(r"\bSigningAlgorithmSpec\b"),                                           # AWS KMS
    re.compile(r"\bJca(?:Content|SimpleSignerInfoVerifier)\w*Builder\b|\bSignerInformation\b|\bCMSSignedData\b"),  # BC CMS
    re.compile(r"transit\s*/\s*(?:sign|verify)\b|\bexchange\s*\(\s*\"(?:sign|verify)\""),  # OpenBao Transit
    re.compile(r"\bio\.smallrye\.jwt\b|\bJwt\s*\.\s*(?:claims|issuer|subject)\b|\.\s*jws\s*\(\s*\)"),  # SmallRye JWT
    re.compile(r"\borg\.jose4j\.(?:jws|jwt)\b|\bJsonWebSignature\b|\bAlgorithmIdentifiers\b"),
    re.compile(r"\bio\.jsonwebtoken\b|\bSignatureAlgorithm\s*\."),                  # jjwt
    re.compile(r"\bcom\.auth0\.jwt\b|\bAlgorithm\s*\.\s*(?:RSA|ECDSA|HMAC)\d+\s*\("),  # auth0
    re.compile(r"\bcom\.nimbusds\.jose\b|\bJWSAlgorithm\b"),
    # BouncyCastle lightweight API: signers live in crypto.signers and are named <Alg>Signer
    re.compile(r"\borg\.bouncycastle\.crypto\.signers\b|\b(?:Ed25519|Ed448|ECDSA|DSA|RSADigest|PSS|ECNR|ISO9796d2|SM2|GOST3410)\w*Signer\b"),
    re.compile(r"\bcom\.google\.crypto\.tink\b|\bPublicKey(?:Sign|Verify)\b"),   # Tink
    re.compile(r"\bkms\s*\.\s*(?:sign|verify)\s*\("),                              # AWS KMS without a spec
    re.compile(r"\basymmetricSign\b|\bAsymmetricSign\w*|\bcom\.google\.cloud\.kms\b"),  # GCP Cloud KMS
]
# KMS request types are only a signer when the KMS SDK is imported (a domain `SignRequest` DTO is not).
_KMS_IMPORT = re.compile(r"\bimport\s+software\.amazon\.awssdk\.services\.kms\b")
_KMS_REQUEST = re.compile(r"\b(?:Sign|Verify)Request\b")
# Catch-all, only where a crypto library is imported (so a domain `ApprovalSigner(` is not a hit).
_CRYPTO_IMPORT = re.compile(
    r"\bimport\s+(?:java\.security|javax\.crypto|org\.bouncycastle|com\.google\.crypto|software\.amazon\.awssdk\.services\.kms"
    r"|org\.jose4j|com\.nimbusds|io\.jsonwebtoken|com\.auth0\.jwt|io\.smallrye\.jwt)\b")
_SIGNER_CTOR = re.compile(r"\b\w*(?:Signer|Verifier)\s*\(")
_SIG_IMPORT_ALIAS = re.compile(r"\bimport\s+java\.security\.Signature\s+as\s+(\w+)")
# Algorithm TOKENS (these name the algorithm; the markers above only say a signature exists).
_ALG_TOKENS = [
    re.compile(r'"(ES(?:256K|256|384|512)|RS(?:256|384|512)|PS(?:256|384|512)|HS(?:256|384|512)|EdDSA|Ed25519|Ed448)"'),
    re.compile(r'"(SHA\d+with(?:ECDSA|RSA|DSA)\w*|ML[-_]DSA[-_\w]*|Ed25519|Ed448)"', re.IGNORECASE),
    re.compile(r"\b(ECDSA_SHA_\d+|RSASSA_\w+|ML_DSA\w*)\b"),
    re.compile(r"AlgorithmIdentifiers\s*\.\s*(ECDSA_USING\w+|EDDSA|RSA_\w+|HMAC_\w+)"),
    re.compile(r"\b(?:JWSAlgorithm|SignatureAlgorithm)\s*\.\s*(\w+)"),
    re.compile(r"\bAlgorithm\s*\.\s*((?:RSA|ECDSA|HMAC)\d+)\s*\("),
    re.compile(r"\b(ECDSA_USING\w+)\b"),
    re.compile(r"\b(Hmac(?:SHA\d+|MD5))\b|\b(Hmac\w*(?:Signer|Verifier))\b", re.IGNORECASE),  # symmetric: MAC, not a signature scheme
]


def _code_label(tok: str) -> str:
    t = tok.upper().replace("-", "_")
    if t.startswith("ML_DSA"):
        return "ML-DSA"
    if "ECDSA" in t or re.fullmatch(r"ES\d+K?", t):
        return "ECDSA"
    if "RSA" in t or re.fullmatch(r"[RP]S\d+", t):
        return "RSA"
    if t in {"EDDSA", "ED25519", "ED448"}:
        return "EdDSA"
    if "HMAC" in t or re.fullmatch(r"HS\d+", t):
        return "HMAC"
    return "other"  # a name the scanner cannot place is never silently green


def code_family(alg: str) -> str:
    """Closed set. The worst classical family present wins; unresolved or unknown is `other`."""
    labels = set(alg.split("+"))
    if "RSA" in labels:
        return "RSA"
    if "ECDSA" in labels:
        return "EC"
    if "EdDSA" in labels:
        return "EdDSA"
    if "HMAC" in labels:
        return "HMAC"
    if labels == {"ML-DSA"}:
        return "ML-DSA"
    return "other"


def code_signal(text: str) -> tuple[set[str], bool]:
    """(algorithm labels, any signing marker) for COMMENT-STRIPPED source."""
    labels: set[str] = set()
    marked = any(rx.search(text) for rx in _SIGNING_MARKERS)
    if not marked and _KMS_IMPORT.search(text) and _KMS_REQUEST.search(text):
        marked = True
    if not marked and _CRYPTO_IMPORT.search(text) and _SIGNER_CTOR.search(text):
        marked = True
    names = ["Signature"] + _SIG_IMPORT_ALIAS.findall(text)
    alias = "|".join(map(re.escape, names))
    # `Signature\n.getInstance(`, `Sig.getInstance(` (import alias) and `Signature::getInstance`.
    if re.search(r"\b(?:%s)\s*(?:\.\s*getInstance\s*\(|::\s*getInstance\b)" % alias, text):
        marked = True
    for rx in _ALG_TOKENS:
        for m in rx.finditer(text):
            label = _code_label(next(g for g in m.groups() if g))
            labels.add(label)
            # An HMAC mention only LABELS a file some other marker already caught: a MAC is not a
            # signature scheme, and marking every keyed hash would drown the inventory in non-signers.
            marked = marked or label != "HMAC"
    return labels, marked


_CHEAP_ANY = (
    "initSign", "initVerify", "java.security.Signature", "SigningAlgorithmSpec", "JcaContent", "JcaSimple",
    "SignerInformation", "CMSSignedData", "smallrye.jwt", "jws", "jose4j", "JsonWebSignature",
    "AlgorithmIdentifiers", "jsonwebtoken", "SignatureAlgorithm", "auth0", "nimbusds", "JWSAlgorithm",
    "ES256", "ES384", "ES512", "RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "HS256", "HS384", "HS512",
    "EdDSA", "Ed25519", "Ed448", "ECDSA", "RSASSA", "ML-DSA", "ML_DSA", "ml-dsa", "ml_dsa", "SHA1with", "SHA256with",
    "SHA384with", "SHA512with", "sha1with", "sha256with", "sha384with", "sha512with",
    "bouncycastle", "tink", "PublicKeySign", "PublicKeyVerify", "SignRequest", "VerifyRequest", "Signer", "Verifier",
)


def _cheap_hit(raw: str) -> bool:
    """A SUPERSET test (plain substring, C speed): False means code_signal() cannot hit either, so
    the 20-regex pass is skipped for the ~99 % of files that have nothing to do with signing."""
    if any(k in raw for k in _CHEAP_ANY):
        return True
    low = raw.lower()
    return ("asymmetricsign" in low or "hmac" in low or ("signature" in low and "getinstance" in low) or ("algorithm" in low and ("rsa" in low or "hmac" in low))
            or ("kms" in low and ("sign" in low or "verify" in low))
            or ("transit" in low and ("sign" in low or "verify" in low)) or ("exchange" in low and "sign" in low)
            or ("jwt" in low and ("claims" in low or "issuer" in low or "subject" in low)))


def _code_signer_rows(root: pathlib.Path) -> list[dict]:
    rows: list[dict] = []
    files: list[pathlib.Path] = []
    for base in sorted(root.glob("openbank-*/src/main")) + [root / r for r in CODE_EXTRA_ROOTS]:
        if base.is_dir():
            files += [f for f in base.rglob("*") if f.suffix in (".kt", ".java") and f.is_file()]
    for p in sorted(set(files)):
        rel = p.relative_to(root).as_posix()
        module = rel.split("/", 1)[0] if not rel.startswith(CODE_EXTRA_ROOTS) else "keycloak-extension"
        if module in CODE_EXCLUDED_MODULES:
            continue
        raw = p.read_text(encoding="utf-8", errors="replace")
        if not _cheap_hit(raw) or not code_signal(raw)[1]:  # stripping only removes text: no raw hit, no hit
            continue
        labels, marked = code_signal(strip_comments(raw))
        if not marked:
            continue
        alg = "+".join(sorted(labels)) if labels else "unresolved"
        rows.append({
            "realm": None, "signer": "unknown", "exposure": "internal", "file": rel,
            "id": rid(CODE_KIND, rel), "kind": CODE_KIND, "subject": f"{module}: {p.name}",
            "algorithm": alg, "implicit": False,
        })
    return rows


def load_code_signers(root: pathlib.Path) -> list[dict]:
    rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    block = rules.get("signing_algorithm_exceptions") or {}
    return list(block.get("code_signers") or [])


def load_d5_scope(root: pathlib.Path) -> list[str]:
    rules = yaml.safe_load((root / RULES_REL).read_text(encoding="utf-8")) or {}
    return list((rules.get("signing_algorithm_exceptions") or {}).get("d5_scope_files") or [])


def pq_status(row: dict, code_decl: dict | None) -> str | None:
    """Token rows wait for the issuer (D7); a code signer's status is only what rules.yaml declares."""
    if row["kind"] != CODE_KIND:
        return "pending-issuer"
    return None if code_decl is None else code_decl.get("pq_status")


# Families that may stand WITHOUT a declaration. Everything else — RSA, unpinned, unresolved,
# unknown attribute, unparseable or unplaced — needs one (fail closed).
COMPLIANT_FAMILIES = {"EC", "HMAC"}


def derive(root: pathlib.Path) -> list[dict]:
    gitops = root / GITOPS_REL
    rows: list[dict] = []
    for p in sorted(gitops.rglob("*realm-template.json")):
        rows += _realm_rows(p, p.relative_to(root).as_posix())
    cache: dict = {}
    wl_env: dict = {}
    for p in sorted(list(gitops.rglob("*.yaml")) + list(gitops.rglob("*.yml")) + list(gitops.rglob("*.json"))):
        if p.name.endswith("realm-template.json"):
            continue
        rows += _gitops_rows(p, p.relative_to(root).as_posix(), cache, wl_env)
    for p in sorted(root.glob("openbank-*/src/main/resources/application*")):
        if p.suffix in (".yaml", ".yml", ".properties"):
            rows += _service_config_rows(p, p.relative_to(root).as_posix(), wl_env)
    rows += _code_signer_rows(root)
    for r in rows:
        alg = r["algorithm"]
        if r["kind"] == CODE_KIND:
            r["family"] = code_family(alg)
        elif r["kind"] in ("unparseable", "client-unknown-alg", "idp-unknown-alg") or alg == "unresolved":
            r["family"] = "other"
        else:
            r["family"] = family(alg)
    ids = [r["id"] for r in rows]
    dupes = sorted({i for i in ids if ids.count(i) > 1})
    if dupes:
        raise ValueError(f"duplicate derived row ids (one exception would cover several rows): {dupes}")
    rows.sort(key=lambda r: (r["exposure"] != "external", r["kind"], r["id"]))
    return rows


def build(root: pathlib.Path) -> dict:
    rows = derive(root)
    by_id = {e.get("id"): e for e in load_exceptions(root)}
    code_by_id = {e.get("id"): e for e in load_code_signers(root)}
    for r in rows:
        e = by_id.get(r["id"])
        r["exception"] = None if e is None else {
            "reason": e.get("reason"), "owner": e.get("owner"), "issue": e.get("issue")}
        c = code_by_id.get(r["id"]) if r["kind"] == CODE_KIND else None
        r["pqStatus"] = pq_status(r, c)
        r["pq"] = None if c is None else {
            "counterparty": c.get("counterparty"), "reviewDate": str(c.get("review_date") or ""),
            "reason": c.get("reason"), "owner": c.get("owner"), "issue": c.get("issue"),
            "evidence": c.get("evidence")}
    return {
        "generatedBy": ".github/scripts/gen-signing-algorithm-inventory.py",
        "adr": "ADR-0391, ADR-0403",
        "source": "declared",
        "exposureRule": "realm openbank-customers => external; staff realm and in-cluster verifiers => internal",
        "entries": rows,
    }


def render(root: pathlib.Path) -> str:
    return json.dumps(build(root), indent=2, ensure_ascii=False, sort_keys=False) + "\n"


# ── self-test: every manifest shape the generator claims to read, plus near-misses ──────────────
KC_REL = f"{GITOPS_REL}/components/keycloak"
SVC_REL = f"{GITOPS_REL}/components/svc"


def _w(path: pathlib.Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text)


def _deploy(name: str, env: str, extra: str = "", kind: str = "Deployment") -> str:
    return (f"---\napiVersion: apps/v1\nkind: {kind}\nmetadata: {{name: {name}}}\nspec:\n  template:\n"
            f"    spec:\n      containers:\n        - name: app\n{extra}          env:\n{env}")


def _fixture(tmp: pathlib.Path) -> None:
    _w(tmp / KC_REL / "realm-template.json", json.dumps({
        "realm": "staff",  # no defaultSignatureAlgorithm, no key providers => implicit RS256 twice
        "identityProviders": [{"alias": "k8s", "config": {
            "jwtAuthorizationGrantAssertionSignatureAlg": "RS256", "clientAssertionSigningAlg": "ES256",
            "weirdAlg": "X", "syncMode": "LEGACY"}}],
        "webAuthnPolicyPasswordlessSignatureAlgorithms": ["ES256", "RS256"],
        "clients": [{"clientId": "tool", "attributes": {"id.token.signed.response.alg": "RS256"}},
                    {"clientId": "plain", "attributes": {"pkce.code.challenge.method": "S256"}}],
    }))
    _w(tmp / KC_REL / "customers-realm-template.json", json.dumps({
        "realm": "openbank-customers", "defaultSignatureAlgorithm": "ES256",
        "components": {"org.keycloak.keys.KeyProvider": [
            {"name": "ec", "providerId": "ecdsa-generated", "config": {"ecdsaEllipticCurveKey": ["P-256"]}},
            {"name": "rsa-passive", "providerId": "rsa-generated", "config": {"active": ["false"]}},
            {"name": "rsa-off", "providerId": "rsa-generated", "config": {"enabled": ["false"]}},
            {"name": "enc", "providerId": "rsa-enc-generated", "config": {"algorithm": ["RSA-OAEP"]}},
        ]},
        "clients": [
            {"clientId": "ext", "attributes": {"token.endpoint.auth.signing.alg": "RS256",
                                               "request.object.signature.alg": "ES256",
                                               "user.info.response.signature.alg": "RS256"}},
            {"clientId": "a:b", "attributes": {"id.token.encrypted.response.alg": "RSA-OAEP"}}],
    }))
    svc = tmp / SVC_REL
    E = "            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc/realms/openbank}\n"
    _w(svc / "svc.yaml", """
apiVersion: argoproj.io/v1alpha1
kind: Rollout
metadata: {name: pinned}
spec:
  template:
    spec:
      containers:
        - name: app
          env:
            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc/realms/openbank}
            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}
            - {name: QUARKUS_OIDC_PARTNER_TOKEN_SIGNATURE_ALGORITHM, value: RS256}
            - name: QUARKUS_OIDC_CM_TOKEN_SIGNATURE_ALGORITHM
              valueFrom: {configMapKeyRef: {name: oidc-pins, key: alg}}
            - name: QUARKUS_OIDC_SECRET_TOKEN_SIGNATURE_ALGORITHM
              valueFrom: {secretKeyRef: {name: s, key: alg}}
---
apiVersion: v1
kind: ConfigMap
metadata: {name: oidc-pins}
data: {alg: ES256}
---
apiVersion: v1
kind: ConfigMap
metadata: {name: oidc-env}
data: {QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM: RS256}
---
apiVersion: v1
kind: ConfigMap
metadata: {name: oidc-props}
data:
  app.properties: |
    # quarkus.oidc.token.signature-algorithm=ignored-comment
    quarkus.oidc.partner.auth-server-url=http://kc/realms/openbank-customers
    quarkus.oidc.partner.token.signature-algorithm=RS256
---
apiVersion: batch/v1
kind: CronJob
metadata: {name: client-only}
spec:
  jobTemplate:
    spec:
      template:
        spec:
          containers:
            - name: job
              env:
                - {name: QUARKUS_OIDC_CLIENT_AUTH_SERVER_URL, value: http://kc}
""" + _deploy("unpinned", E)
       + _deploy("envfrom", E, "          envFrom:\n            - configMapRef: {name: oidc-env}\n")
       + _deploy("dotted", E + "            - {name: quarkus.oidc.token.signature-algorithm, value: RS256}\n")
       + _deploy("lower", E + "            - {name: quarkus_oidc_x_token_signature_algorithm, value: RS256}\n"
                 "            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}\n")
       + _deploy("args", E, "          args: ['-Dquarkus.oidc.token.signature-algorithm=RS256', '-jar', 'app.jar']\n")
       + _deploy("customer", "            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc/realms/openbank-customers}\n"
                 "            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}\n")
       + _deploy("svcx", E + "            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}\n"))
    _w(svc / "manifest.json", json.dumps({"apiVersion": "apps/v1", "kind": "Deployment", "metadata": {"name": "fromjson"},
        "spec": {"template": {"spec": {"containers": [{"name": "app", "env": [
            {"name": "QUARKUS_OIDC_AUTH_SERVER_URL", "value": "http://kc/realms/openbank"},
            {"name": "QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM", "value": "RS256"}]}]}}}}))
    _w(svc / "rs.patch.json", json.dumps([
        {"op": "replace", "path": "/data/QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM", "value": "RS256"}]))
    _w(svc / "positional.patch.yaml", "- op: replace\n  path: /spec/template/spec/containers/0/env/1/value\n  value: RS256\n")
    _w(svc / "kustomization.yaml", "kind: Kustomization\npatches:\n  - patch: |-\n"
       "      - op: add\n        path: /x\n        value: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=RS256\n")
    _w(svc / "broken.yaml", "key: {{ not yaml\n")
    _w(svc / "broken-oidc.yaml", "env: {{ QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM }}: [\n")
    _w(svc / "svc-env.patch.yaml",
       "kind: Rollout\nmetadata: {name: pinned}\nspec:\n  template:\n    spec:\n      containers:\n"
       "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://other}\n")
    _w(svc / "unset.patch.yaml",
       "kind: Rollout\nmetadata: {name: other}\nspec:\n  template:\n    spec:\n      containers:\n"
       "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: \"\"}\n")
    _w(tmp / "openbank-svcx/src/main/resources/application.yaml", """
quarkus:
  oidc:
    auth-server-url: http://kc/realms/openbank
    cust:
      auth-server-url: ${CUST_URL:http://kc/realms/openbank-customers}
      token:
        signature-algorithm: ${QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM:}
    nopin:
      tenant-enabled: true
      auth-server-url: http://kc/realms/openbank
  oidc-client:
    other:
      auth-server-url: http://kc/realms/openbank
""")
    _w(tmp / "openbank-svcy/src/main/resources/application.yaml",
       "quarkus:\n  oidc:\n    t:\n      auth-server-url: http://kc/realms/openbank\n"
       "      token: {signature-algorithm: '${QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM:}'}\n")
    # Review round 3 (#17922) ------------------------------------------------------------------
    # 1. a JSON6902 op WITHOUT a value on env (remove of the pin by position)
    _w(svc / "remove.patch.yaml", "- op: remove\n  path: /spec/template/spec/containers/0/env/1\n")
    # 4. YAML anchors/aliases in a file naming quarkus.oidc are refused, not counted
    _w(svc / "alias.yaml", "x: &pin RS256\nkind: ConfigMap\nmetadata: {name: a}\n"
       "data: {QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM: *pin}\n")
    # 3. ${VAR} resolution through envFrom / overlays / ambiguous names / opaque kustomize patches
    pinned_tenant = ("quarkus:\n  oidc:\n    t:\n      auth-server-url: http://kc/realms/openbank\n"
                     "      token: {signature-algorithm: '${QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM:}'}\n")
    pin_env = "            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: ES256}\n"
    for m in ("svce", "svcp", "svcd", "svco"):
        _w(tmp / f"openbank-{m}/src/main/resources/application.yaml", pinned_tenant)
    _w(tmp / GITOPS_REL / "components/r3/r3.yaml",
       _deploy("svce", E, "          envFrom:\n            - configMapRef: {name: elsewhere}\n")
       + _deploy("svcp", E + pin_env) + _deploy("svcd", E + pin_env) + _deploy("svco", E + pin_env))
    _w(tmp / GITOPS_REL / "components/r3b/dup.yaml", _deploy("svcd", E + pin_env))
    _w(tmp / GITOPS_REL / "overlays/o/svcp-env.patch.yaml",
       "kind: Deployment\nmetadata: {name: svcp}\nspec:\n  template:\n    spec:\n      containers:\n"
       "        - name: app\n          env:\n            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: RS256}\n")
    _w(tmp / GITOPS_REL / "overlays/o/kustomization.yaml",
       "kind: Kustomization\npatches:\n  - path: svco.json6902.yaml\n    target: {kind: Deployment, name: svco}\n")
    _w(tmp / GITOPS_REL / "overlays/o/svco.json6902.yaml",
       "- op: add\n  path: /spec/template/spec/containers/0/env/-\n  value: {name: FOO, value: bar}\n")
    # 2. tenant defined by a key other than auth-server-url/tenant-enabled; an unplaceable pin key
    _w(tmp / "openbank-svcz/src/main/resources/application.properties",
       "quarkus.oidc.impl.client-id=x\nquarkus.oidc.legacy.token.signature-algorithm-override=RS256\n"
       # round 4: a tenant whose NAME collides with a default-tenant key, defined by auth-server-url
       "quarkus.oidc.provider.auth-server-url=http://kc/realms/openbank\n")
    # round 4: selector / regex-name patch targets make every workload of that kind opaque; the same
    # variable assigned twice with different values in one workload is ambiguous
    for m in ("svcl", "svcr", "svcm"):
        _w(tmp / f"openbank-{m}/src/main/resources/application.yaml", pinned_tenant)
    _w(tmp / GITOPS_REL / "components/r4/r4.yaml",
       _deploy("svcl", E + pin_env, kind="StatefulSet") + _deploy("svcr", E + pin_env, kind="DaemonSet")
       + _deploy("svcm", E + pin_env)
       + "        - name: side\n          env:\n            - {name: QUARKUS_OIDC_AUTH_SERVER_URL, value: http://kc/realms/openbank}\n"
       "            - {name: QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM, value: RS256}\n")
    _w(tmp / GITOPS_REL / "overlays/o2/kustomization.yaml",
       "kind: Kustomization\npatches:\n"
       "  - path: env.json6902.yaml\n    target: {kind: StatefulSet, labelSelector: app=svcl}\n"
       "  - path: env.json6902.yaml\n    target: {kind: DaemonSet, name: 'svcr-.*'}\n")
    _w(tmp / GITOPS_REL / "overlays/o2/env.json6902.yaml",
       "- op: add\n  path: /spec/template/spec/containers/0/env/-\n  value: {name: FOO, value: bar}\n")
    # in-code signers (ADR-0403): the real shapes the scanner must catch, and the ones it must ignore
    K = "src/main/kotlin/p"
    JV = "src/main/java/p"
    S = f"openbank-svcsig/{K}"
    _w(tmp / f"{S}/A.kt", 'val s = Signature.getInstance("SHA256withECDSA")  // inline comment "RS256"\n')
    _w(tmp / f"{S}/B.kt", 'val a = listOf("RS256", "EdDSA")\n')
    _w(tmp / f"{S}/C.kt", "val s = Signature.getInstance(name)\n")
    _w(tmp / f"{S}/Comment.kt", '// "RS256" is not used here\n/* "ES256" */\n/*\n * "EdDSA"\n */\n')
    _w(tmp / "openbank-svcsig/src/test/kotlin/p/T.kt", 'val a = "RS256"\n')
    _w(tmp / f"openbank-libs-testing/{K}/L.kt", 'val a = "SHA256withRSA"\n')
    # multiline `Signature\n.getInstance(CONST)` in a .java file, after a leading block comment
    _w(tmp / f"openbank-svcsig/{JV}/D.java",
       '/* header */\nclass D {\n  static final String ALG = "SHA256withRSA";\n  void f() throws Exception {\n'
       '    java.security.Signature s = java.security.Signature\n        .getInstance(\n            ALG);\n  }\n}\n')
    _w(tmp / f"{S}/E.kt", "import java.security.Signature as Sig\nval s = Sig.getInstance(NAME_FROM_ELSEWHERE)\n")
    _w(tmp / f"{S}/F.kt", '/* note */ val alg = "PS256"\n')            # code AFTER a closing */ on the same line
    _w(tmp / f"{S}/G.kt", "val spec = SigningAlgorithmSpec.RSASSA_PKCS1_V1_5_SHA_256\n")
    _w(tmp / f"{S}/H.kt", "val b = JcaContentSignerBuilder(alg)\n")  # BouncyCastle CMS, algorithm unresolved
    _w(tmp / f"{S}/I.kt", 'val d = exchange("sign", fields)\n')        # OpenBao Transit sign call
    _w(tmp / f"{S}/J.kt", "val t = Jwt.claims().issuer(i).sign()\n")   # SmallRye JWT
    _w(tmp / f"{S}/K.kt", "val a = SignatureAlgorithm.ES256\n")        # jjwt
    _w(tmp / f"{S}/M.kt", "val a = Algorithm.RSA256(pub, priv)\n")     # auth0
    _w(tmp / f"{S}/N.kt", 'val a = "ES256K"\n')
    _w(tmp / f"{S}/O.kt", 'val a = "ML-DSA-87"\n')                      # post-quantum: its own family
    _w(tmp / f"{S}/Q.kt", "val a = JWSAlgorithm.FOOBAR\n")             # a name the scanner cannot place
    _w(tmp / f"{S}/R.kt", 'import io.jsonwebtoken.Jwts\nval a = "HS256"\n')
    _w(tmp / f"{S}/P1.kt", "import org.bouncycastle.crypto.signers.Ed25519Signer\nval s = Ed25519Signer()\n")   # BC lightweight
    _w(tmp / f"{S}/P2.kt", "import com.google.crypto.tink.PublicKeySign\nval s: PublicKeySign = h\n")             # Tink
    _w(tmp / f"{S}/P3.kt", "val r = kms.sign(req)\n")                                                              # KMS, no spec
    _w(tmp / f"{S}/P4.kt", "import java.security.PublicKey\nval v = HomeGrownSignatureVerifier(key)\n")          # catch-all
    _w(tmp / f"{S}/P6.kt", "val r = SignRequest(id)\n")                                                             # domain DTO: NOT a hit
    _w(tmp / f"{S}/P7.kt", "import software.amazon.awssdk.services.kms.model.SignRequest\nval r = SignRequest.builder()\n")  # KMS SDK request
    _w(tmp / f"{S}/P8.kt", 'import javax.crypto.Mac\nval s = AnchorHmacSigner(k)\nval m = Mac.getInstance("HmacSHA256")\n')  # symmetric signer
    _w(tmp / f"{S}/P10.kt", 'val m = Mac.getInstance("HmacSHA256")\n')                                          # a bare keyed hash: NOT a hit
    _w(tmp / f"{S}/P9.kt", "val r = client.asymmetricSign(req)\n")                                                # GCP Cloud KMS
    _w(tmp / f"{S}/P5.kt", "val v = HomeGrownSigner(key)\n")                                                       # no crypto import: NOT a hit
    _w(tmp / "openbank-other/src/main/resources/ml.txt", 'val a = "ML-DSA-87"\n')                                  # evidence in another module
    _w(tmp / "openbank-infra/docker/keycloak/extension/src/main/java/p/X.java", 'class X { String a = "ES256"; }\n')
    gov = tmp / "openbank-libs/governance"
    _w(gov / "rules.yaml", "signing_algorithm_exceptions:\n  allowed:\n"
       f"    - {{id: '{rid('client', KC_REL + '/realm-template.json', 'staff', 'tool', 'id.token.signed.response.alg')}', reason: r, owner: o, issue: '#1'}}\n")


KC_STAFF = f"{KC_REL}/realm-template.json"
KC_CUST = f"{KC_REL}/customers-realm-template.json"
SVC = f"{SVC_REL}/svc.yaml"


def _v(file: str, scope: str, tenant: str = "default") -> str:
    return rid("verifier", file, scope, tenant)


A = "Deployment/{} / app"
FIXTURE_EXPECT = {
    rid("realm-default", KC_STAFF, "staff"): ("RS256", "RSA", "internal"),
    rid("realm-key", KC_STAFF, "staff", "implicit-rsa-generated"): ("RS256", "RSA", "internal"),
    rid("client", KC_STAFF, "staff", "tool", "id.token.signed.response.alg"): ("RS256", "RSA", "internal"),
    rid("realm-default", KC_CUST, "openbank-customers"): ("ES256", "EC", "external"),
    rid("realm-key", KC_CUST, "openbank-customers", "ec"): ("ES256", "EC", "external"),
    rid("realm-key", KC_CUST, "openbank-customers", "rsa-passive"): ("RS256", "RSA", "external"),
    rid("client", KC_CUST, "openbank-customers", "ext", "token.endpoint.auth.signing.alg"): ("RS256", "RSA", "external"),
    rid("client", KC_CUST, "openbank-customers", "ext", "request.object.signature.alg"): ("ES256", "EC", "external"),
    rid("client", KC_CUST, "openbank-customers", "ext", "user.info.response.signature.alg"): ("RS256", "RSA", "external"),
    rid("client", KC_CUST, "openbank-customers", "a:b", "id.token.encrypted.response.alg"): ("RSA-OAEP", "other", "external"),
    _v(SVC, "Rollout/pinned / app"): ("ES256", "EC", "internal"),
    _v(SVC, "Rollout/pinned / app", "partner"): ("RS256", "RSA", "internal"),
    _v(SVC, "Rollout/pinned / app", "cm"): ("ES256", "EC", "internal"),
    _v(SVC, "Rollout/pinned / app", "secret"): ("unresolved", "other", "internal"),
    _v(SVC, "ConfigMap/oidc-env"): ("RS256", "RSA", "internal"),
    _v(SVC, "ConfigMap/oidc-props", "partner"): ("RS256", "RSA", "external"),
    _v(SVC, A.format("unpinned")): (None, "unpinned", "internal"),
    rid("verifier", SVC, A.format("envfrom"), "default", "envFrom"): ("RS256", "RSA", "internal"),
    _v(SVC, A.format("dotted")): ("RS256", "RSA", "internal"),
    _v(SVC, A.format("lower"), "x"): ("RS256", "RSA", "internal"),
    _v(SVC, A.format("lower")): ("ES256", "EC", "internal"),
    _v(SVC, A.format("args")): ("RS256", "RSA", "internal"),
    _v(SVC, A.format("customer")): ("ES256", "EC", "external"),
    _v(SVC, A.format("svcx")): ("ES256", "EC", "internal"),
    _v(f"{SVC_REL}/manifest.json", A.format("fromjson")): ("RS256", "RSA", "internal"),
    _v(f"{SVC_REL}/rs.patch.json", "json6902[0] /data/QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM"): ("RS256", "RSA", "internal"),
    _v(f"{SVC_REL}/positional.patch.yaml", "json6902[0] /spec/template/spec/containers/0/env/1/value", "positional"): ("unresolved", "other", "external"),
    rid("unplaced", f"{SVC_REL}/kustomization.yaml"): (None, "other", "internal"),
    _v(f"{SVC_REL}/unset.patch.yaml", "Rollout/other / app"): (None, "unpinned", "internal"),
    rid("unparseable", f"{SVC_REL}/broken-oidc.yaml"): (None, "other", "internal"),
    _v("openbank-svcx/src/main/resources/application.yaml", "quarkus.oidc", "cust"): ("ES256", "EC", "external"),
    _v("openbank-svcx/src/main/resources/application.yaml", "quarkus.oidc", "nopin"): (None, "unpinned", "internal"),
    _v("openbank-svcy/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    # review round 3
    _v(f"{SVC_REL}/remove.patch.yaml", "json6902[0] /spec/template/spec/containers/0/env/1 (remove)", "positional"): ("unresolved", "other", "external"),
    rid("yaml-alias", f"{SVC_REL}/alias.yaml"): (None, "other", "internal"),
    _v(f"{GITOPS_REL}/components/r3/r3.yaml", A.format("svce")): (None, "unpinned", "internal"),
    _v(f"{GITOPS_REL}/components/r3/r3.yaml", A.format("svcp")): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r3/r3.yaml", A.format("svcd")): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r3/r3.yaml", A.format("svco")): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r3b/dup.yaml", A.format("svcd")): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/overlays/o/svcp-env.patch.yaml", "Deployment/svcp / app"): ("RS256", "RSA", "internal"),
    _v("openbank-svce/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svcp/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svcd/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svco/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svcz/src/main/resources/application.properties", "quarkus.oidc", "impl"): (None, "unpinned", "internal"),
    _v("openbank-svcz/src/main/resources/application.properties", "quarkus.oidc", "legacy"): (None, "unpinned", "internal"),
    rid("unplaced", "openbank-svcz/src/main/resources/application.properties#quarkus.oidc.legacy.token.signature-algorithm-override"): (None, "other", "internal"),
    # review round 4
    rid("idp", KC_STAFF, "staff", "k8s", "jwtAuthorizationGrantAssertionSignatureAlg"): ("RS256", "RSA", "internal"),
    rid("idp", KC_STAFF, "staff", "k8s", "clientAssertionSigningAlg"): ("ES256", "EC", "internal"),
    rid("idp", KC_STAFF, "staff", "k8s", "weirdAlg"): ("X", "other", "internal"),
    rid("realm-attr", KC_STAFF, "staff", "webAuthnPolicyPasswordlessSignatureAlgorithms", "ES256"): ("ES256", "EC", "internal"),
    rid("realm-attr", KC_STAFF, "staff", "webAuthnPolicyPasswordlessSignatureAlgorithms", "RS256"): ("RS256", "RSA", "internal"),
    _v("openbank-svcz/src/main/resources/application.properties", "quarkus.oidc", "provider"): (None, "unpinned", "internal"),
    _v(f"{GITOPS_REL}/components/r4/r4.yaml", "StatefulSet/svcl / app"): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r4/r4.yaml", "DaemonSet/svcr / app"): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r4/r4.yaml", A.format("svcm")): ("ES256", "EC", "internal"),
    _v(f"{GITOPS_REL}/components/r4/r4.yaml", "Deployment/svcm / side"): ("RS256", "RSA", "internal"),
    _v("openbank-svcl/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svcr/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    _v("openbank-svcm/src/main/resources/application.yaml", "quarkus.oidc", "t"): ("unresolved", "other", "internal"),
    # in-code signers (ADR-0403)
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/A.kt"): ("ECDSA", "EC", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/B.kt"): ("EdDSA+RSA", "RSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/C.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/java/p/D.java"): ("RSA", "RSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/E.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/F.kt"): ("RSA", "RSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/G.kt"): ("RSA", "RSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/H.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/I.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/J.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/K.kt"): ("ECDSA", "EC", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/M.kt"): ("RSA", "RSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/N.kt"): ("ECDSA", "EC", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/O.kt"): ("ML-DSA", "ML-DSA", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/Q.kt"): ("other", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/R.kt"): ("HMAC", "HMAC", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P1.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P2.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P3.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P4.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P7.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P8.kt"): ("HMAC", "HMAC", "internal"),
    rid("code-signer", "openbank-svcsig/src/main/kotlin/p/P9.kt"): ("unresolved", "other", "internal"),
    rid("code-signer", "openbank-infra/docker/keycloak/extension/src/main/java/p/X.java"): ("ECDSA", "EC", "internal"),
}


def self_test() -> int:
    failures: list[str] = []
    cases = 0
    with tempfile.TemporaryDirectory() as d:
        tmp = pathlib.Path(d)
        _fixture(tmp)
        rows = {r["id"]: r for r in build(tmp)["entries"]}
        for rid_, (alg, fam, exp) in FIXTURE_EXPECT.items():
            cases += 1
            r = rows.get(rid_)
            if r is None:
                failures.append(f"missing row {rid_}")
            elif (r["algorithm"], r["family"], r["exposure"]) != (alg, fam, exp):
                failures.append(f"{rid_}: got {(r['algorithm'], r['family'], r['exposure'])}, want {(alg, fam, exp)}")
        cases += 7
        for fam_in, fam_out in (([], 'other'), (['ECDSA'], 'EC'), (['ML-DSA'], 'ML-DSA'), (['HMAC'], 'HMAC'), (['EdDSA'], 'EdDSA'), (['weird'], 'other')):
            cases += 1
            if code_family('+'.join(fam_in) or 'unresolved') != fam_out:
                failures.append(f'code_family({fam_in}) must be {fam_out}')
        if any("rsa-off" in x or ":enc" in x for x in rows):
            failures.append("a DISABLED key and an encryption key must not be rows")
        if any("client-only" in x or ":plain:" in x or "broken.yaml" in x
               or x.endswith(":quarkus.oidc:other") for x in rows):
            failures.append("OIDC-client-only workload / alg-less client / OIDC-free broken file / oidc-client must not be rows")
        if any("svc-env.patch" in x for x in rows):
            failures.append("a patch that sets no pin must not create an unpinned row")
        if ((rows.get(rid("client", KC_STAFF, "staff", "tool", "id.token.signed.response.alg")) or {})
                .get("exception") or {}).get("owner") != "o":
            failures.append("declared exception not joined onto its row")
        if rows.get(rid("client", KC_CUST, "openbank-customers", "ext", "user.info.response.signature.alg"), {}).get("signer") != "bank":
            failures.append("user.info.response.signature.alg must be BANK-signed")
        if len(rows) != len(FIXTURE_EXPECT):
            failures.append(f"row count {len(rows)} != {len(FIXTURE_EXPECT)}: {sorted(set(rows) - set(FIXTURE_EXPECT))}")
        if any(r["pqStatus"] != "pending-issuer" for k, r in rows.items() if r["kind"] != CODE_KIND):
            failures.append("every token row must be pending-issuer")
        if any(r["pqStatus"] is not None for r in rows.values() if r["kind"] == CODE_KIND):
            failures.append("an undeclared code signer must have NO status")
        if any("T.kt" in x or "Comment.kt" in x or "L.kt" in x for x in rows):
            failures.append("test sources, comment-only files and openbank-libs-testing must not be code-signer rows")
        if render(tmp) != render(tmp):
            failures.append("output is not deterministic")
        cases += 1
        (tmp / KC_REL / "copy-realm-template.json").write_text((tmp / KC_STAFF).read_text())
        try:
            ids = [r["id"] for r in derive(tmp) if r["realm"] == "staff"]
            want = 2 * sum(1 for r in rows.values() if r["realm"] == "staff")
            if len(ids) != len(set(ids)) or len(ids) != want:
                failures.append(f"same-name realms in two files must yield {want} distinct ids, got {ids}")
        except ValueError as exc:
            failures.append(f"same-name realms in two files collided: {exc}")
    for f in failures:
        print(f"SELF-TEST FAIL: {f}")
    print(f"self-test: {cases} cases, {len(failures)} failure(s)")
    return 1 if failures else 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    out = ROOT / OUT_REL
    text = render(ROOT)
    n = len(json.loads(text)["entries"])
    if "--check" in argv:
        current = out.read_text(encoding="utf-8") if out.exists() else ""
        print(f"SUBJECTS={n}")
        if current != text:
            sys.stderr.write(
                f"::error title=Signing algorithm inventory::{OUT_REL} is stale — run "
                "'python3 .github/scripts/gen-signing-algorithm-inventory.py' and commit the result.\n")
            return 1
        print(f"signing-algorithm-inventory: {OUT_REL} is in sync ({n} rows).")
        return 0
    out.write_text(text, encoding="utf-8")
    print(f"signing-algorithm-inventory: wrote {OUT_REL} ({n} rows)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
