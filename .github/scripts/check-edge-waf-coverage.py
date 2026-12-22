#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every HTTPS listener on the shared edge has a WAF policy or a written reason not to.

Until 2026-12 one of sixteen public hosts had a WAF and nothing said so: a listener without a
policy looks exactly like one that was considered and exempted. This compares the listeners in
envoy-gateway/gateway.yaml with the targets and the exemption annotation in waf-baseline.yaml.
A policy on a route replaces the baseline there, so those are read too: an exemption that names a
policy needs that policy to exist, be applied, cover every route of the listener and run in the
stated mode. The baseline itself must stay detection-only, because it reaches every host at once.
Every route on an inspected listener also needs a per-client rate limit, because the caps bound the
cost of one request and not their number.
Whether the policies WORK is a different question, answered by openbank-infra/tests/edge-waf.

Usage:
    check-edge-waf-coverage.py [--root DIR]
    check-edge-waf-coverage.py --selftest
"""
from __future__ import annotations

import argparse
import re
import shutil
import sys
import tempfile
from pathlib import Path

import gatelib

REPO = Path(__file__).resolve().parents[2]
COMPONENTS = "openbank-infra/gitops/components"
EDGE = COMPONENTS + "/envoy-gateway"
EXEMPT = "open-bank.tech/waf-exempt-listeners"


def docs(path: Path) -> list[dict]:
    return [d for d in gatelib.loads_all(path.read_text(encoding="utf-8"), pure_python=True) if d]


def inputs(root: Path) -> list[Path]:
    """The edge folder plus every manifest that declares a route or an extension policy."""
    out = [root / EDGE / f for f in ("gateway.yaml", "waf-baseline.yaml", "kustomization.yaml")]
    for p in sorted((root / COMPONENTS).rglob("*.yaml")):
        if p not in out and re.search(r"^kind: (HTTPRoute|GRPCRoute|EnvoyExtensionPolicy|BackendTrafficPolicy)\s*$", p.read_text(encoding="utf-8"), re.M):
            out += [p] + [k for k in [p.parent / "kustomization.yaml"] if k.exists() and k not in out]
    return out


def seclang(policy: dict) -> str:
    """The directives of the policy's Coraza modules as Coraza reads them: one text, line by line."""
    return "\n".join(d for m in policy["spec"].get("dynamicModule") or [] if m.get("filterName") == "coraza-waf"
                     for d in m["config"]["directives"])


def modes(policy: dict) -> list[str]:
    """SecRuleEngine values; empty without Coraza. Directive names are case-insensitive there."""
    return re.findall(r"""^\s*SecRuleEngine\s+["']?([^\s"']+)""", seclang(policy), re.I | re.M)


def applied(path: Path) -> bool:
    k = path.parent / "kustomization.yaml"
    return not k.exists() or path.name in (docs(k)[0].get("resources") or [])


def route_targets(policy: dict) -> set[str]:
    """Whole routes the policy covers; a target with a sectionName covers one rule only."""
    refs = policy["spec"].get("targetRefs") or [r for r in [policy["spec"].get("targetRef")] if r]
    return {f"{policy['metadata']['namespace']}/{t['name']}" for t in refs
            if t["kind"] in ("HTTPRoute", "GRPCRoute") and not t.get("sectionName")}


def per_client(policy: dict) -> bool:
    """A rule that counts each client address apart and matches every IPv4 client."""
    rules = ((policy["spec"].get("rateLimit") or {}).get("local") or {}).get("rules") or []
    return any(set(c) == {"sourceCIDR"} and c["sourceCIDR"].get("type") == "Distinct" and c["sourceCIDR"]["value"] == "0.0.0.0/0"
               and not c["sourceCIDR"].get("invert") for r in rules for c in r.get("clientSelectors") or []
               if len(r["clientSelectors"]) == 1)


def scan_routes(root: Path, gateway: dict, exempt: dict[str, str], targets: set[str]) -> list[str]:
    bad, policies, routes, limited = [], {}, {}, set()
    for p in inputs(root):
        if p.name == "kustomization.yaml" or p == root / EDGE / "gateway.yaml":
            continue
        for d in docs(p)[1 if p == root / EDGE / "waf-baseline.yaml" else 0:]:  # its first document is the baseline
            key = f"{d['metadata'].get('namespace')}/{d['metadata']['name']}"
            if d["kind"] == "EnvoyExtensionPolicy":
                policies[key] = (d, p)
            elif d["kind"] == "BackendTrafficPolicy" and per_client(d) and applied(p):
                limited |= route_targets(d)
            elif d["kind"] in ("HTTPRoute", "GRPCRoute"):
                for r in d["spec"].get("parentRefs") or []:
                    if r["name"] != gateway["metadata"]["name"]:
                        continue
                    if not r.get("sectionName"):
                        bad.append(f"route {key} attaches to the edge without a sectionName, so it can serve an exempt listener unseen")
                    routes.setdefault(r.get("sectionName"), set()).add(key)
    for key, (d, p) in sorted(policies.items()):
        if modes(d) not in (["On"], ["DetectionOnly"]):
            bad.append(f"policy {key} replaces the WAF baseline on its target, and its SecRuleEngine is {modes(d)}; it must be On or DetectionOnly, once")
        if any(t["kind"] == "Gateway" for t in d["spec"].get("targetRefs") or [d["spec"].get("targetRef") or {"kind": ""}]):
            bad.append(f"policy {key} targets a Gateway; only the baseline may, so attach it to a route")
        if not applied(p):
            bad.append(f"policy {key} is not in its kustomization.yaml, so it is never applied")
    for listener, reason in sorted(exempt.items()):
        m = re.match(r"(blocking|detection) policy (\S+/\S+)", reason)
        if not m:
            continue
        if m[2] not in policies:
            bad.append(f"exemption of {listener} names policy {m[2]}, which does not exist")
            continue
        d = policies[m[2]][0]
        want = "On" if m[1] == "blocking" else "DetectionOnly"
        if modes(d) != [want]:
            bad.append(f"exemption of {listener} calls {m[2]} a {m[1]} policy, but its SecRuleEngine is {modes(d)}")
        targets = targets | {listener}
        for r in sorted(routes.get(listener, set()) - route_targets(d)):
            bad.append(f"route {r} on exempt listener {listener} is not covered by {m[2]}")
    for listener in sorted(targets):
        for r in sorted(routes.get(listener, set()) - limited):
            bad.append(f"route {r} on inspected listener {listener} has no per-client rate limit in a BackendTrafficPolicy")
    return bad


def scan(root: Path) -> tuple[list[str], int]:
    edge = root / EDGE
    gateway = [d for d in docs(edge / "gateway.yaml") if d["kind"] == "Gateway"][0]
    listeners = {x["name"] for x in gateway["spec"]["listeners"] if x["protocol"] == "HTTPS"}
    policy = docs(edge / "waf-baseline.yaml")[0]
    targets = {t.get("sectionName", "") for t in policy["spec"]["targetRefs"]
               if t["kind"] == "Gateway" and t["name"] == gateway["metadata"]["name"]}
    exempt, bad = {}, []
    for line in (policy["metadata"].get("annotations") or {}).get(EXEMPT, "").splitlines():
        name, _, reason = line.partition(":")
        exempt[name.strip()] = reason.strip()
    for n in sorted(listeners - targets - exempt.keys()):
        bad.append(f"listener {n} has no WAF policy: add it to targetRefs in waf-baseline.yaml, or to {EXEMPT} with a reason")
    for n in sorted((targets | exempt.keys()) - listeners):
        bad.append(f"waf-baseline.yaml names listener {n!r}, which gateway.yaml does not declare")
    for n in sorted(targets & exempt.keys()):
        bad.append(f"listener {n} is both targeted and exempt")
    bad += [f"exemption of {n} has no reason" for n, r in sorted(exempt.items()) if len(r) < 20]
    if modes(policy) != ["DetectionOnly"]:
        bad.append(f"waf-baseline.yaml sets SecRuleEngine to {modes(policy)}; it must be DetectionOnly, once. Block per host (ADR-0412)")
    if re.search(r"ctl:\s*ruleEngine\s*=\s*On\b", seclang(policy), re.I):
        bad.append("waf-baseline.yaml has a rule that sets ctl:ruleEngine=On, which would make it block")
    bad += scan_routes(root, gateway, exempt, targets)
    if "waf-baseline.yaml" not in docs(edge / "kustomization.yaml")[0]["resources"]:
        bad.append("waf-baseline.yaml is not in kustomization.yaml, so it is never applied")
    return bad, len(listeners)


ROGUE = """apiVersion: gateway.envoyproxy.io/v1alpha1
kind: EnvoyExtensionPolicy
metadata: {{name: rogue, namespace: x}}
spec:
  targetRefs: [{{kind: {kind}, name: edge}}]
  dynamicModule: [{{name: composer, filterName: coraza-waf, config: {{directives: [SecRuleEngine {mode}]}}}}]
"""


def selftest() -> int:
    if scan(REPO)[0]:
        print("SELFTEST FAIL: the committed tree is not clean, so a negative control proves nothing")
        return 1
    e, dp = "envoy-gateway/", "developer-portal/"
    cases = [
        ("new listener", e + "gateway.yaml", "- name: https-api\n", "- name: https-new\n", "https-new has no WAF policy"),
        ("dropped exemption", e + "waf-baseline.yaml", "      https-glitchtip:", "      # gone:", "https-glitchtip has no WAF policy"),
        ("empty reason", e + "waf-baseline.yaml", "https-glitchtip: machine", "https-glitchtip:\n      # machine", "has no reason"),
        ("engine off", e + "waf-baseline.yaml", "SecRuleEngine DetectionOnly", "SecRuleEngine Off", "must be DetectionOnly"),
        ("baseline blocks", e + "waf-baseline.yaml", "SecRuleEngine DetectionOnly", "SecRuleEngine On", "must be DetectionOnly"),
        ("lower-case directive", e + "waf-baseline.yaml", "- SecRuleEngine DetectionOnly", "- secruleengine On", "must be DetectionOnly"),
        ("second engine line", e + "waf-baseline.yaml", "- SecRequestBodyAccess Off", '- "SecRequestBodyAccess Off\\n  SecRuleEngine On"', "must be DetectionOnly"),
        ("rule turns the engine on", e + "waf-baseline.yaml", "ctl:ruleEngine=Off", "ctl:ruleEngine=On", "would make it block"),
        ("not applied", e + "kustomization.yaml", "  - waf-baseline.yaml\n", "", "never applied"),
        ("route policy gone", dp + "waf-extension.yaml", None, None, "which does not exist"),
        ("route policy off", dp + "waf-extension.yaml", "SecRuleEngine On", "SecRuleEngine Off", "replaces the WAF baseline"),
        ("route policy only detects", dp + "waf-extension.yaml", "SecRuleEngine On", "SecRuleEngine DetectionOnly", "calls developer-portal/developer-portal-waf a blocking"),
        ("route policy without a WAF", dp + "waf-extension.yaml", "filterName: coraza-waf", "filterName: other", "replaces the WAF baseline"),
        ("policy covers one rule only", dp + "waf-extension.yaml", "kind: HTTPRoute\n      name: ", "kind: HTTPRoute\n      sectionName: a\n      name: ", "is not covered by"),
        ("route without sectionName", dp + "httproute.yaml", "sectionName: https-developer-portal", "port: 443", "without a sectionName"),
        ("second document", e + "waf-baseline.yaml", None, "\n---\n" + ROGUE.format(kind="HTTPRoute", mode="Off"), "replaces the WAF baseline"),
        ("second Gateway policy", dp + "waf-extension.yaml", None, "\n---\n" + ROGUE.format(kind="Gateway", mode="On"), "targets a Gateway"),
        ("limit removed", "keycloak/httproute.yaml", "  rateLimit:", "  notRateLimit:", "iam/keycloak on inspected listener https-keycloak has no per-client"),
        ("limit shared by all clients", "keycloak/httproute.yaml", "type: Distinct", "type: Exact", "iam/keycloak on inspected listener https-keycloak has no per-client"),
        ("uncovered route", dp + "waf-extension.yaml", "kind: HTTPRoute\n      name: ", "kind: HTTPRoute\n      name: x", "is not covered by"),
    ]
    files = [p.relative_to(REPO) for p in inputs(REPO)]
    failed = 0
    for name, file, old, new, want in cases:
        with tempfile.TemporaryDirectory() as tmp:
            for f in files:
                (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(REPO / f, Path(tmp) / f)
            p = Path(tmp) / COMPONENTS / file
            text = p.read_text(encoding="utf-8")
            if old is None and new is None:
                p.unlink()
            elif old is None:
                p.write_text(text + new, encoding="utf-8")
            elif old not in text:
                print(f"SELFTEST FAIL: {name}: fixture text is gone from {file}")
                failed += 1
                continue
            else:
                p.write_text(text.replace(old, new, 1), encoding="utf-8")
            if not any(want in b for b in scan(Path(tmp))[0]):
                print(f"SELFTEST FAIL: {name} was not reported")
                failed += 1
    print(f"selftest: {len(cases) - failed}/{len(cases)} negative cases reported")
    return 1 if failed else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", type=Path, default=REPO)
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    bad, n = scan(a.root)
    for b in bad:
        print(f"::error file={EDGE}/waf-baseline.yaml::{b}")
    print(f"SUBJECTS={n}  # HTTPS listeners on the edge Gateway")
    print(f"edge-waf-coverage: {n} HTTPS listeners, {len(bad)} problems")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
