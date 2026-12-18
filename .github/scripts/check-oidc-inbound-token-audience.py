#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""An inbound `quarkus.oidc` tenant must declare `token.audience`, or it accepts any realm token.

Why this exists
---------------
For a bearer-token (`application-type: service`, the default) tenant Quarkus OIDC verifies the
signature, the issuer and the expiry, and checks `aud` ONLY when `quarkus.oidc[.<tenant>].token.audience`
is set. The tenant's `client-id` is not used as the expected audience. So a service without that key
accepts every validly signed token its realm issues, whoever it was minted for; only the issuer/JWKS
binds the token to the realm, nothing binds it to THIS service (RFC 8707 resource binding).

Measured 2026-12-01 over every application[-profile].y(a)ml: 72 active inbound tenants in 69 services,
2 tenants declared an audience (fetch-broker, and balance-service's `mcp-customer` tenant).

RATCHET, not a mandate to flip every service at once
  Setting `token.audience` is only SAFE where the realm already puts that audience into the tokens
  the service legitimately receives; otherwise every call turns 401. So the fleet starts baselined
  and only the direction is enforced: a NEW inbound tenant must declare an audience, and a baselined
  tenant that gains one (or disappears) must leave BASELINE (stale-baseline fails under --enforce).

WHAT IT CHECKS (committed artifacts only, no cluster access)
  Every `openbank-*/src/main/resources/application[-<profile>].y(a)ml` is parsed and FLATTENED, so the
  nested form, the dotted one-liner and `"%prod":` profile blocks resolve to the same property names.
  Effective config is evaluated for the default profile and every non-dev/test profile. An inbound
  tenant is the default tenant (`quarkus.oidc.`) or a named tenant (`quarkus.oidc.<tenant>.`) that
  sets `auth-server-url` or `public-key`. It is exempt when `tenant-enabled` / `enabled` is literally
  false, or its `application-type` is `web-app` (code flow: Quarkus checks the ID token audience
  against the client-id itself). Otherwise it needs a non-empty `token.audience` (a `${VAR:x}`
  expression counts) or, default tenant only, a real container env entry `QUARKUS_OIDC_TOKEN_AUDIENCE`
  in the service's gitops component.

FAIL-CLOSED BY CONSTRUCTION
  - a YAML file that does not parse is an error, never "no config";
  - a key under `quarkus.oidc` that is not a property path is an UNPARSED error;
  - an empty walk is an error (the probe is broken, not the fleet clean);
  - a baselined tenant that is now compliant or gone is an error under --enforce.

WHAT IT CANNOT CATCH
  - an audience value that the realm never issues (the service then rejects every call): that is a
    runtime/realm fact, see the issue linked from each BASELINE entry;
  - a `${VAR:default}` audience whose deployed value is empty or wrong;
  - an audience supplied through `envFrom` or a config source other than gitops env entries;
  - the realm side (audience mappers) - this gate only reads the consumer.

Usage: check-oidc-inbound-token-audience.py [--enforce] [--self-test] [--root DIR]
"""

from __future__ import annotations

import argparse
import contextlib
import io
import pathlib
import re
import sys
import tempfile

import yaml

ENV_NAME = "QUARKUS_OIDC_TOKEN_AUDIENCE"
IGNORED_PROFILES = {"dev", "test"}
APP_FILE = re.compile(r"^application(?:-([A-Za-z0-9_.-]+))?\.ya?ml$")

# A second segment that only a tenant block carries.
TENANT_MARKERS = {"auth-server-url", "client-id", "tenant-enabled", "application-type", "public-key"}
BASELINE_VALUES = {"realm-aud-exists", "needs-realm-mapper"}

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

# Baselined inbound tenants without `token.audience`. Key: `<service>` (default tenant) or
# `<service>#<tenant>`. Value: whether the realm the tenant trusts ALREADY issues an audience for it
# (`realm-aud-exists`: fixable by setting the key) or not (`needs-realm-mapper`: add an audience
# mapper to the realm first, or every call becomes 401). Tracked by #17835; shrink only.
BASELINE: dict[str, str] = {
    "openbank-account-service": "needs-realm-mapper",
    "openbank-agent-service": "needs-realm-mapper",
    "openbank-aml-service": "needs-realm-mapper",
    "openbank-anacredit-service": "needs-realm-mapper",
    "openbank-analytics-sink": "needs-realm-mapper",
    "openbank-audit-service": "needs-realm-mapper",
    "openbank-authz-policy-auditor": "needs-realm-mapper",
    "openbank-balance-service": "needs-realm-mapper",
    "openbank-billing-service": "needs-realm-mapper",
    "openbank-campaign-service": "needs-realm-mapper",
    "openbank-card-issuance-service": "needs-realm-mapper",
    "openbank-card-processing-service": "needs-realm-mapper",
    "openbank-case-coordinator-agent": "needs-realm-mapper",
    "openbank-clearing-service": "needs-realm-mapper",
    "openbank-clearing-simulator": "needs-realm-mapper",
    "openbank-communication-service": "needs-realm-mapper",
    "openbank-consent-service": "needs-realm-mapper",
    "openbank-context-service": "needs-realm-mapper",
    "openbank-control-liveness-sentinel": "needs-realm-mapper",
    "openbank-copilot-service": "needs-realm-mapper",
    "openbank-delegation-service": "needs-realm-mapper",
    "openbank-devops-agent": "needs-realm-mapper",
    "openbank-dispute-service": "needs-realm-mapper",
    "openbank-docs-truth-agent": "needs-realm-mapper",
    "openbank-document-service": "needs-realm-mapper",
    "openbank-domestic-payment": "needs-realm-mapper",
    "openbank-engagement-service": "needs-realm-mapper",
    "openbank-factoring-service": "needs-realm-mapper",
    "openbank-finops-agent": "needs-realm-mapper",
    "openbank-finrep-service": "needs-realm-mapper",
    "openbank-flaky-test-hunter": "needs-realm-mapper",
    "openbank-fraud-service": "needs-realm-mapper",
    "openbank-fx-service": "needs-realm-mapper",
    "openbank-governance-auditor": "needs-realm-mapper",
    "openbank-incentive-service": "needs-realm-mapper",
    "openbank-interest-service": "needs-realm-mapper",
    "openbank-kyb-service": "needs-realm-mapper",
    "openbank-kyc-service": "needs-realm-mapper",
    "openbank-ledger-service": "needs-realm-mapper",
    "openbank-lending-service": "needs-realm-mapper",
    "openbank-loyalty-service": "needs-realm-mapper",
    "openbank-mcp-service": "needs-realm-mapper",
    "openbank-mcp-service#customers": "realm-aud-exists",
    "openbank-mcp-service#customers-hosted": "realm-aud-exists",
    "openbank-notification-service": "needs-realm-mapper",
    "openbank-onboarding-service": "needs-realm-mapper",
    "openbank-party-service": "needs-realm-mapper",
    "openbank-pension-fund-service": "needs-realm-mapper",
    "openbank-pension-service": "needs-realm-mapper",
    "openbank-pid-service": "needs-realm-mapper",
    "openbank-product-catalog": "needs-realm-mapper",
    "openbank-psd2-service": "needs-realm-mapper",
    "openbank-referral-service": "needs-realm-mapper",
    "openbank-release-steward": "needs-realm-mapper",
    "openbank-risk-engine": "needs-realm-mapper",
    "openbank-sanctions-service": "needs-realm-mapper",
    "openbank-sca-service": "needs-realm-mapper",
    "openbank-sdd-service": "needs-realm-mapper",
    "openbank-security-scanner": "needs-realm-mapper",
    "openbank-sepa-instant": "needs-realm-mapper",
    "openbank-sepa-payment": "needs-realm-mapper",
    "openbank-standing-order-service": "needs-realm-mapper",
    "openbank-statement-service": "needs-realm-mapper",
    "openbank-swift-service": "needs-realm-mapper",
    "openbank-tax-reporting-service": "needs-realm-mapper",
    "openbank-tpp-registry-service": "needs-realm-mapper",
    "openbank-transaction-service": "needs-realm-mapper",
    "openbank-treasury-service": "needs-realm-mapper",
    "openbank-vop-service": "needs-realm-mapper",
    "openbank-wealth-service": "needs-realm-mapper",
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




def _tenants(props: dict[str, object]) -> tuple[dict[str, dict[str, object]], list[str]]:
    """tenant ('' = default) -> its properties with the tenant prefix stripped; plus unparsed keys."""
    tenants: dict[str, dict[str, object]] = {}
    unparsed: list[str] = []
    for key, value in props.items():
        if key == "quarkus.oidc" or (key.startswith("quarkus.oidc") and not key.startswith(("quarkus.oidc.", "quarkus.oidc-"))):
            unparsed.append(key)
            continue
        if not key.startswith("quarkus.oidc."):
            continue
        rest = key[len("quarkus.oidc."):]
        first = rest.split(".", 1)[0]
        second = rest.split(".")[1] if "." in rest else ""
        if first in DEFAULT_TENANT_SEGMENTS and second in TENANT_MARKERS and first != "introspection-credentials":
            # a named tenant called `token`/`health`/`roles`... : reading it as default config would
            # hide its missing audience (fail-open), so refuse to guess
            unparsed.append(f"{key} (tenant named like a default property)")
        elif first in DEFAULT_TENANT_SEGMENTS:
            tenants.setdefault("", {})[rest] = value
        elif "." in rest:
            tenants.setdefault(first, {})[rest.split(".", 1)[1]] = value
        else:
            unparsed.append(key)  # a scalar directly under quarkus.oidc that is not a known property
    return tenants, unparsed


def _truthy(v) -> bool:
    if isinstance(v, (list, tuple)):
        return any(_truthy(x) for x in v)
    return v is not None and str(v).strip() != ""


def _is_inbound(props: dict[str, object], tenant: dict[str, object], global_off: bool) -> bool:
    if global_off or tenant.get("tenant-enabled") is False:
        return False
    if str(tenant.get("application-type", "service")).strip().lower() == "web-app":
        return False
    return _truthy(tenant.get("auth-server-url")) or _truthy(tenant.get("public-key"))


def _env_entries(node, found: list[str]) -> None:
    if isinstance(node, dict):
        env = node.get("env")
        if isinstance(env, list):
            # credit only an entry that actually supplies a value (an empty `value:` sets nothing)
            found.extend(
                str(e.get("name")) for e in env
                if isinstance(e, dict) and (e.get("valueFrom") or str(e.get("value") or "").strip())
            )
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


def _key(service: str, tenant: str) -> str:
    return f"{service}#{tenant}" if tenant else service


def scan(root: pathlib.Path) -> tuple[int, set[str], list[str]]:
    """(services with inbound oidc config, offending tenant keys, errors)."""
    walked, offenders, errors = 0, set(), []
    for res_dir in sorted(root.glob("openbank-*/src/main/resources")):
        service = res_dir.parts[len(root.parts)]
        try:
            profiles = _service_profiles(res_dir)
        except ScanError as e:
            errors.append(str(e))
            continue
        for pf in sorted(res_dir.glob("application*.properties")):
            if "quarkus.oidc" in pf.read_text(errors="replace"):
                errors.append(f"{service}: {pf.name} configures quarkus.oidc - this gate reads YAML only; move it to application.yaml")
        seen = False
        for prof, props in profiles.items():
            tenants, unparsed = _tenants(props)
            for k in unparsed:
                errors.append(f"{service} profile '{prof or 'default'}': unparsed OIDC key '{k}'")
            if tenants:
                seen = True
            global_off = props.get("quarkus.oidc.enabled") is False
            for name, cfg in tenants.items():
                if not _is_inbound(props, cfg, global_off):
                    continue
                if _truthy(cfg.get("token.audience")):
                    continue
                if name == "" and _env_supplied(root, service):
                    continue
                offenders.add(_key(service, name))
        walked += seen
    return walked, offenders, errors


def run(root: pathlib.Path, enforce: bool, baseline: dict[str, str]) -> int:
    walked, offenders, errors = scan(root)
    for k, v in baseline.items():
        if v not in BASELINE_VALUES:
            errors.append(f"BASELINE[{k!r}] = {v!r} is not one of {sorted(BASELINE_VALUES)}")
    print(f"oidc-inbound-token-audience: walked {walked} services with inbound quarkus.oidc config")
    print(f"SUBJECTS={walked}")
    new = sorted(o for o in offenders if o not in baseline)
    stale = sorted(b for b in baseline if b not in offenders)
    print(f"  {len(offenders & set(baseline))} baselined tenant(s) still without token.audience")
    for e in errors:
        print(f"::error::{e}")
    level = "error" if enforce else "warning"
    for s in stale:
        print(f"::{level}::{s} is baselined but now declares token.audience (or is gone) - remove it from BASELINE")
    for s in new:
        svc = s.split("#", 1)[0]
        print(
            f"::{level} file={svc}/src/main/resources/application.yaml::inbound quarkus.oidc tenant "
            f"'{s}' has no token.audience - it accepts ANY token its realm signs. Set "
            f"`token.audience` (and make sure the realm issues that audience), or baseline it with a reason."
        )
    if walked == 0:
        print("::error::walked no inbound oidc config - the probe is broken, not the fleet clean")
        return 1
    if errors:
        return 1
    return 1 if (enforce and (new or stale)) else 0


def self_test() -> int:
    ok = True

    def quiet(*a, **k):  # the expected findings are noise; the verdicts are asserted below
        with contextlib.redirect_stdout(io.StringIO()):
            return run(*a, **k)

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

        U = "auth-server-url: http://k/realms/r\n"
        svc("openbank-bad-service", f"quarkus:\n  oidc:\n    {U}")
        svc("openbank-good-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: openbank-good-service\n")
        svc("openbank-dotted-good-service", f"quarkus.oidc.{U}quarkus.oidc.token.audience: x\n")
        svc("openbank-dotted-bad-service", f"quarkus.oidc.{U}")
        svc("openbank-expr-good-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: ${{AUD:me}}\n")
        svc("openbank-blank-aud-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: ''\n")
        svc("openbank-list-aud-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: [a, b]\n")
        svc("openbank-disabled-service", f"quarkus:\n  oidc:\n    {U}    tenant-enabled: false\n")
        svc("openbank-ext-off-service", f"quarkus:\n  oidc:\n    {U}    enabled: false\n")
        svc("openbank-webapp-service", f"quarkus:\n  oidc:\n    {U}    application-type: web-app\n")
        svc("openbank-hybrid-service", f"quarkus:\n  oidc:\n    {U}    application-type: hybrid\n")
        svc("openbank-dev-only-service", f"quarkus:\n  http:\n    port: 1\n\"%dev\":\n  quarkus:\n    oidc:\n      {U}")
        svc("openbank-test-only-service", f"quarkus:\n  http:\n    port: 1\n\"%test\":\n  quarkus:\n    oidc:\n      {U}")
        svc("openbank-prod-only-service", f"quarkus:\n  http:\n    port: 1\n\"%prod\":\n  quarkus:\n    oidc:\n      {U}")
        svc("openbank-profile-file-service", "quarkus:\n  http:\n    port: 1\n")
        svc("openbank-profile-file-service", f"quarkus:\n  oidc:\n    {U}", "application-prod.yml")
        svc("openbank-noauth-service", "quarkus:\n  oidc:\n    roles:\n      role-claim-path: x\n")
        svc("openbank-tenant-bad-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: a\n    customers:\n      {U}")
        svc("openbank-tenant-good-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: a\n    customers:\n      {U}      token:\n        audience: b\n")
        svc("openbank-pubkey-service", "quarkus:\n  oidc:\n    public-key: abc\n")
        svc("openbank-env-service", f"quarkus:\n  oidc:\n    {U}")
        comp = root / "openbank-infra/gitops/components/env-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"spec:\n  containers:\n  - env:\n    - name: {ENV_NAME}\n      value: openbank-env-service\n")
        svc("openbank-tenantlike-token-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: a\n    health:\n      {U}")
        svc("openbank-props-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: a\n")
        (root / "openbank-props-service/src/main/resources/application.properties").write_text("quarkus.oidc.auth-server-url=x\n")
        svc("openbank-emptyenv-service", f"quarkus:\n  oidc:\n    {U}")
        comp = root / "openbank-infra/gitops/components/emptyenv-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"spec:\n  containers:\n  - env:\n    - name: {ENV_NAME}\n      value: ''\n")
        svc("openbank-fromenv-service", f"quarkus:\n  oidc:\n    {U}")
        comp = root / "openbank-infra/gitops/components/fromenv-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"spec:\n  containers:\n  - env:\n    - name: {ENV_NAME}\n      valueFrom: {{configMapKeyRef: {{name: a, key: b}}}}\n")
        svc("openbank-comment-service", f"quarkus:\n  oidc:\n    {U}")
        comp = root / "openbank-infra/gitops/components/comment-service"
        comp.mkdir(parents=True)
        (comp / "deploy.yaml").write_text(f"# {ENV_NAME} would go here\nspec: {{}}\n")

        walked, offenders, errors = scan(root)
        expect = {
            "openbank-bad-service", "openbank-dotted-bad-service", "openbank-blank-aud-service",
            "openbank-hybrid-service", "openbank-prod-only-service", "openbank-profile-file-service",
            "openbank-tenant-bad-service#customers", "openbank-pubkey-service", "openbank-comment-service",
            "openbank-emptyenv-service",
        }
        check(offenders == expect, f"offenders {sorted(offenders)} != {sorted(expect)}")
        want_err = {"openbank-tenantlike-token-service", "openbank-props-service"}
        got_err = {e.split(" ", 1)[0].rstrip(":") for e in errors}
        check(got_err == want_err, f"errors {errors} do not name exactly {sorted(want_err)}")
        check(quiet(root, True, {k: "needs-realm-mapper" for k in expect}) == 1, "tenant-like tenant / properties oidc did not error")
        check(quiet(root, False, {"a": "bogus"}) == 1, "an invalid BASELINE value did not error")
        import shutil
        for n in want_err:  # error fixtures served their purpose; the rest of the tree must be clean
            shutil.rmtree(root / n)
        base = {k: "needs-realm-mapper" for k in expect}
        check(quiet(root, True, {}) == 1, "unbaselined offenders did not fail --enforce")
        check(quiet(root, True, base) == 0, "a fully baselined tree did not pass")
        check(quiet(root, False, {}) == 0, "advisory mode must not fail on a new offender")
        check(quiet(root, True, {**base, "openbank-good-service": "needs-realm-mapper"}) == 1, "a stale baseline entry (now compliant) did not fail")
        check(quiet(root, True, {**base, "openbank-gone-service": "needs-realm-mapper"}) == 1, "a stale baseline entry (gone) did not fail")
        base2 = dict(base)
        del base2["openbank-bad-service"]
        check(quiet(root, True, base2) == 1, "a NEW offender next to baselined ones did not fail")

        # e2e: a new service dropping the audience on a clean tree is caught; adding it fixes it.
        svc("openbank-new-service", f"quarkus:\n  oidc:\n    {U}")
        check(quiet(root, True, base) == 1, "a newly added tenant without audience did not fail")
        svc("openbank-new-service", f"quarkus:\n  oidc:\n    {U}    token:\n      audience: openbank-new-service\n")
        check(quiet(root, True, base) == 0, "adding the audience did not clear the finding")

        svc("openbank-broken-service", "quarkus:\n  oidc: [\n")
        check(quiet(root, False, base) == 1, "an unparseable YAML did not fail")
        (root / "openbank-broken-service/src/main/resources/application.yaml").write_text("quarkus:\n  oidc: true\n")
        check(quiet(root, False, base) == 1, "an unparsed oidc shape did not fail")

        check(quiet(root / "empty", True, {}) == 1, "an empty walk passed")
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
