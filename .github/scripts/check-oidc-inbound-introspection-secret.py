#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""An inbound `quarkus.oidc` block that names a client-id must also authenticate as it.

Why this exists
---------------
Quarkus verifies a bearer JWT locally against the realm's JWKS. A token it cannot verify that way
(an opaque token, or a JWT whose key it cannot resolve) is sent to Keycloak's
`token/introspect` endpoint, authenticated as `quarkus.oidc.client-id`. With no
`quarkus.oidc.credentials.secret`, Keycloak answers `401 invalid_client` and the request is
rejected. campaign-service shipped that shape and failed exactly that way on 2026-12-01; the
`quarkus.oidc-client` (OUTBOUND) block next to it carried the secret, so the file read as
configured. Nothing else catches it: JWT traffic verifies locally, so the path stays silent until
the first token that needs introspection.

WHAT IT CHECKS (committed artifacts only, no cluster access):
  every `openbank-*/src/main/resources/application.yaml` whose top-level `quarkus.oidc` declares
  `client-id` and does not disable introspection (`token.allow-jwt-introspection: false` AND
  `token.allow-opaque-token-introspection: false`) must supply the secret, either as
  `credentials.secret` / `credentials.client-secret.value` in that block, or as a
  `QUARKUS_OIDC_CREDENTIALS_SECRET` env var in the service's gitops component.

WHAT IT CANNOT CATCH:
  - a secret that is declared but resolves to the local-dev default in the cluster (env unset);
    `oidc-client-secret-wiring` covers env provisioning for the outbound client only;
  - a client-id that does not exist in the realm (introspection then fails with a secret too);
  - inbound blocks with NO client-id (ap2, mcp, product-catalog today), and named tenants.

Ratchet: today's offenders are listed in BASELINE with an issue; a new offender fails, a
baselined entry that becomes compliant is reported (warning) so it can be removed.

Usage: check-oidc-inbound-introspection-secret.py [--enforce] [--self-test] [--root DIR]
"""

from __future__ import annotations

import argparse
import pathlib
import sys
import tempfile

import yaml

ENV_NAME = "QUARKUS_OIDC_CREDENTIALS_SECRET"

# service dir -> issue. Measured 2026-12-01: 70 inbound oidc blocks, 61 compliant, 3 without a
# client-id (out of scope), 6 offenders of which engagement is fixed in the PR adding this gate.
BASELINE = {
    "openbank-campaign-service": "#17780",  # fixed by #17781
    "openbank-copilot-service": "#17800",
    "openbank-customer-edge": "#17800",
    "openbank-incentive-service": "#17800",  # no OIDC_CLIENT_SECRET mounted at all
    "openbank-tax-reporting-service": "#17800",  # inbound client-id names no realm client
}


def _load(path: pathlib.Path):
    try:
        return yaml.safe_load(path.read_text()) or {}
    except yaml.YAMLError:
        return {}


def _has_secret(oidc: dict) -> bool:
    cred = oidc.get("credentials")
    if not isinstance(cred, dict):
        return False
    if cred.get("secret"):
        return True
    cs = cred.get("client-secret")
    return isinstance(cs, dict) and bool(cs.get("value"))


def _introspection_disabled(oidc: dict) -> bool:
    tok = oidc.get("token") if isinstance(oidc.get("token"), dict) else {}
    return tok.get("allow-jwt-introspection") is False and tok.get("allow-opaque-token-introspection") is False


def _env_supplied(root: pathlib.Path, service: str) -> bool:
    comp = root / "openbank-infra" / "gitops" / "components" / service.removeprefix("openbank-")
    if not comp.is_dir():
        return False
    return any(ENV_NAME in p.read_text(errors="ignore") for p in comp.rglob("*.yaml"))


def scan(root: pathlib.Path) -> tuple[int, list[str]]:
    walked, offenders = 0, []
    for app in sorted(root.glob("openbank-*/src/main/resources/application.yaml")):
        oidc = (_load(app).get("quarkus") or {}).get("oidc")
        if not isinstance(oidc, dict):
            continue
        walked += 1
        service = app.parts[len(root.parts)]
        if not oidc.get("client-id") or _introspection_disabled(oidc) or _has_secret(oidc):
            continue
        if _env_supplied(root, service):
            continue
        offenders.append(service)
    return walked, offenders


def run(root: pathlib.Path, enforce: bool, baseline: dict[str, str]) -> int:
    walked, offenders = scan(root)
    print(f"oidc-inbound-introspection-secret: walked {walked} inbound quarkus.oidc blocks")
    print(f"SUBJECTS={walked}")
    new = [s for s in offenders if s not in baseline]
    stale = [s for s in baseline if s not in offenders]
    for s in sorted(set(offenders) & set(baseline)):
        print(f"  baselined ({baseline[s]}): {s}")
    for s in stale:
        print(f"::warning::{s} is baselined but now compliant (or gone) - remove it from BASELINE")
    for s in new:
        print(
            f"::error file={s}/src/main/resources/application.yaml::inbound quarkus.oidc names a client-id "
            f"but no credentials.secret - token introspection will fail with 401 invalid_client"
        )
    if walked == 0:
        print("::error::walked no application.yaml - the probe is broken, not the fleet clean")
        return 1
    return 1 if (new and enforce) else 0


def self_test() -> int:
    ok = True
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)

        def svc(name: str, oidc: dict) -> None:
            p = root / name / "src/main/resources"
            p.mkdir(parents=True)
            (p / "application.yaml").write_text(yaml.safe_dump({"quarkus": {"oidc": oidc}}))

        svc("openbank-bad-service", {"auth-server-url": "x", "client-id": "c"})
        svc("openbank-good-service", {"client-id": "c", "credentials": {"secret": "${S:x}"}})
        svc("openbank-nested-service", {"client-id": "c", "credentials": {"client-secret": {"value": "v"}}})
        svc("openbank-off-service", {"client-id": "c", "token": {"allow-jwt-introspection": False, "allow-opaque-token-introspection": False}})
        svc("openbank-half-off-service", {"client-id": "c", "token": {"allow-jwt-introspection": False}})
        svc("openbank-noclient-service", {"auth-server-url": "x"})
        svc("openbank-env-service", {"client-id": "c"})
        comp = root / "openbank-infra/gitops/components/env-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"env:\n- name: {ENV_NAME}\n")

        _, offenders = scan(root)
        expect = ["openbank-bad-service", "openbank-half-off-service"]
        if offenders != expect:
            print(f"SELF-TEST FAIL: offenders {offenders} != {expect}")
            ok = False
        if run(root, True, {}) != 1:
            print("SELF-TEST FAIL: an unbaselined offender did not fail --enforce")
            ok = False
        if run(root, True, {s: "#0" for s in expect}) != 0:
            print("SELF-TEST FAIL: fully baselined tree did not pass")
            ok = False
        if run(pathlib.Path(d) / "empty", True, {}) != 1:
            print("SELF-TEST FAIL: an empty walk passed")
            ok = False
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
