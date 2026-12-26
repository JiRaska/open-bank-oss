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
cost of one request and not their number. Envoy Gateway does not apply rate limits to a route rule
that the proxy answers itself (no backend), so those are listed and not failed.
Whether the policies WORK is a different question, answered by openbank-infra/tests/edge-waf.

Usage:
    check-edge-waf-coverage.py [--root DIR]
    check-edge-waf-coverage.py --selftest
"""
from __future__ import annotations

import argparse
import copy
import json
import os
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
MAX_PER_SECOND = 300  # the highest limit a measured client needed; a larger one bounds nothing useful
WATCHED_KINDS = {"HTTPRoute", "GRPCRoute", "EnvoyExtensionPolicy", "BackendTrafficPolicy", "ClientTrafficPolicy", "EnvoyPatchPolicy",
                 "Gateway", "ListenerSet", "XListenerSet"}
CLIENT_ADDRESS = {"clientIPDetection", "proxyProtocol", "enableProxyProtocol"}
KUSTOMIZATION_NAMES = ("kustomization.yaml", "kustomization.yml", "Kustomization")
UNSET_NAMESPACE = "<destination namespace>"  # Argo CD fills it in; a route and its policy then still match each other
# Fields this check applies by reading the listed files. Anything else can change the
# rendered route or policy, and kubectl is not on the gate runner, so those fail closed.
FOLLOWED_KUSTOMIZATION_FIELDS = {"apiVersion", "kind", "resources", "components", "namespace"}
# These cannot add a route or a policy, so they matter only where a build contains one.
# Patches are not here: a patch can turn any object into a route.
HARMLESS_WITHOUT_ROUTES = {"metadata", "configMapGenerator", "secretGenerator", "generatorOptions", "images", "replicas",
                           "labels", "commonLabels", "commonAnnotations", "namePrefix", "nameSuffix"}


def docs(path: Path) -> list[dict]:
    """The objects of a manifest; `List` and `HTTPRouteList` wrappers are opened as kubectl opens them."""
    text = path.read_text(encoding="utf-8")
    try:
        # A kustomize resource can be JSON under any name, and JSON is not always YAML.
        found = [json.loads(text)] if path.suffix == ".json" or text.lstrip().startswith(("{", "[")) else list(gatelib.loads_all(text, pure_python=True))
    except Exception as e:
        raise SystemExit(f"::error file={path}::cannot be parsed, so its routes and policies cannot be checked: {e}") from e
    out = []
    while found:
        d = found.pop(0)
        kind = str(d.get("kind") or "") if isinstance(d, dict) else ""
        if isinstance(d, list):
            found = d + found
        elif kind.endswith("List") and isinstance(d.get("items"), list):
            found = [{"kind": kind[:-4], **i} for i in d["items"]] + found
        elif d:
            out.append(d)
    return out


def watched(path: Path) -> bool:
    """True when the manifest declares a route or a policy, also when an escape such as `HTTP\\u0052oute` hides the name."""
    text = path.read_text(encoding="utf-8")
    if "\\" not in text and not any(k in text for k in WATCHED_KINDS):
        return False
    return any(isinstance(d, dict) and d.get("kind") in WATCHED_KINDS for d in docs(path))


def kustomization_in(directory: Path) -> Path | None:
    """The kustomization kustomize would build in this directory, whatever name it uses."""
    found = [directory / name for name in KUSTOMIZATION_NAMES if (directory / name).is_file()]
    return found[0] if len(found) == 1 else None


def kustomization_spec(path: Path) -> dict:
    """The fields of a kustomization; an empty file has none."""
    return (docs(path) or [{}])[0]


def kustomizations(root: Path) -> list[Path]:
    found = []
    for directory in [root / COMPONENTS, *(p for p in (root / COMPONENTS).rglob("*") if p.is_dir())]:
        kustomization = kustomization_in(directory)
        if kustomization is not None:
            found.append(kustomization)
    return sorted(found)


_REACHED: dict[Path, tuple[list[Path], list[Path], dict[Path, set[str | None]]]] = {}


def reached(root: Path) -> tuple[list[Path], list[Path], dict[Path, set[str | None]]]:
    """Kustomizations kustomize builds from components, the files they apply, and namespace rewrites."""
    key = root.resolve()
    if key not in _REACHED:
        _REACHED[key] = _reached(root)
    return _REACHED[key]


def _reached(root: Path) -> tuple[list[Path], list[Path], dict[Path, set[str | None]]]:
    files: list[Path] = []
    kustomization_files: list[Path] = []
    namespaces: dict[Path, set[str | None]] = {}
    seen: set[tuple[Path, str | None]] = set()
    # Each component kustomization is an entry point, because Argo can build that directory.
    # A parent namespace still has to be applied when the same kustomization is listed by a parent.
    pending = [(k, None) for k in kustomizations(root)]
    base_root = root.resolve()
    while pending:
        kustomization, inherited = pending.pop()
        visit = (kustomization, inherited)
        if visit in seen or not kustomization.is_file():
            continue
        seen.add(visit)
        if kustomization not in kustomization_files:
            kustomization_files.append(kustomization)
        spec = kustomization_spec(kustomization)
        # A parent namespace overrides the namespace written on a nested kustomization.
        namespace = inherited if inherited is not None else spec.get("namespace")
        items = [item for item in list(spec.get("resources") or []) + list(spec.get("components") or []) if isinstance(item, str)]
        for item in items:
            if "://" in item or item.startswith(("github.com/", "git@")):
                raise SystemExit(f"::error file={kustomization}::lists remote resource {item}, which this check cannot read")
            target = Path(os.path.normpath(kustomization.parent / item))  # one path per file, also for ../
            try:
                target.resolve().relative_to(base_root)
            except ValueError as e:
                raise SystemExit(f"::error file={kustomization}::lists {item}, which is outside the tree") from e
            if target.is_dir():
                nested = kustomization_in(target)
                if nested is not None:
                    pending.append((nested, namespace))
                continue
            if not target.is_file():
                continue  # kustomize does not apply a missing resource
            if target not in files:
                files.append(target)
            namespaces.setdefault(target, set()).add(namespace)
    return kustomization_files, files, namespaces


def routed(root: Path) -> set[Path]:
    """Kustomizations of every build that contains a route or a policy, whichever of them lists it."""
    children: dict[Path, set[Path]] = {}
    direct = set()
    for k in reached(root)[0]:
        spec = kustomization_spec(k)
        children[k] = set()
        for item in list(spec.get("resources") or []) + list(spec.get("components") or []):
            target = Path(os.path.normpath(k.parent / str(item)))
            if target.is_dir() and (nested := kustomization_in(target)):
                children[k].add(nested)
            elif target.is_file() and watched(target):
                direct.add(k)
    out = set()
    for k in children:
        build, pending = set(), [k]
        while pending:
            n = pending.pop()
            if n not in build:
                build.add(n)
                pending += children.get(n, ())
        if build & direct:
            out |= build
    return out


def unsupported_kustomizations(root: Path) -> list[str]:
    """Transformers this check cannot apply. A patch can move a route onto an inspected listener."""
    bad, relevant = [], routed(root)
    for kustomization in reached(root)[0]:
        allowed = FOLLOWED_KUSTOMIZATION_FIELDS | (set() if kustomization in relevant else HARMLESS_WITHOUT_ROUTES)
        extra = sorted(set(kustomization_spec(kustomization)) - allowed)
        if extra:
            bad.append(f"{kustomization.relative_to(root)} uses {', '.join(extra)}, which this check cannot follow")
    return bad


def listed(root: Path) -> list[Path]:
    """Files kustomize applies. A listed resource is applied whatever its suffix."""
    return reached(root)[1]


def applied_docs(root: Path, path: Path) -> list[dict]:
    """Manifest objects as kustomize applies them, including every namespace rewrite that reaches the file."""
    found = docs(path)
    namespaces = reached(root)[2].get(path) or {None}
    out = []
    for namespace in sorted(namespaces, key=str):
        for doc in found:
            applied = copy.deepcopy(doc)
            if isinstance(applied.get("metadata"), dict):
                applied["metadata"].setdefault("namespace", UNSET_NAMESPACE)
            if namespace and isinstance(applied.get("metadata"), dict):
                applied["metadata"]["namespace"] = namespace
            if applied not in out:  # a parent and its child can apply the same object
                out.append(applied)
    return out


def fixture_files(root: Path) -> list[Path]:
    """Every file the check reads, so a self-test copy can follow the same kustomizations."""
    files = list(inputs(root))
    for kustomization in reached(root)[0]:
        if kustomization not in files:
            files.append(kustomization)
    for path in listed(root):
        if path not in files:
            files.append(path)
    return files


def inputs(root: Path) -> list[Path]:
    """The edge folder plus every manifest that declares a route or an extension policy."""
    out = [root / EDGE / f for f in ("gateway.yaml", "waf-baseline.yaml", "kustomization.yaml")]
    candidates = [p for p in sorted((root / COMPONENTS).rglob("*"))
                  if p.is_file() and p.suffix in (".yaml", ".yml", ".json")]
    for p in listed(root):
        if p not in candidates:
            candidates.append(p)
    for p in candidates:
        if p in out or p.name in KUSTOMIZATION_NAMES or not watched(p):
            continue
        sibling = kustomization_in(p.parent)
        out += [p] + ([sibling] if sibling is not None and sibling not in out else [])
    return out


def seclang(policy: dict) -> str:
    """The directives of the policy's Coraza modules as Coraza reads them: one text, line by line."""
    return "\n".join(d for m in policy["spec"].get("dynamicModule") or [] if m.get("filterName") == "coraza-waf"
                     for d in m["config"]["directives"])


def modes(policy: dict) -> list[str]:
    """SecRuleEngine values; empty without Coraza. Directive names are case-insensitive there."""
    return re.findall(r"""^\s*SecRuleEngine\s+["']?([^\s"']+)""", seclang(policy), re.I | re.M)


def applied(path: Path) -> bool:
    k = kustomization_in(path.parent)
    return k is None or path.name in (kustomization_spec(k).get("resources") or [])


def route_targets(policy: dict) -> set[str]:
    """Whole routes the policy covers; a target with a sectionName covers one rule only."""
    refs = policy["spec"].get("targetRefs") or [r for r in [policy["spec"].get("targetRef")] if r]
    return {f"{policy['metadata']['namespace']}/{t['name']}" for t in refs
            if t["kind"] in ("HTTPRoute", "GRPCRoute") and not t.get("sectionName")}


def per_client(policy: dict) -> bool:
    """A rule that counts each client address apart, matches every IPv4 client and refuses the excess."""
    rules = ((policy["spec"].get("rateLimit") or {}).get("local") or {}).get("rules") or []
    for r in rules:
        sel, limit = r.get("clientSelectors") or [], r["limit"]
        if len(sel) != 1 or set(sel[0]) != {"sourceCIDR"} or r.get("shadowMode"):
            continue
        cidr = sel[0]["sourceCIDR"]
        if (cidr.get("type"), cidr["value"], bool(cidr.get("invert"))) == ("Distinct", "0.0.0.0/0", False) \
                and limit["unit"] == "Second" and limit["requests"] <= MAX_PER_SECOND:
            return True
    return False


def answered_by_proxy(root: Path, targets: set[str]) -> list[str]:
    """Route rules on inspected listeners that have no backend and so cannot be rate limited."""
    out = []
    for p in inputs(root):
        for d in applied_docs(root, p) if p.name not in KUSTOMIZATION_NAMES else []:
            if d.get("kind") == "HTTPRoute" and targets & {r.get("sectionName") for r in d["spec"].get("parentRefs") or []}:
                out += [f"{d['metadata']['namespace']}/{d['metadata']['name']} rule {i}"
                        for i, r in enumerate(d["spec"]["rules"]) if not r.get("backendRefs")]
    return out


def scan_routes(root: Path, gateway: dict, exempt: dict[str, str], targets: set[str]) -> list[str]:
    bad, policies, routes, limited, traffic, proxied = [], {}, {}, set(), {}, set()
    for p in inputs(root):
        if p.name in KUSTOMIZATION_NAMES:
            continue
        for d in applied_docs(root, p)[1 if p == root / EDGE / "waf-baseline.yaml" else 0:]:  # its first document is the baseline
            if d.get("kind") not in WATCHED_KINDS:
                continue
            key = f"{d['metadata'].get('namespace')}/{d['metadata']['name']}"
            if d["spec"].get("targetSelectors"):
                bad.append(f"policy {key} uses targetSelectors, which this check cannot follow; name its routes in targetRefs")
            if d["kind"] == "EnvoyExtensionPolicy":
                policies[key] = (d, p)
            elif d["kind"] == "BackendTrafficPolicy":
                if per_client(d) and applied(p):
                    limited |= route_targets(d)
                for t in d["spec"].get("targetRefs") or [d["spec"].get("targetRef") or {"name": ""}]:
                    traffic.setdefault(f"{d['metadata']['namespace']}/{t['name']}", []).append(key)
            elif d["kind"] in ("HTTPRoute", "GRPCRoute"):
                if not any(r.get("backendRefs") for r in d["spec"].get("rules") or []):
                    proxied.add(key)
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
        for r in sorted(routes.get(listener, set())):
            if len(traffic.get(r, [])) > 1:
                bad.append(f"route {r} has more than one BackendTrafficPolicy ({', '.join(traffic[r])}); one can switch off the other's rate limit")
        for r in sorted(routes.get(listener, set()) - limited - proxied):
            bad.append(f"route {r} on inspected listener {listener} has no per-client rate limit of at most {MAX_PER_SECOND}/s in a BackendTrafficPolicy")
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
    bad += unsupported_kustomizations(root)
    bad += scan_routes(root, gateway, exempt, targets)
    for p in inputs(root):
        for d in applied_docs(root, p) if p.name not in KUSTOMIZATION_NAMES else []:
            if d.get("kind") == "ClientTrafficPolicy":
                bad += [f"client policy {d['metadata']['name']} sets {f}; the per-client limits count the TCP peer, so leave it out"
                        for f in sorted(CLIENT_ADDRESS & d["spec"].keys())]
            if d.get("kind") in ("ListenerSet", "XListenerSet") or d.get("kind") == "Gateway" and d != gateway:
                bad.append(f"{d['kind']} {d['metadata']['name']} adds listeners outside the edge Gateway in gateway.yaml, where this check does not see them")
            if d.get("kind") == "EnvoyPatchPolicy":
                bad.append(f"patch policy {d['metadata']['name']} rewrites the proxy config, which this check cannot follow")
    edge_kustomization = kustomization_in(edge)
    if edge_kustomization is None or "waf-baseline.yaml" not in (kustomization_spec(edge_kustomization).get("resources") or []):
        bad.append("waf-baseline.yaml is not in kustomization.yaml, so it is never applied")
    return bad, len(listeners)


ROGUE = """apiVersion: gateway.envoyproxy.io/v1alpha1
kind: EnvoyExtensionPolicy
metadata: {{name: rogue, namespace: x}}
spec:
  targetRefs: [{{kind: {kind}, name: edge}}]
  dynamicModule: [{{name: composer, filterName: coraza-waf, config: {{directives: [SecRuleEngine {mode}]}}}}]
"""


ROGUE_LIMIT = """apiVersion: gateway.envoyproxy.io/v1alpha1
kind: BackendTrafficPolicy
metadata: {name: rogue, namespace: iam}
spec: {targetRefs: [{kind: HTTPRoute, name: keycloak, sectionName: rule-0}]}
"""


ROGUE_ROUTE = """kind: HTTPRoute
metadata: {name: rogue, namespace: iam}
spec: {parentRefs: [{name: edge, sectionName: https-keycloak}], rules: [{backendRefs: [{name: x}]}]}
"""


ROGUE_CLIENT = """kind: ClientTrafficPolicy
metadata: {name: rogue, namespace: envoy-gateway-system}
spec: {clientIPDetection: {}}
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
        ("limit too high", "keycloak/httproute.yaml", "requests: 100", "requests: 1000000", "https-keycloak has no per-client"),
        ("limit in shadow mode", "keycloak/httproute.yaml", "        - clientSelectors:", "        - shadowMode: true\n          clientSelectors:", "https-keycloak has no per-client"),
        ("second traffic policy", "keycloak/httproute.yaml", None, "\n---\n" + ROGUE_LIMIT, "more than one BackendTrafficPolicy"),
        ("quoted second traffic policy", "keycloak/httproute.yaml", None, "\n---\n" + ROGUE_LIMIT.replace("kind: BackendTrafficPolicy", 'kind: "BackendTrafficPolicy"'), "more than one BackendTrafficPolicy"),
        ("quoted route kind without a limit", "keycloak/httproute.yaml", ["kind: HTTPRoute\nmetadata:\n  name: keycloak\n", "  rateLimit:"], ['kind: "HTTPRoute"\nmetadata:\n  name: keycloak\n', "  notRateLimit:"], "iam/keycloak on inspected listener https-keycloak has no per-client"),
        *[(f"unlimited route in a new file: {n}", "keycloak/extra" + ext, None, text, "iam/rogue on inspected listener https-keycloak has no per-client")
          for n, ext, text in (("quoted kind", ".yaml", ROGUE_ROUTE.replace("HTTPRoute", '"HTTPRoute"')),
                               ("List", ".yaml", "kind: List\nitems:\n- " + ROGUE_ROUTE.replace("\n", "\n  ")),
                               ("typed list", ".yaml", "kind: HTTPRouteList\nitems:\n- " + ROGUE_ROUTE.replace("kind: HTTPRoute\n", "").replace("\n", "\n  ")),
                               ("List in a List", ".yaml", json.dumps({"kind": "List", "items": [{"kind": "List", "items": gatelib.loads_all(ROGUE_ROUTE, pure_python=True)}]})),
                               ("escaped kind", ".yaml", ROGUE_ROUTE.replace("HTTPRoute", '"HTTP\\u0052oute"')),
                               ("escaped kind in JSON", ".json", json.dumps(gatelib.loads_all(ROGUE_ROUTE, pure_python=True)[0]).replace("HTTPRoute", "HTTP\\u0052oute")),
                               (".yml", ".yml", ROGUE_ROUTE),
                               (".json", ".json", json.dumps(gatelib.loads_all(ROGUE_ROUTE, pure_python=True)[0])),
                               ("beside an object without spec", ".yaml", "kind: ConfigMap\nmetadata: {name: x}\n---\n" + ROGUE_ROUTE))],
        *[(f"client address setting: {n}", f, None, text, want) for n, f, text, want in (
            ("gateway folder", e + "gateway.yaml", "\n---\n" + ROGUE_CLIENT, "sets clientIPDetection"),
            ("new file", "keycloak/extra.yaml", ROGUE_CLIENT, "sets clientIPDetection"),
            ("PROXY protocol", "keycloak/extra.yaml", ROGUE_CLIENT.replace("clientIPDetection", "proxyProtocol"), "sets proxyProtocol"),
            ("old PROXY protocol field", "keycloak/extra.yaml", ROGUE_CLIENT.replace("clientIPDetection: {}", "enableProxyProtocol: true"), "sets enableProxyProtocol"),
            ("patch policy", "keycloak/extra.yaml", "kind: EnvoyPatchPolicy\nmetadata: {name: rogue}\nspec: {}\n", "rewrites the proxy config"))],
        *[(f"listeners elsewhere: {k}", f, None, sep + f"kind: {k}\nmetadata: {{name: rogue, namespace: x}}\nspec: {{}}\n", f"{k} rogue adds listeners outside") for k, f, sep in (
            ("Gateway", "keycloak/extra.yaml", ""), ("Gateway", e + "gateway.yaml", "\n---\n"), ("ListenerSet", "keycloak/extra.yaml", ""), ("XListenerSet", "keycloak/extra.yaml", ""))],
        ("route in gateway.yaml", e + "gateway.yaml", None, "\n---\n" + ROGUE_ROUTE, "iam/rogue on inspected listener https-keycloak has no per-client"),
        ("policy in gateway.yaml", e + "gateway.yaml", None, "\n---\n" + ROGUE.format(kind="HTTPRoute", mode="Off"), "its SecRuleEngine is ['Off']"),
        ("policy by selector", "keycloak/httproute.yaml", None, "\n---\n" + ROGUE_LIMIT.replace("targetRefs: [{kind: HTTPRoute, name: keycloak, sectionName: rule-0}]", "targetSelectors: [{kind: HTTPRoute}]"), "uses targetSelectors"),
        ("uncovered route", dp + "waf-extension.yaml", "kind: HTTPRoute\n      name: ", "kind: HTTPRoute\n      name: x", "is not covered by"),
    ]
    files = [p.relative_to(REPO) for p in fixture_files(REPO)]
    failed = 0
    for name, file, old, new, want in cases:
        with tempfile.TemporaryDirectory() as tmp:
            for f in files:
                (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(REPO / f, Path(tmp) / f)
            p = Path(tmp) / COMPONENTS / file
            text = p.read_text(encoding="utf-8") if p.exists() else ""
            if old is None and new is None:
                p.unlink()
            elif old is None:
                p.write_text(text + new, encoding="utf-8")
            else:
                pairs = list(zip(old, new, strict=True)) if isinstance(old, list) else [(old, new)]
                missing = next((a for a, _ in pairs if a not in text), None)
                if missing is not None:
                    print(f"SELFTEST FAIL: {name}: fixture text is gone from {file}")
                    failed += 1
                    continue
                for a, b in pairs:
                    text = text.replace(a, b, 1)
                p.write_text(text, encoding="utf-8")
            if not any(want in b for b in scan(Path(tmp))[0]):
                print(f"SELFTEST FAIL: {name} was not reported")
                failed += 1
    files = [p.relative_to(REPO) for p in fixture_files(REPO)]
    for listed_name in ("rogue", "rogue.txt"):  # kustomize applies a listed resource whatever its suffix
        with tempfile.TemporaryDirectory() as tmp:
            for f in files:
                (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(REPO / f, Path(tmp) / f)
            route_dir = Path(tmp) / COMPONENTS / "mcp-customer-route"
            (route_dir / listed_name).write_text(ROGUE_ROUTE, encoding="utf-8")
            kustomization = route_dir / "kustomization.yaml"
            kustomization.write_text(kustomization.read_text(encoding="utf-8") + f"  - {listed_name}\n", encoding="utf-8")
            if not any("iam/rogue on inspected listener https-keycloak has no per-client" in b for b in scan(Path(tmp))[0]):
                print(f"SELFTEST FAIL: listed route {listed_name} was not reported")
                failed += 1
    with tempfile.TemporaryDirectory() as tmp:  # kustomize also builds kustomization.yml
        for f in files:
            (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / f, Path(tmp) / f)
        route_dir = Path(tmp) / COMPONENTS / "mcp-customer-route"
        (route_dir / "kustomization.yaml").rename(route_dir / "kustomization.yml")
        (route_dir / "rogue").write_text(ROGUE_ROUTE, encoding="utf-8")
        kustomization = route_dir / "kustomization.yml"
        kustomization.write_text(kustomization.read_text(encoding="utf-8") + "  - rogue\n", encoding="utf-8")
        if not any("iam/rogue on inspected listener https-keycloak has no per-client" in b for b in scan(Path(tmp))[0]):
            print("SELFTEST FAIL: listed route under kustomization.yml was not reported")
            failed += 1
    with tempfile.TemporaryDirectory() as tmp:  # a patch can move a route onto an inspected listener
        for f in files:
            (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / f, Path(tmp) / f)
        kustomization = Path(tmp) / COMPONENTS / "mcp-customer-route" / "kustomization.yaml"
        kustomization.write_text(kustomization.read_text(encoding="utf-8") + "patches: []\n", encoding="utf-8")
        if not any("uses patches, which this check cannot follow" in b for b in scan(Path(tmp))[0]):
            print("SELFTEST FAIL: a kustomization patch was not reported")
            failed += 1
    with tempfile.TemporaryDirectory() as tmp:  # kustomize rewrites metadata.namespace on the applied route
        for f in files:
            (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / f, Path(tmp) / f)
        route_dir = Path(tmp) / COMPONENTS / "mcp-customer-route"
        (route_dir / "extra.yaml").write_text(ROGUE_ROUTE.replace("namespace: iam", "namespace: decoy"), encoding="utf-8")
        kustomization = route_dir / "kustomization.yaml"
        kustomization.write_text(kustomization.read_text(encoding="utf-8") + "  - extra.yaml\nnamespace: iam\n", encoding="utf-8")
        policy = Path(tmp) / COMPONENTS / "developer-portal" / "httproute.yaml"
        policy.write_text(policy.read_text(encoding="utf-8") + "\n---\n" + ROGUE_LIMIT.replace("namespace: iam", "namespace: decoy").replace("name: keycloak", "name: rogue").replace(", sectionName: rule-0", ""), encoding="utf-8")
        if not any("iam/rogue on inspected listener https-keycloak has no per-client" in b for b in scan(Path(tmp))[0]):
            print("SELFTEST FAIL: a namespace rewrite left the inspected route unlimited")
            failed += 1
    with tempfile.TemporaryDirectory() as tmp:  # a Component outside components/ is still applied
        for f in files:
            (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / f, Path(tmp) / f)
        overlay = Path(tmp) / "openbank-infra/gitops/sandbox-overlays/evil-waf"
        overlay.mkdir(parents=True)
        (overlay / "kustomization.yaml").write_text("apiVersion: kustomize.config.k8s.io/v1alpha1\nkind: Component\npatches: []\n", encoding="utf-8")
        kustomization = Path(tmp) / COMPONENTS / "mcp-customer-route" / "kustomization.yaml"
        kustomization.write_text(kustomization.read_text(encoding="utf-8") + "components:\n  - ../../sandbox-overlays/evil-waf\n", encoding="utf-8")
        if not any("evil-waf/kustomization.yaml uses patches, which this check cannot follow" in b for b in scan(Path(tmp))[0]):
            print("SELFTEST FAIL: a Component outside components was not reported")
            failed += 1
    nested_policy = "\n---\n" + ROGUE_LIMIT.replace("namespace: iam", "namespace: decoy").replace("name: keycloak", "name: rogue").replace(", sectionName: rule-0", "")
    for name, child_namespace, outside in (
        ("nested namespace", "decoy", False),
        ("nested inherit", None, False),
        ("nested outside", "decoy", True),
    ):
        with tempfile.TemporaryDirectory() as tmp:  # a parent namespace rewrites a route that a nested kustomization lists
            for f in files:
                (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(REPO / f, Path(tmp) / f)
            route_dir = Path(tmp) / COMPONENTS / "mcp-customer-route"
            nested = (Path(tmp) / "openbank-infra/gitops/sandbox-overlays/nested-rogue") if outside else (route_dir / "nested")
            nested.mkdir(parents=True)
            listed = "../../sandbox-overlays/nested-rogue" if outside else "nested"
            child = "apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\n"
            if child_namespace:
                child += f"namespace: {child_namespace}\n"
            child += "resources:\n  - extra.yaml\n"
            (nested / "kustomization.yaml").write_text(child, encoding="utf-8")
            route_ns = "file-ns" if child_namespace else "decoy"
            (nested / "extra.yaml").write_text(ROGUE_ROUTE.replace("namespace: iam", f"namespace: {route_ns}"), encoding="utf-8")
            kustomization = route_dir / "kustomization.yaml"
            kustomization.write_text(kustomization.read_text(encoding="utf-8") + f"  - {listed}\nnamespace: iam\n", encoding="utf-8")
            policy = Path(tmp) / COMPONENTS / "developer-portal" / "httproute.yaml"
            policy.write_text(policy.read_text(encoding="utf-8") + nested_policy, encoding="utf-8")
            if not any("iam/rogue on inspected listener https-keycloak has no per-client" in b for b in scan(Path(tmp))[0]):
                print(f"SELFTEST FAIL: {name} left the inspected route unlimited")
                failed += 1
    head = "apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\n"
    limit = ROGUE_LIMIT.replace("name: keycloak, sectionName: rule-0}]", "name: rogue}], rateLimit: {local: {rules: [{clientSelectors: [{sourceCIDR: {type: Distinct, value: 0.0.0.0/0}}], limit: {requests: 9, unit: Second}}]}}")
    route = ROGUE_ROUTE + "---\n" + limit
    bare = route.replace(", namespace: iam", "")
    layouts = [  # files under components/, and the finding they must give; None means the layout is valid
        ("same namespace in parent and child", {"a/kustomization.yaml": head + "namespace: iam\nresources: [b]\n", "a/b/kustomization.yaml": head + "resources: [r.yaml]\n", "a/b/r.yaml": route}, None),
        ("namespace set by the parent only", {"a/kustomization.yaml": head + "namespace: iam\nresources: [b]\n", "a/b/kustomization.yaml": head + "resources: [r.yaml]\n", "a/b/r.yaml": bare}, None),
        ("file listed through ../", {"a/kustomization.yaml": head + "resources: [../r.yaml]\n", "r.yaml": route}, None),
        ("empty kustomization", {"a/kustomization.yaml": ""}, None),
        ("generator in an unrelated component", {"a/kustomization.yaml": head + "resources: [c.yaml]\nconfigMapGenerator: []\n", "a/c.yaml": "kind: ConfigMap\nmetadata: {name: x}\n"}, None),
        ("chart in an unrelated component", {"a/kustomization.yaml": head + "helmCharts: []\n"}, "uses helmCharts"),
        ("patch that could make a route", {"a/kustomization.yaml": head + "resources: [c.yaml]\npatches: [{path: p.yaml, options: {allowKindChange: true}}]\n", "a/c.yaml": "kind: ConfigMap\nmetadata: {name: x}\n"}, "uses patches"),
        ("images beside a route", {"a/kustomization.yaml": head + "resources: [r.yaml]\nimages: []\n", "a/r.yaml": route}, "uses images"),
        ("no namespace, no limit", {"a/kustomization.yaml": head + "namespace: iam\nresources: [b]\n", "a/b/kustomization.yaml": head + "resources: [r.yaml]\n", "a/b/r.yaml": ROGUE_ROUTE.replace(", namespace: iam", "")}, f"{UNSET_NAMESPACE}/rogue on inspected listener https-keycloak has no per-client"),
        ("patch beside a route", {"a/kustomization.yaml": head + "resources: [r.yaml]\npatches: []\n", "a/r.yaml": route}, "uses patches"),
        ("patch in a component of a route", {"a/kustomization.yaml": head + "resources: [r.yaml]\ncomponents: [p]\n", "a/r.yaml": route, "a/p/kustomization.yaml": "kind: Component\npatches: []\n"}, "uses patches"),
        ("patch in the parent of a route", {"a/kustomization.yaml": head + "resources: [b]\npatches: []\n", "a/b/kustomization.yaml": head + "resources: [r.yaml]\n", "a/b/r.yaml": route}, "uses patches"),
    ]
    for name, extra, want in layouts:
        with tempfile.TemporaryDirectory() as tmp:
            for f in files:
                (Path(tmp) / f).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(REPO / f, Path(tmp) / f)
            for f, text in extra.items():
                p = Path(tmp) / COMPONENTS / "zz-layout" / f
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(text, encoding="utf-8")
            got = scan(Path(tmp))[0]
            if got if want is None else not any(want in b for b in got):
                print(f"SELFTEST FAIL: layout: {name}: expected {want or 'no finding'}, got {got}")
                failed += 1
    with tempfile.TemporaryDirectory() as tmp:  # a broken file is an error when it names a watched kind or has an escape that could hide one
        q = Path(tmp) / "x.yml"
        q.write_text("a: {{ .Values.x }}\n\t- b", encoding="utf-8")
        quiet, loud = not watched(q), 0
        for text in ("kind: HTTPRoute\n\t- b", 'kind: "HTTP\\u0052oute"\nvalue: =\n'):
            q.write_text(text, encoding="utf-8")
            try:
                watched(q)
            except SystemExit as e:
                loud += str(q) in str(e)
        if not quiet or loud != 2:
            print(f"SELFTEST FAIL: unreadable files: unrelated ignored={quiet}, relevant reported={loud}")
            failed += 1
    print(f"selftest: {len(cases) + len(layouts) + 10 - failed}/{len(cases) + len(layouts) + 10} cases as expected")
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
    policy = docs(a.root / EDGE / "waf-baseline.yaml")[0]
    for r in answered_by_proxy(a.root, {t.get("sectionName") for t in policy["spec"]["targetRefs"]}):
        print(f"note: {r} is answered by the proxy, so it is inspected without a rate limit")
    print(f"SUBJECTS={n}  # HTTPS listeners on the edge Gateway")
    print(f"edge-waf-coverage: {n} HTTPS listeners, {len(bad)} problems")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
