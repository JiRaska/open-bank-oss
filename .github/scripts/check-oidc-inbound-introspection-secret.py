#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""An inbound `quarkus.oidc` block that names a client-id must also authenticate as it.

Why this exists
---------------
Quarkus verifies a bearer JWT locally against the realm's JWKS. A token it cannot verify that way
(an opaque token, or a JWT whose key it cannot resolve) is sent to Keycloak's
`token/introspect` endpoint, authenticated as the block's `client-id`. With no
`credentials.secret`, Keycloak answers `401 invalid_client` and the request is rejected.
campaign-service shipped that shape and failed exactly that way on 2026-12-01; the
`quarkus.oidc-client` (OUTBOUND) block next to it carried the secret, so the file read as
configured. JWT traffic verifies locally, so the path stays silent until the first token that
needs introspection.

WHAT IT CHECKS (committed artifacts only, no cluster access)
  Every `openbank-*/src/main/resources/application[-<profile>].y(a)ml` is parsed and FLATTENED, so
  the nested form, the dotted one-liner (`quarkus.oidc.client-id: x`) and `"%prod":` profile blocks
  all resolve to the same property names. Effective config is evaluated for the default profile
  and for every non-dev/test profile (base overlaid with that profile's keys). An OIDC block is
  the default tenant (`quarkus.oidc.`) or a named tenant (`quarkus.oidc.<tenant>.`) that sets
  `client-id`. Such a block must, unless BOTH `token.allow-jwt-introspection` and
  `token.allow-opaque-token-introspection` are false, supply `credentials.secret` or
  `credentials.client-secret.value` — or, for the default tenant only, a real container env entry
  `name: QUARKUS_OIDC_CREDENTIALS_SECRET` in the service's gitops component.

FAIL-CLOSED BY CONSTRUCTION
  - a YAML file that does not parse is an error, never "no config";
  - a key under `quarkus.oidc` that is not a property path (e.g. `quarkus.oidc` set to a scalar or
    list) is counted as UNPARSED and is an error, so an unknown shape cannot pass silently;
  - an empty walk is an error (the probe is broken, not the fleet clean);
  - a baselined service that is now compliant is an error under --enforce (stale baseline).

WHAT IT CANNOT CATCH
  - a secret declared as `${VAR:default}` whose env var is unset in the cluster (resolves to the
    local default); `oidc-client-secret-wiring` covers env provisioning for the outbound client;
  - a client-id that does not exist in the realm (introspection fails with a secret too);
  - a secret supplied through `envFrom` or a config source other than gitops env entries;
  - inbound blocks with no client-id (ap2, mcp, product-catalog today).

Usage: check-oidc-inbound-introspection-secret.py [--enforce] [--self-test] [--root DIR]
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
import tempfile

import yaml

ENV_NAME = "QUARKUS_OIDC_CREDENTIALS_SECRET"
IGNORED_PROFILES = {"dev", "test"}
APP_FILE = re.compile(r"^application(?:-([A-Za-z0-9_.-]+))?\.ya?ml$")

# Known first segments of a DEFAULT-tenant property (quarkus.oidc.<segment>...). Anything else
# directly under quarkus.oidc that carries `.client-id` is treated as a named tenant.
DEFAULT_TENANT_SEGMENTS = {
    "auth-server-url", "client-id", "credentials", "token", "authentication", "application-type",
    "tenant-enabled", "tenant-id", "tls", "roles", "introspection-path", "jwks-path", "discovery-enabled",
    "connection-delay", "connection-retry-count", "connection-timeout", "proxy", "logout", "token-state-manager",
    "provider", "public-key", "resolve-tenants-with-issuer", "allow-token-introspection-cache",
    "allow-user-info-cache", "cache-user-info-in-idtoken", "token-cache", "end-session-path", "user-info-path",
    "authorization-path", "token-path", "revoke-path", "client-name", "certificate-chain", "jwks",
    "introspection-credentials", "cors", "default-tenant-enabled", "health", "devui", "enabled",
    "use-blocking-dns-lookup", "max-pool-size", "follow-redirects", "registration-path", "codegrant",
}

# service dir -> issue. Measured 2026-12-01 (see gates.yaml rationale).
BASELINE = {
    "openbank-campaign-service": "#17780",  # fixed by #17781; remove this entry there
    "openbank-copilot-service": "#17800",
    "openbank-customer-edge": "#17800",
    "openbank-incentive-service": "#17800",  # no OIDC secret env mounted at all
    "openbank-tax-reporting-service": "#17800",  # inbound client-id names no realm client
    "openbank-balance-service": "#17800",  # named tenant mcp-customer, behind BALANCE_MCP_ENABLED
}


class ScanError(Exception):
    pass


def _flatten(node, prefix: str, out: dict[str, object]) -> None:
    if isinstance(node, dict):
        for k, v in node.items():
            key = str(k).strip('"')
            _flatten(v, f"{prefix}.{key}" if prefix else key, out)
    else:
        out[prefix] = node


def _profiles(path: pathlib.Path) -> dict[str, dict[str, object]]:
    """profile ('' = default) -> flattened properties declared in this file for that profile."""
    try:
        doc = yaml.safe_load(path.read_text())
    except yaml.YAMLError as e:
        raise ScanError(f"{path}: YAML does not parse ({e.__class__.__name__}); refusing to treat it as empty") from e
    if doc is None:
        return {}
    if not isinstance(doc, dict):
        raise ScanError(f"{path}: top level is not a mapping")
    m = APP_FILE.match(path.name)
    file_profile = (m.group(1) or "") if m else ""
    result: dict[str, dict[str, object]] = {}
    for k, v in doc.items():
        key = str(k)
        if key.startswith("%"):
            if file_profile:
                raise ScanError(f"{path}: profile block {key} inside a profile file")
            flat: dict[str, object] = {}
            _flatten(v, "", flat)
            for prof in key[1:].split(","):
                result.setdefault(prof.strip(), {}).update(flat)
        else:
            flat = {}
            _flatten({key: v}, "", flat)
            result.setdefault(file_profile, {}).update(flat)
    return result


def _service_profiles(res_dir: pathlib.Path) -> dict[str, dict[str, object]]:
    per_profile: dict[str, dict[str, object]] = {}
    for f in sorted(res_dir.iterdir()):
        if APP_FILE.match(f.name):
            for prof, props in _profiles(f).items():
                per_profile.setdefault(prof, {}).update(props)
    base = per_profile.get("", {})
    effective = {"": dict(base)}
    for prof, props in per_profile.items():
        if prof and prof not in IGNORED_PROFILES:
            effective[prof] = {**base, **props}
    return effective


def _oidc_blocks(props: dict[str, object]) -> tuple[list[str], list[str]]:
    """Return (block prefixes that set client-id, unparsed oidc keys)."""
    blocks, unparsed = [], []
    for key in props:
        if key == "quarkus.oidc" or (key.startswith("quarkus.oidc") and not key.startswith(("quarkus.oidc.", "quarkus.oidc-"))):
            unparsed.append(key)
            continue
        if not key.startswith("quarkus.oidc.") or not key.endswith(".client-id"):
            continue
        middle = key[len("quarkus.oidc."):-len(".client-id")]
        if middle == "":
            blocks.append("quarkus.oidc")
        elif "." not in middle and middle not in DEFAULT_TENANT_SEGMENTS:
            blocks.append(f"quarkus.oidc.{middle}")
        # deeper paths ending in client-id (e.g. introspection-credentials) are not a block
    return blocks, unparsed


def _truthy(v) -> bool:
    return v is not None and str(v).strip() != ""


def _block_ok(props: dict[str, object], block: str) -> bool:
    if not _truthy(props.get(f"{block}.client-id")):
        return True
    if props.get(f"{block}.tenant-enabled") is False:
        return True  # a literally disabled tenant never introspects; an expression is assumed live
    if props.get(f"{block}.token.allow-jwt-introspection") is False and props.get(
        f"{block}.token.allow-opaque-token-introspection"
    ) is False:
        return True
    return _truthy(props.get(f"{block}.credentials.secret")) or _truthy(props.get(f"{block}.credentials.client-secret.value"))


def _env_entries(node, found: list[str]) -> None:
    if isinstance(node, dict):
        env = node.get("env")
        if isinstance(env, list):
            found.extend(str(e.get("name")) for e in env if isinstance(e, dict))
        for v in node.values():
            _env_entries(v, found)
    elif isinstance(node, list):
        for v in node:
            _env_entries(v, found)


def _env_supplied(root: pathlib.Path, service: str) -> bool:
    comp = root / "openbank-infra" / "gitops" / "components" / service.removeprefix("openbank-")
    if not comp.is_dir():
        return False
    for p in comp.rglob("*.y*ml"):
        try:
            docs = list(yaml.safe_load_all(p.read_text()))
        except yaml.YAMLError:
            continue  # templated/helm files; a secret hidden there is simply not credited
        names: list[str] = []
        for d in docs:
            _env_entries(d, names)
        if ENV_NAME in names:
            return True
    return False


def scan(root: pathlib.Path) -> tuple[int, list[str], list[str]]:
    """(services with an inbound oidc block, offending services, errors)."""
    walked, offenders, errors = 0, [], []
    for res_dir in sorted(root.glob("openbank-*/src/main/resources")):
        service = res_dir.parts[len(root.parts)]
        try:
            profiles = _service_profiles(res_dir)
        except ScanError as e:
            errors.append(str(e))
            continue
        seen = False
        bad = False
        for prof, props in profiles.items():
            blocks, unparsed = _oidc_blocks(props)
            for k in unparsed:
                errors.append(f"{service} profile '{prof or 'default'}': unparsed OIDC key '{k}'")
            if blocks or any(k.startswith("quarkus.oidc.") for k in props):
                seen = True
            for b in blocks:
                if _block_ok(props, b):
                    continue
                if b == "quarkus.oidc" and _env_supplied(root, service):
                    continue
                bad = True
        walked += seen
        if bad:
            offenders.append(service)
    return walked, offenders, errors


def run(root: pathlib.Path, enforce: bool, baseline: dict[str, str]) -> int:
    walked, offenders, errors = scan(root)
    print(f"oidc-inbound-introspection-secret: walked {walked} services with inbound quarkus.oidc config")
    print(f"SUBJECTS={walked}")
    new = [s for s in offenders if s not in baseline]
    stale = [s for s in baseline if s not in offenders]
    for s in sorted(set(offenders) & set(baseline)):
        print(f"  baselined ({baseline[s]}): {s}")
    for e in errors:
        print(f"::error::{e}")
    level = "error" if enforce else "warning"
    for s in stale:
        print(f"::{level}::{s} is baselined but now compliant (or gone) - remove it from BASELINE")
    for s in new:
        print(
            f"::{level} file={s}/src/main/resources/application.yaml::inbound quarkus.oidc names a client-id "
            f"but no credentials.secret - token introspection will fail with 401 invalid_client"
        )
    if walked == 0:
        print("::error::walked no inbound oidc config - the probe is broken, not the fleet clean")
        return 1
    if errors:
        return 1
    return 1 if (enforce and (new or stale)) else 0


def self_test() -> int:
    ok = True

    def check(cond: bool, msg: str) -> None:
        nonlocal ok
        if not cond:
            print(f"SELF-TEST FAIL: {msg}")
            ok = False

    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)

        def svc(name: str, text: str, fname: str = "application.yaml") -> None:
            p = root / name / "src/main/resources"
            p.mkdir(parents=True, exist_ok=True)
            (p / fname).write_text(text)

        svc("openbank-bad-service", "quarkus:\n  oidc:\n    auth-server-url: x\n    client-id: c\n")
        svc("openbank-good-service", "quarkus:\n  oidc:\n    client-id: c\n    credentials:\n      secret: ${S:x}\n")
        svc("openbank-nested-service", "quarkus:\n  oidc:\n    client-id: c\n    credentials:\n      client-secret:\n        value: v\n")
        svc("openbank-off-service", "quarkus:\n  oidc:\n    client-id: c\n    token:\n      allow-jwt-introspection: false\n      allow-opaque-token-introspection: false\n")
        svc("openbank-half-off-service", "quarkus:\n  oidc:\n    client-id: c\n    token:\n      allow-jwt-introspection: false\n")
        svc("openbank-noclient-service", "quarkus:\n  oidc:\n    auth-server-url: x\n")
        svc("openbank-dotted-service", "quarkus.oidc.client-id: c\n")
        svc("openbank-prodblock-service", "quarkus:\n  oidc:\n    auth-server-url: x\n\"%prod\":\n  quarkus:\n    oidc:\n      client-id: c\n")
        svc("openbank-testonly-service", "quarkus:\n  oidc:\n    auth-server-url: x\n\"%test\":\n  quarkus:\n    oidc:\n      client-id: c\n")
        svc("openbank-profilefile-service", "quarkus:\n  oidc:\n    auth-server-url: x\n")
        svc("openbank-profilefile-service", "quarkus:\n  oidc:\n    client-id: c\n", "application-prod.yml")
        svc("openbank-tenant-service", "quarkus:\n  oidc:\n    auth-server-url: x\n    customers:\n      client-id: c\n")
        svc("openbank-env-service", "quarkus:\n  oidc:\n    client-id: c\n")
        comp = root / "openbank-infra/gitops/components/env-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"spec:\n  containers:\n  - env:\n    - name: {ENV_NAME}\n")
        svc("openbank-comment-service", "quarkus:\n  oidc:\n    client-id: c\n")
        comp = root / "openbank-infra/gitops/components/comment-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"# {ENV_NAME} would go here\nspec: {{}}\n")

        walked, offenders, errors = scan(root)
        expect = sorted([
            "openbank-bad-service", "openbank-half-off-service", "openbank-dotted-service",
            "openbank-prodblock-service", "openbank-profilefile-service", "openbank-tenant-service",
            "openbank-comment-service",
        ])
        check(sorted(offenders) == expect, f"offenders {sorted(offenders)} != {expect}")
        check(not errors, f"unexpected errors {errors}")
        check(run(root, True, {}) == 1, "an unbaselined offender did not fail --enforce")
        check(run(root, True, {s: "#0" for s in expect}) == 0, "a fully baselined tree did not pass")
        check(run(root, True, {**{s: "#0" for s in expect}, "openbank-good-service": "#0"}) == 1,
              "a stale baseline entry did not fail --enforce")

        svc("openbank-broken-service", "quarkus:\n  oidc: [\n")
        check(run(root, False, {s: "#0" for s in expect}) == 1, "an unparseable YAML did not fail")
        (root / "openbank-broken-service/src/main/resources/application.yaml").write_text("quarkus:\n  oidc: true\n")
        check(run(root, False, {s: "#0" for s in expect}) == 1, "an unparsed oidc shape did not fail")

        check(run(root / "empty", True, {}) == 1, "an empty walk passed")
    print("self-test:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--root", default=str(pathlib.Path(__file__).resolve().parents[2]))
    a = ap.parse_args()
    if a.self_test:
        return self_test()
    return run(pathlib.Path(a.root), a.enforce, BASELINE)


if __name__ == "__main__":
    sys.exit(main())
