#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Detector: is every agent charter that may read the public web bounded the way ADR-0387 decides?
#
# WHY THIS EXISTS
#   ADR-0387 gives agents exactly one way to read the public web: the `web.fetch` MCP tool on the
#   fetch broker, authorised as resource `read.public_web`. What makes that safe is not the tool
#   but three properties of the charter that grants it, and each is a line in agents.yaml that a
#   later edit can quietly remove:
#
#     1. The charter names its hosts. `data_scope.public_web.hosts` is an explicit list of HTTPS
#        hostnames. A wildcard, an IP literal or an empty list turns the allowlist into "the
#        internet", and OPA and the broker would both enforce that faithfully.
#     2. The charter cannot act on what it reads. Fetched content is untrusted and may carry
#        instructions (prompt injection). The blast radius stays a draft issue only while the
#        same charter holds no `write` or `execute` allow.
#     3. Only one workload holds the renderer credential. The renderer token is mounted into
#        the broker and nowhere else; a second mount is a second, unbounded egress path.
#
#   ADR-0387 also states which of these the NETWORK layer cannot carry: the cluster's
#   aws-network-policy-agent matches CIDRs, not hostnames, so the host allowlist is enforced in the
#   application layer only. That makes the charter the thing to check, at build time.
#
# WHAT IT CHECKS
#   - every charter allowing `read.public_web` declares a non-empty `data_scope.public_web.hosts`;
#   - every host is a lower-case DNS name with at least one dot: no `*`, no IP literal, no scheme,
#     no port, no path; an entry may be a string or a mapping {host, render: static|js};
#   - such a charter allows no tier `write` or `execute`;
#   - no charter declares `data_scope.public_web` WITHOUT allowing the resource (a dead allowlist
#     reads as a control and is not one);
#   - under openbank-infra/gitops, the renderer secret name is referenced by at most one
#     workload, and that workload is the fetch broker;
#   - (ADR-0387 D7) no NetworkPolicy selecting an agent-plane pod reaches the internet, except the
#     broker's own `openbank-fetch-broker-egress` and the policies in DECLARED_EXTERNAL_EGRESS, each
#     bound to ONE workload and ONE named allowlist file under openbank-libs/governance/
#     egress-allowlists/ (every public ipBlock must be an exact member, TCP 443 only; the file must
#     hold only public ranges no wider than /16). "Internet" is judged on parsed CIDRs: an ipBlock
#     whose cidr-minus-except leaves anything outside RFC 1918 / link-local / loopback / ULA, and
#     any egress rule with no `to` (which admits every destination). Pod/namespace selector peers,
#     `namespaceSelector: {}` included, are in-cluster and out of scope here;
#   - every agent-plane workload is selected by >=1 NetworkPolicy whose policyTypes lists Egress
#     (an unselected pod has unrestricted egress). Ratchet: today's uncovered workloads are listed
#     in .github/gates/agent-egress-netpol-baseline.txt with a tracking issue; a new uncovered one
#     fails, and a baseline entry that is now covered or gone fails as stale;
#   - the broker's policy lives in the broker's namespace, selects it by matchLabels, selects no
#     other workload, lists Egress, and allows the internet on exactly TCP 443 with no endPort;
#   - across ALL egress rules of ALL policies selecting the broker (policies are additive), no
#     ipBlock reaches 10/8, 172.16/12, 192.168/16, 169.254/16, 100.64/10, 0/8, 127/8 or the IPv6
#     ULA / link-local / loopback / IPv4-embedding prefixes, and no rule omits `to`;
#   - pods are found in workload pod templates, bare `kind: Pod` manifests and any manifest with
#     spec.template.metadata.labels (e.g. ReplicaSet). Pod templates at OTHER paths -- a CRD's
#     spec.podTemplate and similar -- are NOT inspected; a List wrapper (kind *List or a top-level
#     `items` list) is a finding, since nothing inside `items` would be judged;
#   - every declared external-egress component directory is STRUCTURALLY fail-closed
#     (_exemption_structure_findings): plain manifests only, exactly one plain-directory Argo
#     Application from this repo into the exempt namespace, nothing else referencing the dir or
#     targeting that namespace, no remote kustomize refs into it -- so what is judged is what Argo
#     applies;
#   - a namespace holding a declared external-egress exemption is fail-closed: only the
#     (API group, kind) pairs in EXEMPTION_NAMESPACE_KINDS may live there, and the exempt
#     workload's label may appear only in the bound workload, NetworkPolicy selectors and the
#     non-pod positions in EXEMPTION_LABEL_POSITIONS -- this is what covers operator CRs whose
#     pod templates sit at paths the parser above does not inspect;
#   - RESIDUAL, not covered: a remote Helm chart is rendered by Argo, not here. One that hardcodes
#     metadata.namespace to the exempt namespace (or the watcher's label) is NOT visible to this
#     gate. The control for that is an Argo AppProject `destinations` allowlist, which does not
#     exist today (#19244);
#   - files read: *.yaml, *.yml, Kustomization, and Kubernetes objects in *.json. Every Application
#     source is a plain directory under openbank-infra/gitops/ on main, the admin-ui pin copy
#     (APP_SOURCE_EXCEPTIONS) or a remote Helm chart; jsonnet, local charts, symlinks, submodules,
#     .argocd-source overrides and kustomize inputs this gate does not read are findings. Objects
#     made by in-cluster controllers (operators, Kyverno) are out of scope;
#   - namespaces are resolved from the nearest ancestor kustomization.yaml `namespace:` (which
#     overrides metadata.namespace), else metadata.namespace; an agent-plane workload or a
#     NetworkPolicy with neither is a finding — never assumed `default`;
#   - any other *NetworkPolicy kind or apiVersion (CiliumNetworkPolicy, Calico, ...) is a finding:
#     this gate cannot judge it, so it cannot clear it;
#   - a gitops manifest that does not parse is a finding (fail closed).
#
# Run:
#   python3 .github/scripts/check-public-web-fetch.py [--self-test]

import argparse
import ipaddress
import json
import pathlib
import posixpath
import re
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import gatelib  # noqa: E402

REPO = pathlib.Path(__file__).resolve().parents[2]
AGENTS_YAML = REPO / "openbank-libs" / "governance" / "agents.yaml"
GITOPS = REPO / "openbank-infra" / "gitops"

RESOURCE = "read.public_web"
SECRET_NAME = "browser-run-api-token"
BROKER = "openbank-fetch-broker"
FORBIDDEN_TIERS = {"write", "execute"}
RENDER_MODES = {"static", "js"}
HOST_RE = re.compile(r"(?=.{4,253})([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}")
# Names that resolve inside the cluster or the host, never on the public web.
INTERNAL_SUFFIXES = (".svc", ".local", ".internal", ".localhost", ".lan", ".home", ".corp", ".intranet", ".cluster.local")
IPV4_RE = re.compile(r"^\d{1,3}(\.\d{1,3}){3}$")


def glob_grants(pattern: str, value: str) -> bool:
    """Mirror agents.rego glob_match: exact, or glob.match(pattern, ["."], value).

    OPA's glob with delimiter "." lets `*` and `?` match within one segment and `**` across
    segments, so `read.*` and `*.public_web` both grant read.public_web while a bare `*` does
    not. Deciding "grants" by exact membership would let a glob grant pass this gate unchecked.
    """
    if pattern == value:
        return True
    # OPA's glob also honours [..], [!..], {a,b} and backslash escapes, which the translation
    # below does not model. Fail closed: a pattern using any of them is treated as granting.
    if re.search(r"[\[\]{}\\]", pattern):
        return True
    out = []
    i = 0
    while i < len(pattern):
        if pattern.startswith("**", i):
            out.append(".*")
            i += 2
        elif pattern[i] == "*":
            out.append("[^.]*")
            i += 1
        elif pattern[i] == "?":
            out.append("[^.]")
            i += 1
        else:
            out.append(re.escape(pattern[i]))
            i += 1
    return re.fullmatch("".join(out), value) is not None


def _allows(agent: dict) -> list[dict]:
    tools = agent.get("tools") or {}
    return [a for a in (tools.get("allow") or []) if isinstance(a, dict)]


def _host_of(entry) -> tuple[str | None, str | None]:
    """Return (host, error) for one hosts[] entry."""
    if isinstance(entry, str):
        return entry, None
    if isinstance(entry, dict):
        render = entry.get("render", "static")
        if render not in RENDER_MODES:
            return None, f"render must be one of {sorted(RENDER_MODES)}, got {render!r}"
        host = entry.get("host")
        if not isinstance(host, str):
            return None, "mapping entry needs a string `host`"
        return host, None
    return None, f"host entry must be a string or a mapping, got {type(entry).__name__}"


def check_host(host: str) -> str | None:
    if "*" in host:
        return "wildcard"
    if IPV4_RE.match(host) or ":" in host:
        return "IP literal, scheme or port"
    if "/" in host:
        return "path or scheme"
    if host != host.lower():
        return "not lower-case"
    if not HOST_RE.fullmatch(host):
        return "not a DNS hostname"
    if host.endswith(INTERNAL_SUFFIXES):
        return "internal (non-public) name"
    return None


def evaluate_agents(doc: dict) -> tuple[list[str], int]:
    findings: list[str] = []
    agents = [a for a in (doc.get("agents") or []) if isinstance(a, dict)]
    for agent in agents:
        aid = agent.get("id", "<no id>")
        allows = _allows(agent)
        grants = any(
            glob_grants(str(r), RESOURCE) for a in allows for r in (a.get("resources") or [])
        )
        scope = ((agent.get("data_scope") or {}).get("public_web")) or None

        if not grants:
            if scope is not None:
                findings.append(f"{aid}: declares data_scope.public_web but does not allow {RESOURCE} — a dead allowlist")
            continue

        hosts = scope.get("hosts") if isinstance(scope, dict) else None
        if not isinstance(hosts, list) or not hosts:
            findings.append(f"{aid}: allows {RESOURCE} but data_scope.public_web.hosts is missing or empty")
        else:
            seen: set[str] = set()
            for entry in hosts:
                host, err = _host_of(entry)
                if err:
                    findings.append(f"{aid}: {err}")
                    continue
                why = check_host(host)
                if why:
                    findings.append(f"{aid}: host {host!r} rejected ({why})")
                elif host in seen:
                    findings.append(f"{aid}: host {host!r} listed twice")
                seen.add(host)

        bad = sorted({a.get("tier") for a in allows} & FORBIDDEN_TIERS)
        if bad:
            findings.append(f"{aid}: allows {RESOURCE} together with tier(s) {bad} — fetched content could drive an action")
    return findings, len(agents)


BROKER_DIR = f"openbank-infra/gitops/components/{BROKER}/"


def evaluate_gitops(files: dict[str, str]) -> list[str]:
    """files: repo-relative path -> text.

    Judged per YAML DOCUMENT, not per file: only an ExternalSecret document is exempt (it creates
    the secret, it does not consume it), so bundling one beside a Deployment cannot hide the
    Deployment's mount. A consumer is allowed only inside the broker's own component directory
    AND only when the document's metadata.name is the broker — a path substring is not identity.
    """
    findings: list[str] = []
    for path, text in sorted(files.items()):
        try:
            docs = gatelib.loads_all(text)
        except Exception as e:  # noqa: BLE001 — an unparseable manifest cannot be cleared
            findings.append(f"{path}: cannot parse while it references {SECRET_NAME} ({e})")
            continue
        for doc in docs:
            if not isinstance(doc, dict) or SECRET_NAME not in repr(doc):
                continue
            if doc.get("kind") == "ExternalSecret":
                continue
            name = (doc.get("metadata") or {}).get("name")
            if not (path.startswith(BROKER_DIR) and name == BROKER):
                findings.append(
                    f"{path}: {doc.get('kind')}/{name} references {SECRET_NAME} — only {BROKER} in {BROKER_DIR} may"
                )
    return findings


# --- network layer (ADR-0387 D7) ---------------------------------------------------------
# The agent plane is DERIVED, never listed here: a workload is agent-plane when one of its
# containers runs an image of an AGPL agent module (rules.yaml agpl_modules, the canonical list
# of that plane). Its pods' labels decide which NetworkPolicies are agent-plane.
WORKLOAD_KINDS = {"Deployment", "Rollout", "StatefulSet", "DaemonSet", "Job", "CronJob"}
REQUIRED_EXCEPT = {"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "169.254.169.254/32",
                   "100.64.0.0/10", "0.0.0.0/8", "127.0.0.0/8"}
KUSTOMIZATION_FILES = {"kustomization.yaml", "kustomization.yml", "Kustomization"}
BASELINE = REPO / ".github" / "gates" / "agent-egress-netpol-baseline.txt"
BROKER_EGRESS = f"{BROKER}-egress"
# ADR-0387 D7, declared exceptions to "no agent-plane pod reaches the internet". Each entry names
# ONE NetworkPolicy by (directory, namespace, name) and the CIDRs it may reach; every internet rule
# of that policy must be exactly TCP 443 and every reachable network must sit inside the declared
# set. Anything wider -- another range, another port, a rule with no `to` -- is still a finding.
# regulatory-obligations-watcher files its findings as GitHub issues (draft.ticket), so it needs
# the GitHub REST API and nothing else outside the cluster. Its CIDRs are NOT kept here: they live
# in a declared, named allowlist file generated from https://api.github.com/meta (`api`, IPv4) by
# gen-github-api-cidrs.py, re-checked weekly by github-api-cidrs-drift.yml. Every public ipBlock
# of the bound policy must be a MEMBER of that file (exact CIDR, no `except`) -- a narrower or a
# wider range is a finding too, so the policy and the pinned source cannot drift apart silently.
# A stale file fails closed (issue filing errors; the fetch path is unaffected).
EGRESS_ALLOWLIST_DIR = REPO / "openbank-libs" / "governance" / "egress-allowlists"
GITHUB_API_ALLOWLIST = EGRESS_ALLOWLIST_DIR / "github-api-cidrs.yaml"


class AllowlistError(Exception):
    pass


def _allowlist_generator():
    """The generator module itself: its strict load() is the ONLY reader of the allowlist file,
    so the gate and gen-github-api-cidrs.py --check cannot parse the same bytes differently."""
    import importlib.util
    spec = importlib.util.spec_from_file_location(
        "gen_github_api_cidrs", pathlib.Path(__file__).resolve().parent / "gen-github-api-cidrs.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def load_allowlist(path: pathlib.Path) -> tuple[str, ...]:
    """The `cidrs` of a declared egress allowlist file.

    Integrity: the file is trusted on the PR lane, so it must be BYTE-IDENTICAL to the generator's
    render() of its own recorded `source_api` payload and `fetched` date (gen.load enforces that,
    which also fixes both digests). A PR therefore cannot widen `cidrs` alone, nor smuggle a
    duplicate key, a second YAML document or an extra line past one reader; rewriting the payload
    as well is caught by the weekly live --check and by CODEOWNERS on egress-allowlists/.
    Then every entry must be a public network no wider than /16 (v4) or /32 (v6)."""
    gen = _allowlist_generator()
    try:
        cidrs = gen.load(path)["cidrs"]
    except (gen.AllowlistFormatError, OSError, UnicodeDecodeError) as e:
        raise AllowlistError(f"{path.name}: {e}") from e
    if not cidrs:
        raise AllowlistError(f"{path.name}: no non-empty `cidrs` list")
    out = []
    for c in cidrs:
        n = ipaddress.ip_network(str(c))
        if not n.is_global:
            raise AllowlistError(f"{path.name}: {n} is not a public range")
        # 0.0.0.0/0 and other huge blocks read as "global" too; a service's published API
        # ranges are never wider than a /16 (GitHub's widest today is a /20).
        if n.prefixlen < (16 if n.version == 4 else 32):
            raise AllowlistError(f"{path.name}: {n} is wider than /16 (v4) or /32 (v6) — not an API allowlist")
        out.append(str(n))
    return tuple(out)


# Key: (directory, exact; namespace; policy name). Value: (workload name, image module, allowlist file).
# The exemption is bound to the WORKLOAD, not only the policy's name: the policy must select by
# matchLabels app.kubernetes.io/name == that workload (no matchExpressions), and every agent-plane
# workload it selects must be exactly that one. Otherwise the policy is judged like any other.
DECLARED_EXTERNAL_EGRESS = {
    ("openbank-infra/gitops/components/regulatory-obligations-watcher",
     "regulatory-obligations-watcher", "regulatory-obligations-watcher-egress-github"):
        ("regulatory-obligations-watcher", "openbank-regulatory-obligations-watcher", GITHUB_API_ALLOWLIST),
}
# A namespace holding a declared external-egress exemption is fail-closed on KIND: an operator CR
# (Strimzi, a CRD with spec.podTemplate, ...) can create pods carrying the exempt workload's label
# that no pod-template parser here would find. Only the (API group, kind) pairs present in that
# namespace today are allowed; anything else is a finding naming the kind. Grow this list only
# with a reviewed reason. CNPG `Cluster` pods carry cnpg.io labels; the label scan below still
# flags the exempt label anywhere in a Cluster (e.g. spec.inheritedMetadata.labels).
EXEMPTION_NAMESPACE_KINDS = {
    "regulatory-obligations-watcher": frozenset({
        ("", "ServiceAccount"), ("", "Service"), ("", "ConfigMap"), ("apps", "Deployment"),
        ("networking.k8s.io", "NetworkPolicy"), ("external-secrets.io", "ExternalSecret"),
        ("postgresql.cnpg.io", "Cluster"), ("monitoring.coreos.com", "PodMonitor"),
    }),
}
# Where the exempt workload's selector labels may legitimately appear in that namespace (positions
# that label or select a NON-pod object). Anywhere else -- a nested pod template, a CR's labels
# that an operator propagates to its pods -- is a finding. The bound workload's own manifest and
# NetworkPolicy selectors are allowed in full.
EXEMPTION_LABEL_POSITIONS = {
    "ServiceAccount": {".metadata.labels"}, "ConfigMap": {".metadata.labels"},
    "Service": {".metadata.labels", ".spec.selector"}, "ExternalSecret": {".metadata.labels"},
    "PodMonitor": {".metadata.labels", ".spec.selector.matchLabels"},
}
RULES_YAML = REPO / "openbank-libs" / "governance" / "rules.yaml"


def agpl_modules(rules: dict) -> set[str]:
    exc = ((rules.get("dependencies") or {}).get("license_boundary_exceptions") or [{}])[0] or {}
    return {str(m) for m in (exc.get("agpl_modules") or [])}


def _image_module(image: str) -> str:
    name = image.rsplit("/", 1)[-1]
    return re.split(r"[:@]", name, maxsplit=1)[0]


def _pod_template(doc: dict) -> dict:
    spec = doc.get("spec") or {}
    if doc.get("kind") == "CronJob":
        spec = ((spec.get("jobTemplate") or {}).get("spec")) or {}
    return spec.get("template") or {}


def agent_plane_pods(docs: list[dict], modules: set[str]) -> list[tuple[str, dict]]:
    """(namespace, pod labels) of every workload running an agent-plane image."""
    out = []
    for doc in docs:
        if doc.get("kind") not in WORKLOAD_KINDS:
            continue
        try:
            labels_, pspec = _workload_pod(doc)
        except PodShapeError:
            continue  # reported as a finding by evaluate_network
        tpl = {"metadata": {"labels": labels_}}
        images = [c.get("image", "") for c in (pspec.get("containers") or []) + (pspec.get("initContainers") or [])
                  if isinstance(c, dict)]
        if any(_image_module(str(i)) in modules for i in images):
            ns = (doc.get("metadata") or {}).get("namespace", "default")
            out.append((ns, (tpl.get("metadata") or {}).get("labels") or {}))
    return out


class PodShapeError(Exception):
    pass


def _bare_pod(doc: dict) -> tuple[dict, dict] | None:
    """(pod labels, pod spec) of a non-WORKLOAD_KINDS manifest that runs pods, else None:
    a bare Pod (metadata.labels) or anything carrying spec.template.metadata.labels. Pod
    templates at any OTHER path (a CRD's spec.podTemplate, spec.jobTemplate of a non-CronJob, ...)
    are NOT inspected. A malformed shape (non-mapping labels/spec, non-list containers) raises
    PodShapeError, which the caller reports as a finding instead of crashing."""
    def _map(v, what):
        if v is None:
            return {}
        if not isinstance(v, dict):
            raise PodShapeError(f"{what} is {type(v).__name__}, not a mapping")
        return v
    meta = _map(doc.get("metadata"), "metadata")
    spec = _map(doc.get("spec"), "spec")
    if doc.get("kind") == "Pod":
        labels, pspec = _map(meta.get("labels"), "metadata.labels"), spec
    else:
        tpl = _map(spec.get("template"), "spec.template")
        tmeta = _map(tpl.get("metadata"), "spec.template.metadata")
        labels = _map(tmeta.get("labels"), "spec.template.metadata.labels")
        if not labels:
            return None
        pspec = _map(tpl.get("spec"), "spec.template.spec")
    for key in ("containers", "initContainers"):
        if pspec.get(key) is not None and not isinstance(pspec.get(key), list):
            raise PodShapeError(f"pod spec {key} is {type(pspec.get(key)).__name__}, not a list")
    return labels, pspec


def _group(api_version) -> str | None:
    """API group of an apiVersion ("" for the core group), None when absent or malformed."""
    if not isinstance(api_version, str) or not api_version:
        return None
    return api_version.rsplit("/", 1)[0] if "/" in api_version else ""


def _label_positions(obj, match: dict, pos: str = ""):
    """Dotted positions of every mapping in obj that contains ALL of `match`'s pairs."""
    if isinstance(obj, dict):
        if match and all(obj.get(k) == v for k, v in match.items()):
            yield pos
        for k, v in obj.items():
            yield from _label_positions(v, match, f"{pos}.{k}")
    elif isinstance(obj, list):
        for i, v in enumerate(obj):
            yield from _label_positions(v, match, f"{pos}[{i}]")


def _workload_pod(doc: dict) -> tuple[dict, dict]:
    """(pod labels, pod spec) of a WORKLOAD_KINDS manifest; malformed shapes raise PodShapeError."""
    def _map(v, what):
        if v is None:
            return {}
        if not isinstance(v, dict):
            raise PodShapeError(f"{what} is {type(v).__name__}, not a mapping")
        return v
    spec = _map(doc.get("spec"), "spec")
    if doc.get("kind") == "CronJob":
        spec = _map(_map(spec.get("jobTemplate"), "spec.jobTemplate").get("spec"), "spec.jobTemplate.spec")
    tpl = _map(spec.get("template"), "spec.template")
    labels = _map(_map(tpl.get("metadata"), "spec.template.metadata").get("labels"), "pod labels")
    pspec = _map(tpl.get("spec"), "pod spec")
    for key in ("containers", "initContainers"):
        if pspec.get(key) is not None and not isinstance(pspec.get(key), list):
            raise PodShapeError(f"pod spec {key} is {type(pspec.get(key)).__name__}, not a list")
    return labels, pspec


def _selects(selector: dict | None, labels: dict) -> bool:
    selector = selector or {}
    if selector.get("matchExpressions"):
        return True  # conservative: an expression selector is treated as matching
    return all(labels.get(k) == v for k, v in (selector.get("matchLabels") or {}).items())


# Destinations that are NOT the public internet. An ipBlock is "internet egress" when anything is
# left of it, after its `except`, outside these ranges — so splitting 0.0.0.0/0 into 0.0.0.0/1 +
# 128.0.0.0/1, or writing 8.0.0.0/7 or 2000::/3, is internet egress exactly like 0.0.0.0/0.
NON_INTERNET = tuple(
    ipaddress.ip_network(n)
    for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8",
              "fc00::/7", "fe80::/10", "::1/128")
)
REQUIRED_EXCEPT_NETS = tuple(ipaddress.ip_network(n) for n in REQUIRED_EXCEPT)
# What the BROKER's internet rule must leave unreachable, both families. IPv6 is judged by effect
# rather than forbidden: nothing in this repo pins the cluster's IP family, so a v6 block is
# allowed only when it reaches none of ULA, link-local, loopback or IPv4-mapped space (which
# would carry every IPv4 private range back in).
BROKER_FORBIDDEN_NETS = REQUIRED_EXCEPT_NETS + tuple(
    ipaddress.ip_network(n)
    for n in (
        "fc00::/7", "fe80::/10", "::1/128", "::/128",
        # IPv4-embedding and translation prefixes: each can carry a private or link-local IPv4
        # destination inside an IPv6 address (mapped, translated, NAT64 well-known and local-use,
        # 6to4, discard-only).
        "::ffff:0:0/96", "::ffff:0:0:0/96", "64:ff9b::/96", "64:ff9b:1::/48", "2002::/16", "100::/64",
    )
)


class PolicyError(ValueError):
    """A NetworkPolicy this gate cannot read is a finding, never a skip."""


def _residual(ip: dict) -> list:
    """The networks an ipBlock admits: its cidr minus every except entry."""
    try:
        nets = [ipaddress.ip_network(str(ip.get("cidr")), strict=False)]
        excepts = [ipaddress.ip_network(str(e), strict=False) for e in (ip.get("except") or [])]
    except ValueError as e:
        raise PolicyError(f"unparseable ipBlock {ip!r}: {e}") from e
    for ex in excepts:
        out = []
        for n in nets:
            if n.version != ex.version or not n.overlaps(ex):
                out.append(n)
            elif n.subnet_of(ex):
                continue
            elif ex.subnet_of(n):
                out.extend(n.address_exclude(ex))
            else:
                out.append(n)
        nets = out
    return nets


def _is_internet(nets: list) -> bool:
    return any(not any(n.version == m.version and n.subnet_of(m) for m in NON_INTERNET) for n in nets)


def _internet_rules(policy: dict) -> list[tuple[list, list, bool]]:
    """(residual networks, ports, open_to) for every egress rule that reaches the internet.

    A rule with a missing or empty `to` admits every destination, so it is internet egress with no
    except at all (open_to=True). A namespaceSelector/podSelector peer — including
    `namespaceSelector: {}` — selects in-cluster pods only and is never internet egress here; the
    ingress side of every callee bounds those edges.
    """
    found = []
    for rule in ((policy.get("spec") or {}).get("egress") or []):
        if not isinstance(rule, dict):
            raise PolicyError(f"egress rule is not a mapping: {rule!r}")
        peers = rule.get("to")
        ports = rule.get("ports") or []
        if not peers:
            found.append(([ipaddress.ip_network("0.0.0.0/0"), ipaddress.ip_network("::/0")], ports, True))
            continue
        for peer in peers:
            ip = (peer or {}).get("ipBlock")
            if ip is None:
                continue
            nets = _residual(ip)
            if _is_internet(nets):
                found.append((nets, ports, False))
    return found


def _port_set(ports: list) -> set | None:
    """{(protocol, port)}; None when the rule is not a plain list of single ports (no ports = all,
    endPort = a range, a named or missing port = unknowable here)."""
    if not ports:
        return None
    out = set()
    for p in ports:
        if not isinstance(p, dict) or "endPort" in p or not isinstance(p.get("port"), int):
            return None
        out.add((str(p.get("protocol", "TCP")), p["port"]))
    return out


class NsLayers(dict):
    """directory -> kustomization `namespace:`; `.argo` holds the Argo CD layer:
    directory -> (destination.namespace, recurse) of the Application(s) whose source path it is."""
    argo: dict[str, tuple[str, bool]]

    def __init__(self, *a, argo=None, **k):
        super().__init__(*a, **k)
        self.argo = argo or {}


def _argo_destinations(docs_by_path: dict[str, list[dict] | None]) -> dict[str, tuple[str, bool]]:
    """Source directory -> (destination.namespace, recurse) for every Argo CD Application under
    gitops (spec.source and spec.sources[]; source.directory.recurse honoured). Two Applications
    naming one directory with different namespaces make it ambiguous; it is then left out
    (unresolved, which the callers treat fail-closed)."""
    out: dict[str, tuple[str, bool]] = {}
    clash: set[str] = set()
    for _path, docs in docs_by_path.items():
        for doc in docs or []:
            if not (isinstance(doc, dict) and doc.get("kind") == "Application"
                    and str(doc.get("apiVersion", "")).startswith("argoproj.io/")):
                continue
            spec = doc.get("spec") if isinstance(doc.get("spec"), dict) else {}
            dest = spec.get("destination") if isinstance(spec.get("destination"), dict) else {}
            ns = dest.get("namespace")
            if not isinstance(ns, str) or not ns:
                continue
            srcs = [spec.get("source")] + list(spec.get("sources") or [])
            for src in srcs:
                if not isinstance(src, dict) or not isinstance(src.get("path"), str):
                    continue
                d = posixpath.normpath(src["path"].strip("/"))
                directory = src.get("directory") if isinstance(src.get("directory"), dict) else {}
                val = (ns, bool(directory.get("recurse")))
                if d in out and out[d] != val:
                    clash.add(d)
                out[d] = val
    for d in clash:
        out.pop(d, None)
    return out


def _kustomize_namespaces(docs_by_path: dict[str, list[dict] | None]) -> NsLayers:
    """directory -> the `namespace:` a kustomization.yaml in that directory sets (+ Argo layer)."""
    out = NsLayers(argo=_argo_destinations(docs_by_path))
    for path, docs in docs_by_path.items():
        if posixpath.basename(path) not in KUSTOMIZATION_FILES:
            continue
        for doc in docs or []:
            if isinstance(doc, dict) and isinstance(doc.get("namespace"), str) and doc["namespace"]:
                out[posixpath.dirname(path)] = doc["namespace"]
    return out


def _resolve_ns(path: str, meta: dict, kns: dict[str, str]) -> str | None:
    """Effective namespace: the nearest ancestor kustomization's `namespace:` (kustomize
    overrides metadata.namespace), else metadata.namespace, else the destination.namespace of the
    Argo CD Application whose source path holds the file (its own directory, or an ancestor when
    that source sets directory.recurse), else None — unresolvable. Never "default": a guessed
    namespace is how a policy and the pod it is meant for stop meeting."""
    d = posixpath.dirname(path)
    # A declared exemption component is applied by Argo as a plain directory (structural rule (a)/(b)),
    # so an ancestor kustomization never touches it: honouring its `namespace:` here would move these
    # documents, on paper only, out of the exempt namespace and past the scans below.
    while d not in {k[0] for k in DECLARED_EXTERNAL_EGRESS}:
        if d in kns:
            return kns[d]
        if not d:
            break
        d = posixpath.dirname(d)
    ns = meta.get("namespace") if isinstance(meta, dict) else None
    if isinstance(ns, str) and ns:
        return ns
    argo = getattr(kns, "argo", {}) or {}
    d = posixpath.dirname(path)
    if d in argo:
        return argo[d][0]
    while d:
        d = posixpath.dirname(d)
        if d in argo and argo[d][1]:
            return argo[d][0]
    return None


def _forbidden_overlap(policy: dict) -> list[str]:
    """Every forbidden range ANY egress rule of this policy can reach — ipBlock residuals of all
    rules, internet or not, plus a rule with no `to` (which reaches everything)."""
    hit: set[str] = set()
    for rule in ((policy.get("spec") or {}).get("egress") or []):
        if not isinstance(rule, dict):
            raise PolicyError(f"egress rule is not a mapping: {rule!r}")
        peers = rule.get("to")
        if not peers:
            hit.update(str(r) for r in BROKER_FORBIDDEN_NETS)
            continue
        for peer in peers:
            ip = (peer or {}).get("ipBlock")
            if ip is None:
                continue
            for n in _residual(ip):
                hit.update(str(r) for r in BROKER_FORBIDDEN_NETS if n.version == r.version and n.overlaps(r))
    return sorted(hit)


def _has_egress_type(policy: dict) -> bool:
    return "Egress" in (((policy.get("spec") or {}).get("policyTypes")) or [])


def load_baseline(path: pathlib.Path) -> tuple[dict[str, str], list[str]]:
    """`<namespace>/<name> <image-module>` -> tracking ref. Every entry must carry an issue reference
    (`#<n>`) and all three identity parts: a bare name would exempt any later workload reusing it."""
    entries: dict[str, str] = {}
    errors: list[str] = []
    if not path.is_file():
        return entries, [f"{path.relative_to(REPO)} is missing"]
    for i, raw in enumerate(gatelib.read_text(path).splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) != 3 or "/" not in parts[0]:
            errors.append(f"{path.relative_to(REPO)}:{i}: expected `<namespace>/<name> <image-module> #<n>`, got {line!r}")
            continue
        key = f"{parts[0]} {parts[1]}"
        if not re.fullmatch(r"#\d+", parts[2]):
            errors.append(f"{path.relative_to(REPO)}:{i}: {key} has no tracking issue (#<n>)")
        entries[key] = parts[2] if re.fullmatch(r"#\d+", parts[2]) else ""
    return entries, errors


def evaluate_network(docs_by_path: dict[str, list[dict] | None], modules: set[str],
                     baseline: dict[str, str] | None = None,
                     allowlist_loader=load_allowlist, read_text=None, tree=()) -> list[str]:
    findings: list[str] = []
    baseline = baseline or {}
    for path, docs in sorted(docs_by_path.items()):
        if docs is None:
            findings.append(f"{path}: cannot be parsed — a manifest this gate cannot read cannot be cleared")
    kns = _kustomize_namespaces(docs_by_path)
    # Broker identity is the WORKLOAD, never a label: a manifest under BROKER_DIR whose
    # metadata.name is the broker and whose every openbank image is the broker module. Any other
    # workload wearing the broker's name is itself a finding and counts as an "other" pod, so a
    # look-alike cannot borrow the broker's internet egress.
    broker_pods: list[tuple[str, dict]] = []
    other_pods: list[tuple[str, dict]] = []
    all_other_pods: list[tuple[str, dict]] = []
    agent_workloads: list[tuple[str, str, str, dict, str]] = []  # (path, name, ns, labels, baseline key)
    # Every non-broker workload with its full identity, for binding a declared exemption to ONE pod.
    # Image identity = its openbank-* modules (sidecars such as OPA are not the workload's identity).
    all_workloads: list[tuple[str, str, str, dict, frozenset]] = []  # (path, name, ns, labels, app modules)
    policies: list[tuple[str, dict, str]] = []  # (path, doc, ns)
    # Non-agent pod-bearing manifests whose namespace cannot be resolved: invisible to every
    # namespace-scoped check, so a declared exemption whose selector matches one is a finding.
    unresolved_pods: list[tuple[str, str, str, dict]] = []  # (path, kind, name, labels)
    for path, docs in sorted(docs_by_path.items()):
        for doc in docs or []:
            if not isinstance(doc, dict):
                continue
            kind = str(doc.get("kind") or "")
            meta = doc.get("metadata") or {}
            # Fail closed on List wrappers: their pods/policies sit under `items`, where none of the
            # checks below look. None exist under gitops today; split the documents instead.
            if kind.endswith("List") or isinstance(doc.get("items"), list):
                findings.append(f"{path}: {kind or 'document'} with `items` — List wrappers are not allowed under "
                                f"gitops; split the documents so each pod and policy can be judged")
                continue
            if not isinstance(meta, dict):
                findings.append(f"{path}: {kind} metadata is not a mapping — cannot be judged")
                continue
            if kind.endswith("NetworkPolicy"):
                if kind != "NetworkPolicy" or doc.get("apiVersion", "networking.k8s.io/v1") != "networking.k8s.io/v1":
                    findings.append(f"{path}: {doc.get('apiVersion')}/{kind} {meta.get('name')} — this gate judges only "
                                    f"networking.k8s.io/v1 NetworkPolicy and cannot clear another policy engine's rules")
                    continue
                ns = _resolve_ns(path, meta, kns)
                if ns is None:
                    findings.append(f"{path}: NetworkPolicy {meta.get('name')} has no resolvable namespace "
                                    f"(no metadata.namespace, no kustomization namespace:)")
                    continue
                policies.append((path, doc, ns))
                continue
            if kind not in WORKLOAD_KINDS:
                # Any OTHER manifest that runs pods (a bare Pod, a ReplicaSet, anything with
                # spec.template labels) is still a pod a NetworkPolicy selector can match and an
                # image that can run an agent. It is judged exactly like a workload below: it
                # counts for the exact-one binding of a declared exemption, and if it runs an agent
                # image it is agent-plane and needs an egress policy. It is never the broker.
                try:
                    bare = _bare_pod(doc)
                except PodShapeError as e:
                    findings.append(f"{path}: {kind}/{meta.get('name')}: {e} — cannot be judged")
                    continue
                if bare is None:
                    continue
                labels, pspec = bare
            else:
                try:
                    labels, pspec = _workload_pod(doc)
                except PodShapeError as e:
                    findings.append(f"{path}: {kind}/{meta.get('name')}: {e} — cannot be judged")
                    continue
            mods = {_image_module(str(c.get("image", ""))) for c in
                    (pspec.get("containers") or []) + (pspec.get("initContainers") or []) if isinstance(c, dict)}
            app_mods = {m for m in mods if m.startswith("openbank-")}
            wears_name = BROKER in (labels.get("app.kubernetes.io/name"), meta.get("name"))
            is_agent = bool(mods & modules) or wears_name
            ns = _resolve_ns(path, meta, kns)
            if ns is None:
                if is_agent:
                    findings.append(f"{path}: {kind}/{meta.get('name')} is agent-plane and has no resolvable namespace "
                                    f"(no metadata.namespace, no kustomization namespace:) — cannot be judged")
                else:
                    unresolved_pods.append((path, kind, str(meta.get("name")), labels))
                continue
            if (kind in WORKLOAD_KINDS and path.startswith(BROKER_DIR) and meta.get("name") == BROKER
                    and app_mods == {BROKER}):
                broker_pods.append((ns, labels))
                continue
            if wears_name:
                findings.append(f"{path}: {kind}/{meta.get('name')} carries the broker's name but is not the broker workload")
            # EVERY non-broker workload is an "other" pod for the broker selector check; the
            # agent-plane subset decides which other policies this gate judges at all.
            all_other_pods.append((ns, labels))
            all_workloads.append((path, str(meta.get("name")), ns, labels, frozenset(app_mods)))
            if is_agent:
                other_pods.append((ns, labels))
                mod = ",".join(sorted(mods & modules)) or "-"
                agent_workloads.append((path, str(meta.get("name")), ns, labels, f"{ns}/{meta.get('name')} {mod}"))

    # Coverage (ratchet): an agent-plane pod selected by NO Egress policy has unrestricted egress,
    # which no rule check above can see — there is no rule to read.
    uncovered = set()
    for path, name, ns, labels, key in agent_workloads:
        if not any(pns == ns and _has_egress_type(p) and _selects((p.get("spec") or {}).get("podSelector"), labels)
                   for _, p, pns in policies):
            uncovered.add(key)
            if key not in baseline:
                findings.append(f"{path}: agent-plane workload {ns}/{name} is selected by no NetworkPolicy with "
                                f"policyTypes Egress — its egress is unrestricted (ADR-0387 D7)")
    present = {k for *_, k in agent_workloads}
    for key in sorted(set(baseline) - uncovered):
        why = "is now covered by an Egress policy" if key in present else "is no longer an agent-plane workload"
        findings.append(f"{BASELINE.relative_to(REPO)}: stale entry {key} ({baseline[key]}) {why} — remove it")

    broker_ns = {ns for ns, _ in broker_pods}
    broker_seen = False
    for path, doc, ns in policies:
        meta = doc.get("metadata") or {}
        name = meta.get("name")
        sel = (doc.get("spec") or {}).get("podSelector")
        hits_other = any(pns == ns and _selects(sel, labels) for pns, labels in other_pods)
        hits_broker = any(pns == ns and _selects(sel, labels) for pns, labels in broker_pods)
        is_broker = path.startswith(BROKER_DIR) and name == BROKER_EGRESS
        if not (hits_other or hits_broker or is_broker):
            continue
        try:
            rules = _internet_rules(doc)
            # Every policy selecting the broker, every rule: policies are additive, so one extra
            # rule anywhere reopens what the broker policy's except closed.
            leaked = _forbidden_overlap(doc) if (hits_broker or is_broker) else []
        except PolicyError as e:
            findings.append(f"{path}: {ns}/{name}: {e}")
            continue
        if leaked:
            findings.append(f"{path}: {ns}/{name} selects the broker and lets it reach forbidden range(s) {leaked}")
        declared = None
        decl_entry = DECLARED_EXTERNAL_EGRESS.get((posixpath.dirname(path), ns, name))
        if decl_entry is not None and not is_broker and not hits_broker:
            d_wl, d_mod, d_file = decl_entry
            # EVERY workload the selector matches, agent-plane or not: a foreign pod wearing the
            # watcher's label would otherwise inherit the exemption unseen. Exactly one may match,
            # identified by manifest directory, metadata.name and image module.
            selected = [f"{wns}/{wn} {','.join(sorted(wm)) or '-'} ({posixpath.dirname(wp)})"
                        for wp, wn, wns, wlabels, wm in all_workloads if wns == ns and _selects(sel, wlabels)]
            ghosts = [f"{up}: {uk}/{un}" for up, uk, un, ul in unresolved_pods if _selects(sel, ul)]
            if ghosts:
                findings.append(f"{path}: {ns}/{name} is a declared external-egress policy and its selector matches "
                                f"{ghosts}, whose namespace cannot be resolved — it might be {ns} and inherit the exemption")
            if ((sel or {}).get("matchExpressions")
                    or ((sel or {}).get("matchLabels") or {}).get("app.kubernetes.io/name") != d_wl):
                findings.append(f"{path}: {ns}/{name} is a declared external-egress policy and must select by "
                                f"matchLabels app.kubernetes.io/name: {d_wl} only, not {sel!r}")
            elif selected != [f"{ns}/{d_wl} {d_mod} ({posixpath.dirname(path)})"]:
                findings.append(f"{path}: {ns}/{name} is declared for {ns}/{d_wl} ({d_mod}) but selects "
                                f"{selected} — the exemption covers that one workload only")
            else:
                try:
                    declared = frozenset(ipaddress.ip_network(c) for c in allowlist_loader(d_file))
                except AllowlistError as e:
                    findings.append(f"{path}: {ns}/{name} declared egress allowlist unusable — {e}")
                    continue
        if declared is not None:
            for nets, ports, open_to in rules:
                if open_to:
                    findings.append(f"{path}: {ns}/{name} has an egress rule with no `to` — every destination")
                    continue
                if _port_set(ports) != {("TCP", 443)}:
                    findings.append(f"{path}: {ns}/{name} declared external egress must be exactly TCP 443, got {ports or 'all ports'}")
                wide = [str(n) for n in nets if n not in declared]
                if wide:
                    findings.append(f"{path}: {ns}/{name} reaches {wide}, not members of its declared allowlist "
                                    f"{d_file.name} (DECLARED_EXTERNAL_EGRESS, ADR-0387 D7)")
            continue
        if not is_broker:
            if rules:
                findings.append(
                    f"{path}: NetworkPolicy {ns}/{name} gives agent-plane pods internet egress — "
                    f"only {BROKER_EGRESS} in {BROKER_DIR} may (ADR-0387 D7)"
                )
            continue
        broker_seen = True
        # Identity: the broker's policy must select the broker and nothing else.
        match_labels = (sel or {}).get("matchLabels") or {}
        if ns not in broker_ns:
            findings.append(f"{path}: {name} is in namespace {ns}, the broker runs in {sorted(broker_ns)}")
        if match_labels.get("app.kubernetes.io/name") != BROKER or (sel or {}).get("matchExpressions"):
            findings.append(f"{path}: {name} must select by matchLabels including app.kubernetes.io/name: {BROKER}, not {sel!r}")
        if not hits_broker:
            findings.append(f"{path}: {name} selects no identified broker workload")
        if any(pns == ns and _selects(sel, labels) for pns, labels in all_other_pods):
            findings.append(f"{path}: {name} also selects a workload that is not the broker — internet egress would reach it")
        if not _has_egress_type(doc):
            findings.append(f"{path}: {name} does not list Egress in policyTypes")
        if not rules:
            findings.append(f"{path}: {name} has no internet egress rule — the broker cannot fetch")
        for _nets, ports, open_to in rules:
            if open_to:
                findings.append(f"{path}: {name} has an egress rule with no `to` — every destination, no except")
                continue
            got = _port_set(ports)
            if got != {("TCP", 443)}:
                findings.append(f"{path}: {name} internet egress must be exactly TCP 443 (no endPort), got {ports or 'all ports'}")
    if broker_pods and not broker_seen:
        findings.append(f"{BROKER} is deployed but {BROKER_DIR} declares no NetworkPolicy {BROKER_EGRESS}")
    findings += _exemption_structure_findings(docs_by_path)
    findings += _remote_kustomize_findings(docs_by_path)
    findings += _argo_kind_findings(docs_by_path)
    findings += _unmodelled_key_findings(docs_by_path)
    findings += _source_findings(docs_by_path)
    findings += _kustomize_input_findings(docs_by_path)
    findings += _tree_findings(tree)
    findings += _kustomize_exempt_name_findings(docs_by_path, read_text)
    findings += _exemption_namespace_findings(docs_by_path, kns)
    return findings


THIS_REPO = "jiraska/open-bank-oss"
# Exact canonical forms only (host + path case-insensitive); anything else is NOT this repo.
_THIS_REPO_URL = re.compile(r"(?:https://github\.com/|git@github\.com:)jiraska/open-bank-oss(?:\.git)?", re.I)
_HOSTLIKE = re.compile(r"^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(:\d+)?/")


def _is_this_repo(url) -> bool:
    return isinstance(url, str) and _THIS_REPO_URL.fullmatch(url) is not None


def _is_remote_ref(ref: str) -> bool:
    """A kustomize ref that is fetched rather than read from this checkout: a URL scheme, an scp-
    style git@ address, a ?ref= query, or a host-like first segment (github.com/...)."""
    return ("://" in ref or ref.startswith("git@") or "?ref=" in ref or "?version=" in ref
            or _HOSTLIKE.match(ref) is not None)


def _app_sources(doc: dict) -> list[dict]:
    spec = doc.get("spec") if isinstance(doc.get("spec"), dict) else {}
    return [x for x in [spec.get("source")] + list(spec.get("sources") or []) if isinstance(x, dict)]


def _app_dest_ns(doc: dict):
    spec = doc.get("spec") if isinstance(doc.get("spec"), dict) else {}
    dest = spec.get("destination") if isinstance(spec.get("destination"), dict) else {}
    return dest.get("namespace")


def _exemption_structure_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    """STRUCTURAL rule for every declared external-egress component directory (fail closed).
    The pod-level checks above judge rendered manifests; these rules keep the rendering itself
    trivial, so what the gate reads is what Argo applies:
      (a) the dir holds only plain manifests: no kustomization file, no manifests in subdirs;
      (b) EXACTLY ONE Argo Application sources it: path == dir, repoURL == this repo,
          destination.namespace == the exempt namespace, no kustomize/helm/plugin block, no
          directory options except recurse false/absent;
      (c) no other Application or kustomization references the dir, a recursive parent of it,
          or it through a remote URL to this repo;
      (d) no other Application or kustomization targets the exempt namespace;
      (e) no remote kustomize ref anywhere under gitops (_remote_kustomize_findings)."""
    findings: list[str] = []
    apps = [(path, doc) for path, docs in sorted(docs_by_path.items()) for doc in docs or []
            if isinstance(doc, dict) and doc.get("kind") == "Application"
            and str(doc.get("apiVersion", "")).startswith("argoproj.io/")]
    kusts = [(path, doc) for path, docs in sorted(docs_by_path.items()) for doc in docs or []
             if posixpath.basename(path) in KUSTOMIZATION_FILES and isinstance(doc, dict)]
    for (d_dir, d_ns, _name), _v in DECLARED_EXTERNAL_EGRESS.items():
        present = (any(p.startswith(d_dir + "/") for p in docs_by_path)
                   or any(_app_dest_ns(a) == d_ns for _p, a in apps)
                   or any(d_dir in str(src.get("path", "")) for _p, a in apps for src in _app_sources(a)))
        if not present:
            continue  # no such component at all: nothing is exempted
        # (a)
        for p in docs_by_path:
            if not p.startswith(d_dir + "/"):
                continue
            if posixpath.basename(p) in KUSTOMIZATION_FILES:
                findings.append(f"{p}: (a) exemption component {d_dir} must hold only plain manifests — no kustomization")
            elif posixpath.dirname(p) != d_dir:
                findings.append(f"{p}: (a) exemption component {d_dir} must not have manifests in subdirectories")
            if any(not isinstance(doc, dict) for doc in docs_by_path[p] or []):
                findings.append(f"{p}: (a) exemption component {d_dir} holds a document that is not a mapping")
        # (b) + (c) + (d)
        bound = []
        for path, a in apps:
            name = (a.get("metadata") or {}).get("name") if isinstance(a.get("metadata"), dict) else None
            srcs = _app_sources(a)
            refs_dir = []
            for src in srcs:
                sp = src.get("path")
                if not isinstance(sp, str):
                    continue
                sp = posixpath.normpath(sp.strip("/"))
                directory = src.get("directory") if isinstance(src.get("directory"), dict) else {}
                if sp == d_dir:
                    refs_dir.append(src)
                elif d_dir.startswith(sp + "/") and directory.get("recurse"):
                    findings.append(f"{path}: (c) Application {name} recursively sources {sp}, a parent of the "
                                    f"exemption component {d_dir}")
            if refs_dir:
                src = refs_dir[0]
                directory = src.get("directory")
                problems = []
                if len(refs_dir) != 1 or len(srcs) != 1:
                    problems.append("must have exactly one source")
                if not _is_this_repo(src.get("repoURL")):
                    problems.append(f"repoURL {src.get('repoURL')!r} is not this repository")
                if _app_dest_ns(a) != d_ns:
                    problems.append(f"destination.namespace {_app_dest_ns(a)!r} != {d_ns}")
                if "helm" in src:  # kustomize/plugin are rejected on every Application (APP_SOURCE_KEYS)
                    problems.append("source has a helm block")
                if directory is not None and (not isinstance(directory, dict)
                                              or set(directory) - {"recurse"} or directory.get("recurse")):
                    problems.append(f"directory options {directory!r} (only recurse: false allowed)")
                if problems:
                    findings.append(f"{path}: (b) Application {name} sources the exemption component {d_dir} but "
                                    + "; ".join(problems))
                bound.append((path, name))
            elif _app_dest_ns(a) == d_ns:
                findings.append(f"{path}: (d) Application {name} targets the exempt namespace {d_ns} but is not "
                                f"the one Application binding {d_dir}")
        if len(bound) != 1:
            findings.append(f"(b) exactly one Argo Application must source {d_dir} into {d_ns}; found "
                            f"{[f'{p}:{n}' for p, n in bound] or 'none'}")
        # kustomizations: (c) references, (d) namespace, (e) remote refs into the exempt namespace
        for path, k in kusts:
            kdir = posixpath.dirname(path)
            if k.get("namespace") == d_ns:
                findings.append(f"{path}: (d) kustomization sets namespace {d_ns}, the exempt namespace")
            for ref in _kustomization_refs(k, keep_remote=True):
                if _is_remote_ref(ref):
                    continue  # every remote ref is judged by _remote_kustomize_findings
                tgt = posixpath.normpath(posixpath.join(kdir, ref))
                if tgt == d_dir or tgt.startswith(d_dir + "/"):
                    findings.append(f"{path}: (c) kustomization references {ref} inside the exemption "
                                    f"component {d_dir}")
    return findings


# Remote kustomize refs are not judged by URL (encoding and dot segments defeat any matcher of
# "is this our repo"): ANY remote ref in ANY kustomization under gitops is a finding unless it is
# listed here verbatim. Measured 2026-12-18: the tree carries none, so the list is empty.
KUSTOMIZE_REMOTE_ALLOWLIST: frozenset[str] = frozenset()


def _remote_kustomize_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    findings = []
    for path, docs in sorted(docs_by_path.items()):
        if posixpath.basename(path) not in KUSTOMIZATION_FILES:
            continue
        for doc in docs or []:
            for ref in _kustomization_refs(doc, keep_remote=True):
                if _is_remote_ref(ref) and ref not in KUSTOMIZE_REMOTE_ALLOWLIST:
                    findings.append(f"{path}: (e) remote kustomize ref {ref!r} is not in KUSTOMIZE_REMOTE_ALLOWLIST "
                                    f"— remote content is not judged by this gate")
    return findings


# argoproj.io kinds that cannot create Applications. Anything else (ApplicationSet above all) is a
# finding: the Applications it generates exist only in the cluster, where this gate cannot read them.
ARGO_KINDS = {"Application", "AppProject", "Rollout", "AnalysisTemplate", "ClusterAnalysisTemplate",
              "AnalysisRun", "Experiment"}


def _argo_kind_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    """No Application without destination.namespace (all 122 had one on 2026-12-18, so there is no
    baseline) and no argoproj.io kind outside ARGO_KINDS."""
    findings = []
    for path, docs in sorted(docs_by_path.items()):
        for doc in docs or []:
            if not isinstance(doc, dict) or not str(doc.get("apiVersion", "")).startswith("argoproj.io/"):
                continue
            kind = doc.get("kind")
            name = doc["metadata"].get("name") if isinstance(doc.get("metadata"), dict) else None
            if kind not in ARGO_KINDS:
                findings.append(f"{path}: argoproj.io kind {kind}/{name} is not allowed under gitops — it can "
                                f"generate Applications this gate cannot read")
            elif kind == "Application":
                ns = _app_dest_ns(doc)
                if not isinstance(ns, str) or not ns:
                    findings.append(f"{path}: Application {name} has no destination.namespace — where its "
                                    f"unnamespaced manifests land cannot be judged")
    return findings


# Closed vocabularies, derived from the tree on 2026-12-18 (22 kustomizations, 123 Applications).
# A feature this gate does not model can rename, relabel or re-home a pod after the manifests were
# judged (replacements, vars, helmCharts, labels, generators, source.kustomize, source.plugin, ...),
# so an unknown KEY is a finding rather than one more deny case. Extend only together with code
# that judges the new key.
KUSTOMIZATION_KEYS = {"apiVersion", "kind", "resources", "components", "namespace", "patches", "openapi"}
APP_KEYS = {"apiVersion", "kind", "metadata", "spec"}  # not `operation`: it can sync another source
APP_SPEC_KEYS = {"project", "source", "sources", "destination", "syncPolicy", "ignoreDifferences"}
# `helm` is the accepted residual described in the header (#19244).
APP_SOURCE_KEYS = {"repoURL", "targetRevision", "path", "directory", "chart", "helm"}
APP_DIRECTORY_KEYS = {"recurse", "include", "exclude"}  # not `jsonnet`: it evaluates code
JSON_PATCH_OPS = {"add", "replace", "remove", "test"}  # not copy/move: they take a value from the object
GITOPS_DIR = "openbank-infra/gitops"
# Exact this-repo sources outside gitops/ on main: (name, path, targetRevision, namespace).
# ADR-0358: each pin is a verbatim copy of the corresponding reviewed component plus its
# image override; check-deploy-pin-branch.py verifies that contract and the allowed image.
APP_SOURCE_EXCEPTIONS = {("admin-ui", "pins/admin-ui", "deploy/sandbox", "admin-ui"),
                         ("pyrra-runtime", "pins/pyrra", "deploy/sandbox", "observability"),
                         ("presidio-analyzer-runtime", "pins/presidio-analyzer", "deploy/sandbox", "ai-platform"),
                         ("presidio-anonymizer-runtime", "pins/presidio-anonymizer", "deploy/sandbox", "ai-platform"),
                         ("apicurio-runtime", "pins/apicurio-runtime", "deploy/sandbox", "messaging")}
# Non-manifests an exemption component may hold: exact paths. Argo's directory source applies only
# yaml/yml/json/jsonnet, and the OPA bundle generator must live beside the bundle it writes.
EXEMPTION_DIR_NON_MANIFESTS = {
    "openbank-infra/gitops/components/regulatory-obligations-watcher/gen-regulatory-obligations-watcher-opa-bundle.sh",
}


def _source_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    """Every Application source is either a directory this gate reads (this repository, main,
    under gitops) or a remote Helm chart (the residual, #19244). A remote plain-git directory,
    another revision or another directory of this repository would be applied unjudged."""
    findings = []
    for path, docs in sorted(docs_by_path.items()):
        for doc in docs or []:
            if not (isinstance(doc, dict) and doc.get("kind") == "Application"
                    and str(doc.get("apiVersion", "")).startswith("argoproj.io/")):
                continue
            name = doc["metadata"].get("name") if isinstance(doc.get("metadata"), dict) else None
            for src in _app_sources(doc):
                if any(n in x for x in _strings(src.get("helm")) for n in _exempt_names()):
                    findings.append(f"{path}: Application {name} helm block names an exemption — chart values "
                                    f"could place an object there")
                directory = src.get("directory")
                if directory is not None and not isinstance(directory, dict):
                    findings.append(f"{path}: Application {name} source directory is not a mapping")
                for k in sorted(set(map(str, directory)) - APP_DIRECTORY_KEYS if isinstance(directory, dict) else ()):
                    findings.append(f"{path}: Application {name} directory key `{k}` is not in APP_DIRECTORY_KEYS")
                if not _is_this_repo(src.get("repoURL")):
                    if not src.get("chart") or "path" in src:
                        findings.append(f"{path}: Application {name} sources {src.get('repoURL')!r} without being a "
                                        f"Helm chart (`chart`, no `path`) — a remote directory is unjudged")
                    continue
                sp, rev = src.get("path"), src.get("targetRevision")
                if (name, sp, rev, _app_dest_ns(doc)) in APP_SOURCE_EXCEPTIONS and not {"chart", "helm"} & set(src):
                    continue
                if (not isinstance(sp, str) or not posixpath.normpath(sp.strip("/")).startswith(GITOPS_DIR + "/")
                        or rev != "main" or {"chart", "helm"} & set(src)):
                    findings.append(f"{path}: Application {name} sources this repository at path {sp!r}, revision "
                                    f"{rev!r} — only a plain directory under {GITOPS_DIR}/ on main is judged here")
    return findings


def _kustomize_input_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    """Every local resource/component must be a document set this gate read, whatever the file is
    called (kustomize loads any extension and any directory of the repository). A kustomization with
    `patches` must not reach an Application, directly or through a base: the patch could re-source
    it after _source_findings judged it."""
    def target(path: str, ref: str) -> tuple[str, str | None]:
        tgt = posixpath.normpath(posixpath.join(posixpath.dirname(path), ref))
        return tgt, next((posixpath.join(tgt, k) for k in sorted(KUSTOMIZATION_FILES)
                          if posixpath.join(tgt, k) in docs_by_path), None)

    def closure(path: str, seen: set[str]) -> tuple[bool, bool]:
        """(some kustomization in the build has patches, the build contains an Application). Both are
        transitive: a Component's patches apply to the resources of whoever includes it."""
        if path in seen:
            return False, False
        seen.add(path)
        patched = has_app = False
        for doc in docs_by_path.get(path) or []:
            patched |= isinstance(doc, dict) and bool(doc.get("patches"))
            for ref in _kustomization_refs(doc, keys=("resources", "components")):
                tgt, nested = target(path, ref)
                if nested:
                    sub = closure(nested, seen)
                    patched, has_app = patched or sub[0], has_app or sub[1]
                else:
                    has_app |= any(isinstance(d, dict) and d.get("kind") == "Application"
                                   for d in docs_by_path.get(tgt) or [])
        return patched, has_app

    findings = []
    for path, docs in sorted(docs_by_path.items()):
        if posixpath.basename(path) not in KUSTOMIZATION_FILES:
            continue
        for doc in docs or []:
            for ref in _kustomization_refs(doc, keys=("resources", "components")):
                tgt, nested = target(path, ref)
                if nested is None and docs_by_path.get(tgt) is None:
                    findings.append(f"{path}: kustomize input {ref} is not a manifest this gate reads")
        if all(closure(path, set())):
            findings.append(f"{path}: patches a set that contains an Argo Application — the patch could "
                            f"change its source unseen")
    return findings


def _tree_findings(tree) -> list[str]:
    """What the file NAMES alone decide. `tree` is (path, "file" | "dir" | "symlink")."""
    findings = []
    for p, typ in sorted(tree):
        base = posixpath.basename(p)
        if p == ".gitmodules":
            findings.append(f"{p}: Argo checks out submodules, whose manifests this gate cannot read")
        elif typ == "symlink":
            findings.append(f"{p}: symlinks are not allowed under gitops — a symlinked directory is not read here")
        elif typ == "file" and base.endswith((".jsonnet", ".libsonnet")):
            findings.append(f"{p}: jsonnet is evaluated by Argo, not by this gate")
        elif typ == "file" and base in ("Chart.yaml", "Chart.yml"):
            findings.append(f"{p}: a local Helm chart is rendered by Argo, not by this gate")
        elif typ == "file" and base.startswith(".argocd-source"):
            findings.append(f"{p}: {base} overrides an Application's source parameters from the repository")
        for d_dir, _ns, _name in DECLARED_EXTERNAL_EGRESS:
            if p.startswith(d_dir + "/") and p not in EXEMPTION_DIR_NON_MANIFESTS and (
                    typ != "file" or not base.endswith((".yaml", ".yml"))):
                findings.append(f"{p}: (a) exemption component {d_dir} may hold only regular .yaml/.yml files")
    return findings


def _unmodelled_key_findings(docs_by_path: dict[str, list[dict] | None]) -> list[str]:
    findings = []
    for path, docs in sorted(docs_by_path.items()):
        for doc in docs or []:
            if not isinstance(doc, dict):
                continue
            if posixpath.basename(path) in KUSTOMIZATION_FILES:
                for k in sorted(set(map(str, doc)) - KUSTOMIZATION_KEYS):
                    findings.append(f"{path}: kustomization key `{k}` is not in KUSTOMIZATION_KEYS — this gate "
                                    f"does not model what it changes")
            elif doc.get("kind") == "Application" and str(doc.get("apiVersion", "")).startswith("argoproj.io/"):
                name = doc["metadata"].get("name") if isinstance(doc.get("metadata"), dict) else None
                spec = doc.get("spec") if isinstance(doc.get("spec"), dict) else {}
                for k in sorted(set(map(str, doc)) - APP_KEYS):
                    findings.append(f"{path}: Application {name} top-level key `{k}` is not in APP_KEYS")
                for k in sorted(set(map(str, spec)) - APP_SPEC_KEYS):
                    findings.append(f"{path}: Application {name} spec key `{k}` is not in APP_SPEC_KEYS")
                for src in _app_sources(doc):
                    for k in sorted(set(map(str, src)) - APP_SOURCE_KEYS):
                        findings.append(f"{path}: Application {name} source key `{k}` is not in APP_SOURCE_KEYS — "
                                        f"it can change what is applied after this gate judged it")
    return findings


def _strings(obj):
    """Every string in obj, keys included; a string that is itself YAML (an inline patch) is parsed
    too, so an escape inside it cannot hide a name."""
    if isinstance(obj, dict):
        for k, v in obj.items():
            yield from _strings(k)
            yield from _strings(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _strings(v)
    elif isinstance(obj, str):
        yield obj
        if "\n" in obj or ":" in obj:
            try:
                inner = [d for d in gatelib.loads_all(obj) if isinstance(d, (dict, list))]
            except Exception:  # noqa: BLE001 -- not YAML: the raw string was already yielded
                inner = []
            for d in inner:
                yield from _strings(d)


def _bad_patch_ops(objs) -> list[str]:
    """JSON 6902 ops outside JSON_PATCH_OPS. `copy`/`move` would lift the exempt name out of an
    annotation or ConfigMap value that is harmless where it stands."""
    ops = [x.get("op") for o in objs if isinstance(o, list) for x in o if isinstance(x, dict)]
    return sorted({str(o) for o in ops} - JSON_PATCH_OPS)


def _kustomize_exempt_name_findings(docs_by_path: dict[str, list[dict] | None], read_text) -> list[str]:
    """No kustomization, inline patch or file referenced by `patches` may name an exempt
    namespace or workload: it could move or relabel a pod into the exemption after rendering.
    `resources` are excluded — they are manifests, judged as such (the fetch broker's own ingress
    policy names the watcher as a peer). read_text(path) supplies files that are not mappings
    (a JSON 6902 patch is a list, dropped by _gitops_docs); an unreadable one is a finding."""
    names = _exempt_names()

    def hits(objs) -> list[str]:
        return sorted({n for x in _strings(objs) for n in names if n in x})

    findings = []
    for path, docs in sorted(docs_by_path.items()):
        if posixpath.basename(path) not in KUSTOMIZATION_FILES:
            continue
        for doc in docs or []:
            if hits(doc):
                findings.append(f"{path}: kustomization names the exempt {hits(doc)} — it could patch a "
                                f"workload into the exemption")
            for entry in doc.get("patches") or [] if isinstance(doc, dict) else []:
                if not isinstance(entry, dict) or "patch" not in entry:
                    continue
                try:
                    inline = list(gatelib.loads_all(str(entry["patch"])))
                except Exception:  # noqa: BLE001
                    findings.append(f"{path}: an inline patch cannot be parsed — cannot be cleared")
                    continue
                if _bad_patch_ops(inline):
                    findings.append(f"{path}: inline patch uses JSON patch op {_bad_patch_ops(inline)}, not in JSON_PATCH_OPS")
            for ref in _kustomization_refs(doc, keys=("patches",)):
                tgt = posixpath.normpath(posixpath.join(posixpath.dirname(path), ref))
                if tgt.startswith("/") or tgt == ".." or tgt.startswith("../"):
                    findings.append(f"{path}: patch path {ref} points outside the repository")
                    continue
                objs = docs_by_path.get(tgt)
                if read_text is not None:
                    try:
                        objs = list(gatelib.loads_all(read_text(tgt)))
                    except Exception:  # noqa: BLE001 -- missing or unparseable: fail closed below
                        objs = None
                if objs is None:
                    findings.append(f"{path}: referenced patch file {tgt} cannot be read — cannot be cleared")
                elif _bad_patch_ops(objs):
                    findings.append(f"{path}: referenced patch file {tgt} uses JSON patch op {_bad_patch_ops(objs)}, "
                                    f"not in JSON_PATCH_OPS")
                elif hits(objs):
                    findings.append(f"{path}: referenced patch file {tgt} names the exempt {hits(objs)} — it "
                                    f"could patch a workload into the exemption")
    return findings


def _kustomization_refs(doc, keep_remote: bool = False, keys=None) -> list[str]:
    """Paths a kustomization pulls in. Every other path-bearing key is rejected outright by
    KUSTOMIZATION_KEYS."""
    if not isinstance(doc, dict):
        return []
    refs: list[str] = []
    for key in keys or ("resources", "components", "patches"):
        for e in doc.get(key) or []:
            if isinstance(e, str):
                refs.append(e)
            elif isinstance(e, dict) and isinstance(e.get("path"), str):
                refs.append(e["path"])
    return refs if keep_remote else [r for r in refs if not _is_remote_ref(r)]


def _exemption_namespace_findings(docs_by_path: dict[str, list[dict] | None], kns: dict[str, str]) -> list[str]:
    """Fail-closed kind allowlist + exempt-label scan for every namespace holding a declared
    external-egress exemption (see EXEMPTION_NAMESPACE_KINDS)."""
    findings: list[str] = []
    for (d_dir, d_ns, d_name), (d_wl, _mod, _file) in DECLARED_EXTERNAL_EGRESS.items():
        allowed = EXEMPTION_NAMESPACE_KINDS.get(d_ns)
        if allowed is None:
            findings.append(f"DECLARED_EXTERNAL_EGRESS {d_ns}/{d_name} has no EXEMPTION_NAMESPACE_KINDS entry")
            continue
        match = {"app.kubernetes.io/name": d_wl}
        for path, docs in sorted(docs_by_path.items()):
            in_dir = posixpath.dirname(path) == d_dir or path.startswith(d_dir + "/")
            if posixpath.basename(path) in KUSTOMIZATION_FILES:
                continue  # judged structurally by _exemption_structure_findings
            for doc in docs or []:
                if not isinstance(doc, dict) or doc.get("kind") == "Namespace":
                    continue
                meta = doc.get("metadata") if isinstance(doc.get("metadata"), dict) else {}
                rns = _resolve_ns(path, meta, kns)
                if rns is None:
                    kind, name = str(doc.get("kind") or ""), meta.get("name")
                    if in_dir:
                        findings.append(f"{path}: {kind or '?'}/{name} sits in the exemption component {d_dir} "
                                        f"but its namespace cannot be resolved (no metadata.namespace, "
                                        f"kustomization or Argo destination) — fail closed")
                    elif any(True for _ in _label_positions(doc, match)):
                        findings.append(f"{path}: {kind or '?'}/{name} carries the exempt label {match} and its "
                                        f"namespace cannot be resolved — it might land in {d_ns}")
                    continue
                # An explicit metadata.namespace counts even under a kustomization that would override
                # it: an Application may source this directory without that kustomization.
                if d_ns not in (rns, meta.get("namespace")):
                    continue
                kind, name = str(doc.get("kind") or ""), meta.get("name")
                gk = (_group(doc.get("apiVersion")), kind)
                if gk not in allowed:
                    findings.append(f"{path}: {doc.get('apiVersion')}/{kind or '?'} {name} is not an allowed kind in "
                                    f"{d_ns}, which holds a declared external-egress exemption (fail closed: an "
                                    f"operator CR could create pods wearing {match}) — EXEMPTION_NAMESPACE_KINDS")
                    continue
                if kind == "NetworkPolicy" or (kind == "Deployment" and name == d_wl
                                               and posixpath.dirname(path) == d_dir):
                    continue
                ok = EXEMPTION_LABEL_POSITIONS.get(kind, set())
                bad = [p for p in _label_positions(doc, match) if p not in ok]
                if bad:
                    findings.append(f"{path}: {kind}/{name} in {d_ns} carries the exempt label {match} at {bad} — "
                                    f"only the bound workload may (pods made from it would inherit GitHub egress)")
    return findings


def _exempt_names() -> set[str]:
    return {n for (_d, ns, _p), (wl_, _m, _f) in DECLARED_EXTERNAL_EGRESS.items() for n in (ns, wl_)}


def _json_docs(text: str) -> list | None:
    """Kubernetes objects in a .json file. Argo applies *.json from a directory source and kustomize
    takes it as a resource. A file that is no Kubernetes object (a realm template, an OpenAPI
    schema) yields []; one that does not parse yields None (a finding) only when it names an
    exemption — it cannot be applied, but it cannot be cleared either."""
    try:
        doc = json.loads(text)
    except ValueError:
        try:
            docs = gatelib.loads_all(text)  # kustomize reads .json with its YAML parser
        except Exception:  # noqa: BLE001
            return None if any(n in text for n in _exempt_names()) else []
    else:
        docs = doc if isinstance(doc, list) else [doc]
    return [d for d in docs if isinstance(d, dict) and "apiVersion" in d and "kind" in d]


def _yaml_docs(rel: str, text: str) -> list | None:
    """Mappings only, except in an exemption component, where any other non-empty document is kept
    so that _exemption_structure_findings can reject it."""
    try:
        docs = gatelib.loads_all(text)
    except Exception:  # noqa: BLE001 — reported by evaluate_network
        return None
    keep = any(rel.startswith(d + "/") for d, _ns, _p in DECLARED_EXTERNAL_EGRESS)
    return [d for d in docs if isinstance(d, dict) or (keep and d is not None)]


def _gitops_docs() -> dict[str, list[dict] | None]:
    """path -> documents, or None when the file does not parse (a finding, fail closed)."""
    out: dict[str, list[dict] | None] = {}
    if not GITOPS.is_dir():
        return out
    for pattern in ("*.yaml", "*.yml", "Kustomization"):
        for p in gatelib.rglob(GITOPS, pattern):
            if p.is_file():
                rel = str(p.relative_to(REPO))
                out[rel] = _yaml_docs(rel, gatelib.read_text(p, errors="replace"))
    for p in gatelib.rglob(GITOPS, "*.json"):
        docs = _json_docs(gatelib.read_text(p, errors="replace"))
        if docs is None or docs:
            out[str(p.relative_to(REPO))] = docs
    return out


def _gitops_tree() -> list[tuple[str, str]]:
    """(path, "file" | "dir" | "symlink") of everything under gitops, plus the repo's .gitmodules."""
    out = [(str(p.relative_to(REPO)), "symlink" if p.is_symlink() else "dir" if p.is_dir() else "file")
           for p in gatelib.rglob(GITOPS, "*")]
    if (REPO / ".gitmodules").exists():
        out.append((".gitmodules", "file"))
    return out


def _gitops_files() -> dict[str, str]:
    if not GITOPS.is_dir():
        return {}
    out = {}
    for p in (*gatelib.rglob(GITOPS, "*.yaml"), *gatelib.rglob(GITOPS, "*.yml")):
        text = gatelib.read_text(p, errors="replace")
        if SECRET_NAME in text:
            out[str(p.relative_to(REPO))] = text
    return out


def self_test() -> int:
    def agent(aid, hosts=None, tiers=("read",), resource=RESOURCE, scope=True):
        a = {"id": aid, "tools": {"allow": [{"tier": t, "resources": [resource]} for t in tiers]}}
        if scope:
            a["data_scope"] = {"public_web": {"hosts": hosts}}
        return a

    cases = [
        ("good static + js", [agent("a", ["eur-lex.europa.eu", {"host": "www.cnb.cz", "render": "js"}])], 0),
        ("wildcard", [agent("a", ["*.europa.eu"])], 1),
        ("ip literal", [agent("a", ["10.0.0.1"])], 1),
        ("scheme in host", [agent("a", ["https://cnb.cz"])], 1),
        ("upper case", [agent("a", ["CNB.cz"])], 1),
        ("empty hosts", [agent("a", [])], 1),
        ("missing scope", [agent("a", scope=False)], 1),
        ("write tier", [agent("a", ["cnb.cz"], tiers=("read", "write"))], 1),
        ("execute tier", [agent("a", ["cnb.cz"], tiers=("read", "execute"))], 1),
        ("bad render", [agent("a", [{"host": "cnb.cz", "render": "full"}])], 1),
        ("duplicate", [agent("a", ["cnb.cz", "cnb.cz"])], 1),
        ("dead allowlist", [agent("a", ["cnb.cz"], resource="read.governance")], 1),
        ("no web, no scope", [agent("a", resource="read.governance", scope=False)], 0),
        ("glob read.* grants, no scope", [agent("a", resource="read.*", scope=False)], 1),
        ("glob *.public_web grants, no scope", [agent("a", resource="*.public_web", scope=False)], 1),
        ("glob ** grants, no scope", [agent("a", resource="**", scope=False)], 1),
        ("bare * does not grant (OPA . delimiter)", [agent("a", resource="*", scope=False)], 0),
        ("glob char class grants, no scope", [agent("a", resource="read.[p]ublic_web", scope=False)], 1),
        ("glob negated class grants, no scope", [agent("a", resource="read.[!x]ublic_web", scope=False)], 1),
        ("glob alternation grants, no scope", [agent("a", resource="{read.public_web,x}", scope=False)], 1),
        ("glob backslash escape grants, no scope", [agent("a", resource="read.\\public_web", scope=False)], 1),
        ("trailing newline host", [agent("a", ["cnb.cz\n"])], 1),
        ("cluster-internal host", [agent("a", ["litellm.ai-platform.svc"])], 1),
        ("cluster.local host", [agent("a", ["x.default.svc.cluster.local"])], 1),
        ("localhost host", [agent("a", ["app.localhost"])], 1),
    ]
    failed = 0
    for name, agents, want in cases:
        got = len(evaluate_agents({"agents": agents})[0])
        ok = (got > 0) == (want > 0)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} agents/{name}: findings={got}")

    def dep(name):
        return f"kind: Deployment\nmetadata:\n  name: {name}\nspec:\n  secretName: {SECRET_NAME}\n"

    es = f"kind: ExternalSecret\nmetadata:\n  name: x\nspec:\n  target:\n    name: {SECRET_NAME}\n"
    bdir = BROKER_DIR
    gcases = [
        ("broker only", {bdir + "deployment.yaml": dep(BROKER)}, 0),
        ("externalsecret alone ignored", {"openbank-infra/gitops/x/es.yaml": es}, 0),
        ("second mount", {bdir + "d.yaml": dep(BROKER), "openbank-infra/gitops/components/agent/d.yaml": dep("agent")}, 1),
        ("ES bundled with foreign Deployment", {"openbank-infra/gitops/x/all.yaml": es + "---\n" + dep("agent")}, 1),
        ("path substring is not identity", {f"openbank-infra/gitops/components/not-{BROKER}/d.yaml": dep(BROKER)}, 1),
        ("other workload in broker dir", {bdir + "d.yaml": dep("sidecar-thief")}, 1),
    ]
    for name, files, want in gcases:
        got = len(evaluate_gitops(files))
        ok = (got > 0) == (want > 0)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} gitops/{name}: findings={got}")

    mods = {"openbank-docs-truth-agent", "openbank-regulatory-obligations-watcher", BROKER}

    def wl(name, ns, module):
        return {"apiVersion": "apps/v1", "kind": "Deployment", "metadata": {"name": name, "namespace": ns},
                "spec": {"template": {"metadata": {"labels": {"app.kubernetes.io/name": name}},
                                      "spec": {"containers": [{"image": f"reg.example/{module}:sandbox-1@sha256:ab"}]}}}}

    def np(name, ns, app=None, cidr="0.0.0.0/0", except_=None, port=443):
        ip = {"cidr": cidr}
        if except_ is not None:
            ip["except"] = except_
        sel = {"matchLabels": {"app.kubernetes.io/name": app}} if app else {}
        return {"apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy", "metadata": {"name": name, "namespace": ns},
                "spec": {"podSelector": sel, "policyTypes": ["Egress"],
                         "egress": [{"to": [{"ipBlock": ip}], "ports": [{"protocol": "TCP", "port": port}]}]}}

    full = sorted(REQUIRED_EXCEPT)
    # Hermetic: the declared allowlist file is replaced by a fixture, so the self-test never
    # depends on (or vouches for) the generated file's current content.
    FIX_CIDRS = ("192.30.252.0/22", "140.82.112.0/20", "4.237.22.34/32")

    def fix_loader(_path):
        return FIX_CIDRS

    def broken_loader(path):
        raise AllowlistError(f"{path.name}: no non-empty `cidrs` list")
    (decl_dir, decl_ns, decl_name), = DECLARED_EXTERNAL_EGRESS
    decl_dir += "/"

    def decl(cidrs, port=443, d=decl_dir, ns=decl_ns, sel=None, extra=()):
        w = wl("regulatory-obligations-watcher", ns, "openbank-regulatory-obligations-watcher")
        sel = sel or {"matchLabels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}
        p = {"apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy", "metadata": {"name": decl_name, "namespace": ns},
             "spec": {"podSelector": sel,
                      "policyTypes": ["Egress"],
                      "egress": [{"to": [{"ipBlock": {"cidr": c}} for c in cidrs], "ports": [{"protocol": "TCP", "port": port}]}]}}
        app = {"apiVersion": "argoproj.io/v1alpha1", "kind": "Application",
               "metadata": {"name": "regulatory-obligations-watcher", "namespace": "argocd"},
               "spec": {"source": {"repoURL": "git@github.com:JiRaska/open-bank-oss.git", "path": decl_dir.rstrip("/"),
                                   "targetRevision": "main"},
                        "destination": {"namespace": decl_ns}}}
        return {d + "w.yaml": [w, *extra], d + "np.yaml": [p], "openbank-infra/gitops/apps/rw-bound.yaml": [app]}

    broker_wl = wl(BROKER, "fetch-broker", BROKER)
    good_broker = np(BROKER_EGRESS, "fetch-broker", BROKER, except_=full)
    agent_wl = wl("docs-truth-agent", "docs-truth-agent", "openbank-docs-truth-agent")
    ncases = [
        ("broker egress with all exceptions", {bdir + "w.yaml": [broker_wl], bdir + "np.yaml": [good_broker]}, 0),
        ("broker without the /32 is still covered by 169.254.0.0/16 (effect, not text)", {bdir + "w.yaml": [broker_wl],
                                            bdir + "np.yaml": [np(BROKER_EGRESS, "fetch-broker", BROKER, except_=[c for c in full if c != "169.254.169.254/32"])]}, 0),
        ("broker missing link-local /16 except", {bdir + "w.yaml": [broker_wl],
                                                  bdir + "np.yaml": [np(BROKER_EGRESS, "fetch-broker", BROKER, except_=[c for c in full if c != "169.254.0.0/16"])]}, 1),
        ("broker missing RFC1918 except", {bdir + "w.yaml": [broker_wl],
                                           bdir + "np.yaml": [np(BROKER_EGRESS, "fetch-broker", BROKER, except_=["169.254.0.0/16", "169.254.169.254/32"])]}, 1),
        ("broker no except at all", {bdir + "w.yaml": [broker_wl], bdir + "np.yaml": [np(BROKER_EGRESS, "fetch-broker", BROKER)]}, 1),
        ("broker internet on port 80", {bdir + "w.yaml": [broker_wl],
                                        bdir + "np.yaml": [np(BROKER_EGRESS, "fetch-broker", BROKER, except_=full, port=80)]}, 1),
        ("broker deployed, egress policy absent", {bdir + "w.yaml": [broker_wl]}, 1),
        ("agent pod with internet egress", {"x/w.yaml": [agent_wl],
                                            "x/np.yaml": [np("a-egress", "docs-truth-agent", "docs-truth-agent")]}, 1),
        ("agent ns-wide (empty selector) internet egress", {"x/w.yaml": [agent_wl],
                                                            "x/np.yaml": [np("a-egress", "docs-truth-agent")]}, 1),
        ("agent ::/0 egress", {"x/w.yaml": [agent_wl], "x/np.yaml": [np("a", "docs-truth-agent", cidr="::/0")]}, 1),
        ("agent egress even WITH the exceptions", {"x/w.yaml": [agent_wl],
                                                   "x/np.yaml": [np("a", "docs-truth-agent", except_=full)]}, 1),
        ("broker-named policy outside broker dir", {"x/w.yaml": [agent_wl],
                                                    "x/np.yaml": [np(BROKER_EGRESS, "docs-truth-agent")]}, 1),
        ("non-agent workload internet egress ignored", {"x/w.yaml": [wl("litellm", "ai-platform", "litellm")],
                                                        "x/np.yaml": [np("litellm-egress", "ai-platform", "litellm")]}, 0),
        ("declared external egress inside its CIDRs", decl(FIX_CIDRS[:2]), 0),
        ("declared external egress, one wider range", decl(["140.82.0.0/16"]), 1),
        ("declared external egress on port 80", decl(FIX_CIDRS[:1], port=80), 1),
        ("declared external egress, 0.0.0.0/0", decl(["0.0.0.0/0"]), 1),
        ("declared name in an undeclared directory", decl(FIX_CIDRS[:1], d="openbank-infra/gitops/components/other/"), 1),
        ("declared name in another namespace", decl(FIX_CIDRS[:1], ns="docs-truth-agent"), 1),
        ("declared policy selecting another agent", decl(FIX_CIDRS[:1],
            sel={"matchLabels": {"app.kubernetes.io/name": "docs-truth-agent"}},
            extra=[wl("docs-truth-agent", decl_ns, "openbank-docs-truth-agent"),
                   np("cover", decl_ns, "regulatory-obligations-watcher", cidr="10.0.0.0/8")]), 1),
        ("declared policy also selecting a co-located agent", decl(FIX_CIDRS[:1],
            sel={"matchLabels": {}}, extra=[wl("docs-truth-agent", decl_ns, "openbank-docs-truth-agent")]), 1),
        # The exemption is bound to ONE workload: a foreign (non-agent) pod wearing the watcher's
        # label in the watcher namespace must not inherit GitHub egress.
        ("declared policy also selecting a foreign pod with the watcher label", decl(FIX_CIDRS[:1],
            extra=[{**wl("sidecar-x", decl_ns, "busybox"), "spec": {"template": {"metadata": {"labels":
                    {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                    "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}}}]), 1),
        ("declared policy also selecting a bare Pod with the watcher label", decl(FIX_CIDRS[:1],
            extra=[{"kind": "Pod", "metadata": {"name": "p", "namespace": decl_ns,
                    "labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                    "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}]), 1),
        ("declared policy also selecting a bare ReplicaSet with the watcher label", decl(FIX_CIDRS[:1],
            extra=[{"kind": "ReplicaSet", "metadata": {"name": "rs", "namespace": decl_ns},
                    "spec": {"template": {"metadata": {"labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                                          "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}}}]), 1),
        # Exemption namespace: fail-closed kinds + exempt-label scan.
        ("exemption ns: Strimzi-like CR with nested pod template labels", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "kafka.strimzi.io/v1beta2", "kind": "Kafka", "metadata": {"name": "k", "namespace": decl_ns},
                    "spec": {"kafka": {"template": {"pod": {"metadata": {"labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}}}}}}]), 1),
        ("exemption ns: CRD with spec.podTemplate labels", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "example.io/v1", "kind": "Runner", "metadata": {"name": "r", "namespace": decl_ns},
                    "spec": {"podTemplate": {"metadata": {"labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}}}}]), 1),
        ("exemption ns: unknown kind without the label", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "example.io/v1", "kind": "Widget", "metadata": {"name": "w", "namespace": decl_ns}}]), 1),
        ("exemption ns: CNPG Cluster inheriting the watcher label", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster", "metadata": {"name": "db", "namespace": decl_ns},
                    "spec": {"inheritedMetadata": {"labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}}}]), 1),
        ("exemption ns: ConfigMap whose DATA embeds the label map", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "c", "namespace": decl_ns},
                    "data": {"x": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}}]), 1),
        ("exemption ns: allowed kinds, label only where allowed", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "v1", "kind": "Service", "metadata": {"name": "s", "namespace": decl_ns, "labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                    "spec": {"selector": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}},
                   {"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "c", "namespace": decl_ns, "labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}}},
                   {"apiVersion": "postgresql.cnpg.io/v1", "kind": "Cluster", "metadata": {"name": "db", "namespace": decl_ns},
                    "spec": {"instances": 1}}]), 0),
        ("Deployment whose spec is a list", {"x/d.yaml": [{"apiVersion": "apps/v1", "kind": "Deployment",
            "metadata": {"name": "d", "namespace": "docs-truth-agent"}, "spec": ["x"]}]}, 1),
        ("Deployment whose containers is a string", {"x/d.yaml": [{"apiVersion": "apps/v1", "kind": "Deployment",
            "metadata": {"name": "d", "namespace": "docs-truth-agent"},
            "spec": {"template": {"metadata": {"labels": {"a": "b"}}, "spec": {"containers": "x"}}}}]}, 1),
        ("a List wrapping a watcher-labelled Pod", decl(FIX_CIDRS[:1],
            extra=[{"apiVersion": "v1", "kind": "List", "items": [{"kind": "Pod", "metadata": {"name": "p", "namespace": decl_ns,
                    "labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                    "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}]}]), 1),
        ("bare Pod with an agent image and no egress policy", {"x/p.yaml": [{"kind": "Pod",
            "metadata": {"name": "rogue", "namespace": "docs-truth-agent", "labels": {"app.kubernetes.io/name": "rogue"}},
            "spec": {"containers": [{"image": "reg.example/openbank-docs-truth-agent:1"}]}}]}, 1),
        ("bare Pod whose labels are not a mapping", {"x/p.yaml": [{"kind": "Pod",
            "metadata": {"name": "odd", "namespace": "docs-truth-agent", "labels": ["a"]}, "spec": {}}]}, 1),
        ("ReplicaSet whose template spec is not a mapping", {"x/r.yaml": [{"kind": "ReplicaSet",
            "metadata": {"name": "odd", "namespace": "docs-truth-agent"},
            "spec": {"template": {"metadata": {"labels": {"a": "b"}}, "spec": "x"}}}]}, 1),
        ("declared policy selector matches an unnamespaced labelled workload",
            (lambda d: {**d, "openbank-infra/gitops/components/stray/w.yaml": [{"kind": "Deployment", "metadata": {"name": "stray"},
                "spec": {"template": {"metadata": {"labels": {"app.kubernetes.io/name": "regulatory-obligations-watcher"}},
                                      "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}}}]})(decl(FIX_CIDRS[:1])), 1),
        ("declared policy also selecting the watcher label in another component dir",
            (lambda d: {**d, "openbank-infra/gitops/components/other/w.yaml":
                        [wl("regulatory-obligations-watcher", decl_ns, "openbank-regulatory-obligations-watcher")]})(decl(FIX_CIDRS[:1])), 1),
        ("declared policy by matchExpressions", decl(FIX_CIDRS[:1],
            sel={"matchExpressions": [{"key": "app.kubernetes.io/name", "operator": "Exists"}]}), 1),
        ("declared name in a sub-directory of the declared dir", decl(FIX_CIDRS[:1], d=decl_dir + "sub/"), 1),
        ("declared name in a prefix-sibling dir", decl(FIX_CIDRS[:1], d=decl_dir.rstrip("/") + "-x/"), 1),
        # Membership, not containment: a range inside an allowlisted one is still not a member.
        ("declared external egress, narrower than a member", decl(["140.82.113.0/24"]), 1),
        ("declared external egress, member with an except", (lambda d: (d[decl_dir + "np.yaml"][0]["spec"]["egress"][0]["to"][0]
            ["ipBlock"].__setitem__("except", ["192.30.253.0/24"]), d)[1])(decl(FIX_CIDRS[:1])), 1),
        ("agent pod with a private-only ipBlock", {"x/w.yaml": [agent_wl],
                                                   "x/np.yaml": [np("a", "docs-truth-agent", cidr="10.0.0.0/8")]}, 0),
    ]

    def raw_np(name, ns, sel, egress):
        return {"kind": "NetworkPolicy", "metadata": {"name": name, "namespace": ns},
                "spec": {"podSelector": sel, "policyTypes": ["Egress"], "egress": egress}}

    bsel = {"matchLabels": {"app.kubernetes.io/name": BROKER}}
    asel = {"matchLabels": {"app.kubernetes.io/name": "docs-truth-agent"}}
    t443 = [{"protocol": "TCP", "port": 443}]

    def ipb(cidr, except_=None):
        b = {"cidr": cidr}
        if except_ is not None:
            b["except"] = except_
        return {"ipBlock": b}

    def tagged(w):
        """A copy of workload w whose pods also carry part-of=fetch-broker."""
        w = json.loads(json.dumps(w))
        w["spec"]["template"]["metadata"]["labels"]["app.kubernetes.io/part-of"] = "fetch-broker"
        return w

    awl = {"x/w.yaml": [agent_wl]}

    def nons(w):
        w = json.loads(json.dumps(w))
        del w["metadata"]["namespace"]
        return w
    bwl = {bdir + "w.yaml": [broker_wl]}
    ncases += [
        # 1. a rule with no `to` admits every destination
        ("agent egress rule with no `to`", {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"ports": t443}])]}, 1),
        ("agent egress rule with empty `to`", {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"to": []}])]}, 1),
        ("broker egress rule with no `to`", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel, [{"ports": t443}])]}, 1),
        ("agent namespaceSelector {} is in-cluster, not internet",
         {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"to": [{"namespaceSelector": {}}]}])]}, 0),
        # 2. CIDRs are parsed, not string-compared
        ("agent 0.0.0.0/1 + 128.0.0.0/1", {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel,
                                                                        [{"to": [ipb("0.0.0.0/1"), ipb("128.0.0.0/1")], "ports": t443}])]}, 1),
        ("agent 8.0.0.0/7", {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"to": [ipb("8.0.0.0/7")], "ports": t443}])]}, 1),
        ("agent IPv6 2000::/3", {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"to": [ipb("2000::/3")], "ports": t443}])]}, 1),
        ("agent 0.0.0.0/0 minus everything public is still internet",
         {**awl, "x/np.yaml": [raw_np("a", "docs-truth-agent", asel, [{"to": [ipb("0.0.0.0/0", ["10.0.0.0/8"])], "ports": t443}])]}, 1),
        ("broker split /1 halves without excepts", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                                    [{"to": [ipb("0.0.0.0/1"), ipb("128.0.0.0/1", full)], "ports": t443}])]}, 1),
        ("broker split /1 halves, both excepted", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                                   [{"to": [ipb("0.0.0.0/1", ["10.0.0.0/8", "0.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8"]),
                                                                                             ipb("128.0.0.0/1", ["172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16"])], "ports": t443}])]}, 0),
        ("broker unparseable cidr", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel, [{"to": [ipb("not-a-cidr")], "ports": t443}])]}, 1),
        # 3. broker identity
        ("broker policy in another namespace", {**bwl, **awl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "docs-truth-agent", {}, [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        ("broker policy with empty podSelector", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", {}, [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        ("broker policy also selects a co-located agent",
         {**bwl, "x/w2.yaml": [wl("docs-truth-agent", "fetch-broker", "openbank-docs-truth-agent")],
          bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", {"matchLabels": {"app.kubernetes.io/part-of": "fetch-broker"}},
                                    [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        ("broker policy by matchExpressions", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker",
                                                                                {"matchExpressions": [{"key": "x", "operator": "Exists"}]},
                                                                                [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        # 4. ports
        ("broker endPort range", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                  [{"to": [ipb("0.0.0.0/0", full)], "ports": [{"protocol": "TCP", "port": 443, "endPort": 65535}]}])]}, 1),
        ("broker 443 plus 80", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                [{"to": [ipb("0.0.0.0/0", full)], "ports": t443 + [{"protocol": "TCP", "port": 80}]}])]}, 1),
        ("broker no ports (= all ports)", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel, [{"to": [ipb("0.0.0.0/0", full)]}])]}, 1),
        ("broker UDP 443", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                            [{"to": [ipb("0.0.0.0/0", full)], "ports": [{"protocol": "UDP", "port": 443}]}])]}, 1),
        # 6. IPv6 on the broker is judged by what it reaches
        ("broker ::/0 with no except", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                        [{"to": [ipb("0.0.0.0/0", full), ipb("::/0")], "ports": t443}])]}, 1),
        ("broker ::/0 leaving IPv4-mapped space", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                                   [{"to": [ipb("::/0", ["fc00::/7", "fe80::/10", "::1/128"])], "ports": t443}])]}, 1),
        ("broker 2000::/3 still reaches 6to4", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                                [{"to": [ipb("2000::/3")], "ports": t443}])]}, 1),
        ("broker 2000::/3 excepting 6to4", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                            [{"to": [ipb("2000::/3", ["2002::/16"])], "ports": t443}])]}, 0),
        ("broker ::/0 reaching NAT64", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                        [{"to": [ipb("::/0", ["fc00::/7", "fe80::/10", "::1/128", "::/128", "::ffff:0:0/96",
                                                                                              "::ffff:0:0:0/96", "2002::/16", "100::/64"])], "ports": t443}])]}, 1),
        ("broker ::/0 excepting every forbidden prefix", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
                                                                                          [{"to": [ipb("::/0", ["fc00::/7", "fe80::/10", "::1/128", "::/128", "::ffff:0:0/96",
                                                                                                                "::ffff:0:0:0/96", "64:ff9b::/96", "64:ff9b:1::/48",
                                                                                                                "2002::/16", "100::/64"])], "ports": t443}])]}, 0),
        # 7. broker identity is the workload, not a label
        ("look-alike agent wearing the broker label", {**bwl, bdir + "np.yaml": [good_broker],
                                                       "x/w.yaml": [wl(BROKER, "fetch-broker", "openbank-docs-truth-agent")]}, 1),
        ("look-alike non-agent image wearing the broker label", {**bwl, bdir + "np.yaml": [good_broker],
                                                                 "x/w.yaml": [wl(BROKER, "fetch-broker", "busybox")]}, 1),
        ("broker-named workload in broker dir with a foreign image",
         {bdir + "w.yaml": [wl(BROKER, "fetch-broker", "openbank-docs-truth-agent")], bdir + "np.yaml": [good_broker]}, 1),
        ("unrelated workload in broker ns with the broker's full matchLabels",
         {**bwl, bdir + "np.yaml": [good_broker],
          "y/w.yaml": [{"kind": "Deployment", "metadata": {"name": "sidecar-job", "namespace": "fetch-broker"},
                        "spec": {"template": {"metadata": {"labels": {"app.kubernetes.io/name": BROKER}},
                                              "spec": {"containers": [{"image": "docker.io/library/busybox:1"}]}}}}]}, 1),
        ("unrelated workload matching a broad broker selector (no name label)",
         {bdir + "w.yaml": [tagged(broker_wl)], "y/w.yaml": [tagged(wl("cache", "fetch-broker", "redis"))],
          bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", {"matchLabels": {"app.kubernetes.io/part-of": "fetch-broker"}},
                                    [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        ("broker selector missing the name label", {bdir + "w.yaml": [tagged(broker_wl)],
                                                    bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker",
                                                                              {"matchLabels": {"app.kubernetes.io/part-of": "fetch-broker"}},
                                                                              [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}])]}, 1),
        ("tagged broker with the exact name selector is clean", {bdir + "w.yaml": [tagged(broker_wl)], bdir + "np.yaml": [good_broker]}, 0),
        # 8. coverage ratchet: an agent pod no Egress policy selects has unrestricted egress
        ("new agent selected by no Egress policy", awl, 1),
        ("agent covered only by an Ingress-only policy", {**awl, "x/np.yaml": [{"kind": "NetworkPolicy",
            "metadata": {"name": "i", "namespace": "docs-truth-agent"}, "spec": {"podSelector": {}, "policyTypes": ["Ingress"]}}]}, 1),
        # 9. every policy and every rule that selects the broker is judged, not just the named one
        ("extra policy gives the broker 169.254.169.254/32", {**bwl, bdir + "np.yaml": [good_broker],
            "z/np.yaml": [raw_np("x", "fetch-broker", {}, [{"to": [ipb("169.254.169.254/32")]}])]}, 1),
        ("extra 10.0.0.0/8 rule inside the broker policy", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
            [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}, {"to": [ipb("10.0.0.0/8")]}])]}, 1),
        ("broker CGNAT 100.64.0.0/10 on 443", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
            [{"to": [ipb("0.0.0.0/0", full)], "ports": t443}, {"to": [ipb("100.64.0.0/10")], "ports": t443}])]}, 1),
        ("broker reaching 127.0.0.0/8", {**bwl, bdir + "np.yaml": [raw_np(BROKER_EGRESS, "fetch-broker", bsel,
            [{"to": [ipb("0.0.0.0/0", [c for c in full if c != "127.0.0.0/8"])], "ports": t443}])]}, 1),
        ("extra policy with no `to` selecting the broker", {**bwl, bdir + "np.yaml": [good_broker],
            "z/np.yaml": [raw_np("x", "fetch-broker", {}, [{"ports": [{"protocol": "UDP", "port": 53}]}])]}, 1),
        # 10. namespace resolution: kustomize namespace:, else metadata, else a finding
        ("agent with no namespace anywhere", {"x/w.yaml": [nons(agent_wl)],
            "x/np.yaml": [np("a-egress", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8")]}, 1),
        ("agent namespace from kustomization, internet policy there", {"x/kustomization.yaml": [{"kind": "Kustomization", "namespace": "docs-truth-agent"}],
            "x/w.yaml": [nons(agent_wl)], "y/np.yaml": [np("a", "docs-truth-agent")]}, 1),
        ("agent namespace from parent kustomization, covered", {"x/kustomization.yaml": [{"kind": "Kustomization", "namespace": "docs-truth-agent"}],
            "x/sub/w.yaml": [nons(agent_wl)], "y/np.yaml": [np("a", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8")]}, 0),
        ("kustomization namespace overrides metadata.namespace", {"x/kustomization.yaml": [{"kind": "Kustomization", "namespace": "other"}],
            "x/w.yaml": [agent_wl], "y/np.yaml": [np("a", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8")]}, 1),
        # 11. a policy engine this gate cannot read is a finding
        ("CiliumNetworkPolicy under gitops", {**awl, "x/np.yaml": [np("a", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8")],
            "x/c.yaml": [{"apiVersion": "cilium.io/v2", "kind": "CiliumNetworkPolicy", "metadata": {"name": "c", "namespace": "docs-truth-agent"},
                          "spec": {"endpointSelector": {}, "egress": [{"toEntities": ["world"]}]}}]}, 1),
        ("NetworkPolicy of a foreign apiVersion", {**awl, "x/np.yaml": [{**np("a", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8"),
                                                                        "apiVersion": "crd.projectcalico.org/v1"}]}, 1),
        # 5. fail closed
        ("unparseable manifest", {"x/broken.yaml": None}, 1),
    ]
    for name, docs, want in ncases:
        _f = evaluate_network(docs, mods, allowlist_loader=fix_loader); got = len(_f)
        if (got > 0) != (want > 0): print(_f)
        ok = (got > 0) == (want > 0)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} network/{name}: findings={got}")

    covered = {**awl, "x/np.yaml": [np("a", "docs-truth-agent", "docs-truth-agent", cidr="10.0.0.0/8")]}
    bcases = [
        ("baselined uncovered agent passes", awl, {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, 0),
        ("stale baseline entry: agent now covered", covered, {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, 1),
        ("stale baseline entry: agent gone", {}, {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, 1),
        ("baseline does not excuse a different agent", {"x/w.yaml": [wl("finops-agent", "finops-agent", "openbank-docs-truth-agent")]},
         {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, 1),
        ("baselined name in a different namespace is NOT exempt",
         {"x/w.yaml": [wl("docs-truth-agent", "other-ns", "openbank-docs-truth-agent")]}, {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, "uncovered"),
        ("baselined name with a different image is NOT exempt",
         {"x/w.yaml": [wl("docs-truth-agent", "docs-truth-agent", "openbank-finops-agent")]}, {"docs-truth-agent/docs-truth-agent openbank-docs-truth-agent": "#1"}, "uncovered"),
    ]
    for name, docs, base, want in bcases:
        _f = evaluate_network(docs, mods | {"openbank-finops-agent"}, base)
        if want == "uncovered":  # the workload itself must be reported, not merely the entry as stale
            ok = any("selected by no NetworkPolicy" in x for x in _f)
        else:
            ok = (len(_f) > 0) == (want > 0)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} baseline/{name}: findings={len(_f)}")

    # The declared allowlist file itself: unusable -> finding; private or malformed entries rejected.
    _f = evaluate_network(decl(FIX_CIDRS[:1]), mods, allowlist_loader=broken_loader)
    ok = any("allowlist unusable" in x for x in _f)
    failed += not ok
    print(f"  {'ok ' if ok else 'BAD'} allowlist/unusable allowlist file is a finding: findings={len(_f)}")
    import tempfile
    tmpd = pathlib.Path(tempfile.mkdtemp())
    gen = _allowlist_generator()

    def afile(cidrs, extra_api=("2a0a:a440::/29",)):
        return gen.render(list(cidrs) + list(extra_api), "2026-12-18")

    good = afile(["140.82.112.0/20", "192.30.252.0/22"])
    variants = [(f"parser differential: {lbl}", body, False) for lbl, body in gen.tamper_variants(good)]
    for label, body, want_ok in [("valid generated file", good, True),
                                 ("cidrs widened, payload not", good.replace("cidrs:\n", "cidrs:\n  - 20.1.0.0/16\n"), False),
                                 ("payload digest stale", re.sub(r"source_sha256: [0-9a-f]+", "source_sha256: " + "0" * 64, good), False),
                                 ("cidrs digest stale", re.sub(r"cidrs_sha256: [0-9a-f]+", "cidrs_sha256: " + "0" * 64, good), False),
                                 ("no recorded payload", "cidrs:\n  - 192.30.252.0/22\n", False),
                                 ("default route (rendered)", afile(["0.0.0.0/0"]), False),
                                 ("a /8 (rendered)", afile(["20.0.0.0/8"]), False),
                                 ("not a CIDR", "cidrs:\n  - api.github.com\n", False),
                                 ("empty", "", False),
                                 *variants]:
        f = tmpd / "a.yaml"
        f.write_bytes(body.encode("utf-8", "surrogateescape"))
        try:
            load_allowlist(f)
            got_ok = True
        except AllowlistError:
            got_ok = False
        ok = got_ok == want_ok
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} allowlist/{label}: loaded={got_ok}")

    # Argo CD namespace layer + fail-closed unresolved docs around the exemption component.
    WLAB = {"app.kubernetes.io/name": "regulatory-obligations-watcher"}
    ddir = decl_dir.rstrip("/")

    def argo_app(path, recurse=False, ns=decl_ns):
        src = {"repoURL": "git@github.com:JiRaska/open-bank-oss.git", "targetRevision": "main", "path": path}
        if recurse:
            src["directory"] = {"recurse": True}
        return {"apiVersion": "argoproj.io/v1alpha1", "kind": "Application", "metadata": {"name": "a", "namespace": "argocd"},
                "spec": {"source": src, "destination": {"namespace": ns}}}

    kafka = {"apiVersion": "kafka.strimzi.io/v1beta2", "kind": "Kafka", "metadata": {"name": "k"},
             "spec": {"kafka": {"template": {"pod": {"metadata": {"labels": WLAB}}}}}}
    acases = [
        ("unnamespaced Strimzi CR in the component dir, resolved via Argo", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/rw.yaml": [argo_app(ddir)], decl_dir + "kafka.yaml": [kafka]},
         "not an allowed kind in " + decl_ns),
        ("unnamespaced doc in the component dir, no Argo app", {k: v for k, v in {**decl(FIX_CIDRS[:1]),
            decl_dir + "cm.yaml": [{"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "c"}}]}.items()
            if not k.startswith("openbank-infra/gitops/apps/")},
         "namespace cannot be resolved"),
        # Structural rule (a)-(e) around the exemption component.
        ("(a) kustomization inside the component", {**decl(FIX_CIDRS[:1]),
            decl_dir + "kustomization.yaml": [{"resources": ["w.yaml"]}]}, "(a)"),
        ("(a) manifest in a subdirectory of the component", {**decl(FIX_CIDRS[:1]),
            decl_dir + "sub/x.yaml": [{"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "c", "namespace": decl_ns}}]}, "(a)"),
        ("(b) a second Application sourcing the component", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/deep/two.yaml": [argo_app(ddir)]}, "(b) exactly one"),
        ("(b) bound Application with a kustomize block", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("kustomize", {"commonLabels": WLAB}), d)[1])(decl(FIX_CIDRS[:1])), "source key `kustomize`"),
        ("(b) bound Application with a helm block", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("helm", {"values": "x"}), d)[1])(decl(FIX_CIDRS[:1])), "helm block"),
        ("(b) bound Application from another repo", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("repoURL", "https://github.com/evil/open-bank-oss-fork.git"), d)[1])(decl(FIX_CIDRS[:1])), "not this repository"),
        ("(b) bound Application with directory.recurse", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("directory", {"recurse": True}), d)[1])(decl(FIX_CIDRS[:1])), "directory options"),
        ("(c) Application recursively sourcing a parent", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/all.yaml": [argo_app("openbank-infra/gitops/components", recurse=True, ns="misc")]}, "(c)"),
        ("(c) kustomization with a remote URL to the component", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay2/kustomization.yaml": [{"resources": [
                "https://github.com/JiRaska/open-bank-oss//" + ddir + "?ref=main"]}]}, "(e) remote kustomize ref"),
        ("(c) remote ref to THIS repo, any subpath", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay3/kustomization.yaml": [{"resources": [
                "github.com/JiRaska/open-bank-oss/openbank-infra/gitops/components/something-else?ref=main"]}]}, "(e) remote kustomize ref"),
        ("(c) scp-style remote ref to THIS repo", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay3/kustomization.yaml": [{"resources": [
                "git@github.com:JiRaska/open-bank-oss.git//x"]}]}, "(e) remote kustomize ref"),
        ("(c) local ref with // and .. normalizing into the component", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay4/kustomization.yaml": [{"resources": [
                "..//x/..//regulatory-obligations-watcher/"]}]}, "(c) kustomization references"),
        ("(c) prefix-sibling dir kustomization referencing the component", {**decl(FIX_CIDRS[:1]),
            ddir + "-x/kustomization.yaml": [{"resources": ["../regulatory-obligations-watcher"]}]}, "(c) kustomization references"),
        ("Application without destination.namespace", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/nons.yaml": [argo_app("openbank-infra/gitops/components/other", ns=None)]},
         "has no destination.namespace"),
        ("ApplicationSet under gitops", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/set.yaml": [
            {"apiVersion": "argoproj.io/v1alpha1", "kind": "ApplicationSet", "metadata": {"name": "s", "namespace": "argocd"}}]},
         "argoproj.io kind ApplicationSet"),
        ("inline patch naming the exempt label, escaped", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"patches": [{"patch": 'metadata:\n  labels:\n    a: "\\x72egulatory-obligations-watcher"\n'}]}]},
         "kustomization names the exempt"),
        ("labels transformer naming the exempt label", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"commonLabels": WLAB}]}, "kustomization key `commonLabels`"),
        ("replacements copying the name out of a ConfigMap", {**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"resources": ["cm.yaml"],
            "replacements": [{"source": {"kind": "ConfigMap", "name": "c", "fieldPath": "data.x"},
                              "targets": [{"select": {"kind": "Deployment"}, "fieldPaths": ["metadata.namespace"]}]}]}]},
         "kustomization key `replacements`"),
        ("vars", {**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"vars": [{"name": "NS", "objref": {"kind": "ConfigMap", "name": "c"}}]}]},
         "kustomization key `vars`"),
        ("helmCharts with a valuesFile", {**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"helmCharts": [
            {"name": "x", "repo": "https://charts.example", "valuesFile": "v.yaml"}]}]}, "kustomization key `helmCharts`"),
        ("unknown key in a kind: Component", {**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"kind": "Component",
            "configMapGenerator": [{"name": "c"}]}]}, "kustomization key `configMapGenerator`"),
        ("unrelated Application with source.kustomize.namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].__setitem__("kustomize", {"namespace": decl_ns}), a)[1])(argo_app("c/other", ns="other"))]},
         "source key `kustomize`"),
        ("unrelated Application with source.plugin in sources[]", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            {"apiVersion": "argoproj.io/v1alpha1", "kind": "Application", "metadata": {"name": "u", "namespace": "argocd"},
             "spec": {"sources": [{"repoURL": "x", "path": "c/other", "plugin": {"name": "p"}}], "destination": {"namespace": "other"}}}]},
         "source key `plugin`"),
        ("Application with spec.sourceHydrator", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"].__setitem__("sourceHydrator", {"drySource": {"path": "c"}}), a)[1])(argo_app("c/other", ns="other"))]},
         "spec key `sourceHydrator`"),
        ("referenced patch file naming the exempt namespace", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"patches": [{"path": "p.yaml"}]}], "o/p.yaml": [{"metadata": {"namespace": decl_ns}}]},
         "referenced patch file o/p.yaml names"),
        ("referenced patch file that cannot be read", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"patches": [{"path": "p.json"}]}]}, "cannot be read"),
        ("a harmless patch, and a resource naming the watcher as a peer", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"resources": ["r.yaml"], "patches": [{"path": "p.yaml"}]}],
            "o/p.yaml": [{"spec": {"replicas": 2}}], "o/r.yaml": [{"apiVersion": "v1", "kind": "ConfigMap",
                "metadata": {"name": "c", "namespace": "o"}, "data": {"peer": decl_ns}}]}, None),
        ("ancestor kustomization namespace does not move the component's documents", {**decl(FIX_CIDRS[:1]),
            posixpath.dirname(ddir) + "/kustomization.yaml": [{"namespace": "elsewhere"}], decl_dir + "kafka.yaml": [kafka]},
         "not an allowed kind in " + decl_ns),
        ("directory.jsonnet on an unrelated Application", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"directory": {"jsonnet": {"tlas": []}}}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]},
         "directory key `jsonnet`"),
        ("(b) include on the bound Application", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("directory", {"include": "*.yaml"}), d)[1])(decl(FIX_CIDRS[:1])), "directory options"),
        ("remote plain-git directory source", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"repoURL": "https://github.com/someone/else"}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]}, "without being a Helm chart"),
        ("remote chart source that also has a path", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"repoURL": "https://charts.example", "chart": "c"}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]}, "without being a Helm chart"),
        ("this repository at another revision", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"targetRevision": "feature"}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]}, "only a plain directory under"),
        ("this repository outside gitops", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"path": "docs"}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]}, "only a plain directory under"),
        ("the whole repository, recursively", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["spec"]["source"].update({"path": ".", "directory": {"recurse": True}}), a)[1])(argo_app("openbank-infra/gitops/components/other", ns="other"))]}, "only a plain directory under"),
        ("the admin-ui exception is bound to its namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            (lambda a: (a["metadata"].__setitem__("name", "admin-ui"), a["spec"]["source"].update(
                {"path": "pins/admin-ui", "targetRevision": "deploy/sandbox"}), a)[2])(argo_app("x", ns="other"))]},
         "only a plain directory under"),
        ("Pyrra exception is exact reviewed source and namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/pyrra-runtime.yaml": [
            (lambda a: (a["metadata"].__setitem__("name", "pyrra-runtime"), a["spec"]["source"].update(
                {"path": "pins/pyrra", "targetRevision": "deploy/sandbox"}), a)[2])(argo_app("x", ns="observability"))]}, None),
        ("Pyrra exception does not authorize another namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/pyrra-runtime.yaml": [
            (lambda a: (a["metadata"].__setitem__("name", "pyrra-runtime"), a["spec"]["source"].update(
                {"path": "pins/pyrra", "targetRevision": "deploy/sandbox"}), a)[2])(argo_app("x", ns="other"))]},
         "only a plain directory under"),
        ("Presidio analyzer exception is exact reviewed source and namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/presidio-analyzer-runtime.yaml": [
            (lambda a: (a["metadata"].__setitem__("name", "presidio-analyzer-runtime"), a["spec"]["source"].update(
                {"path": "pins/presidio-analyzer", "targetRevision": "deploy/sandbox"}), a)[2])(argo_app("x", ns="ai-platform"))]}, None),
        ("Presidio exception does not authorize another component's image pin", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/presidio-analyzer-runtime.yaml": [
            (lambda a: (a["metadata"].__setitem__("name", "presidio-analyzer-runtime"), a["spec"]["source"].update(
                {"path": "pins/presidio-anonymizer", "targetRevision": "deploy/sandbox"}), a)[2])(argo_app("x", ns="ai-platform"))]},
         "only a plain directory under"),
        ("a remote Helm chart (the stated residual) and gitops sources pass", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            argo_app("openbank-infra/gitops/components/other", recurse=True, ns="other"),
            {"apiVersion": "argoproj.io/v1alpha1", "kind": "Application", "metadata": {"name": "h", "namespace": "argocd"},
             "spec": {"source": {"repoURL": "https://charts.example", "chart": "c", "targetRevision": "1", "helm": {"values": "a: 1"}},
                      "destination": {"namespace": "other"}}}]}, None),
        ("kustomize resource with an unread extension", {**decl(FIX_CIDRS[:1]),
            "o/kustomization.yaml": [{"resources": ["pod.txt"]}]}, "is not a manifest this gate reads"),
        ("patches over a base that contains an Application", {**decl(FIX_CIDRS[:1]), "b/app.yaml": [
            argo_app("openbank-infra/gitops/components/other", ns="other")], "b/kustomization.yaml": [{"resources": ["app.yaml"]}],
            "o/kustomization.yaml": [{"resources": ["../b"], "patches": [{"patch": "spec: {}"}]}]}, "contains an Argo Application"),
        ("a Component's patches over the includer's Application", {**decl(FIX_CIDRS[:1]), "b/app.yaml": [
            argo_app("openbank-infra/gitops/components/other", ns="other")],
            "b/kustomization.yaml": [{"resources": ["app.yaml"], "components": ["../c"]}],
            "c/kustomization.yaml": [{"kind": "Component", "patches": [{"patch": "spec: {}"}]}]}, "contains an Argo Application"),
        ("Application with an operation syncing another source", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            {**argo_app("openbank-infra/gitops/components/other", ns="other"), "operation": {"sync": {"source": {"path": "x"}}}}]},
         "top-level key `operation`"),
        ("Helm values placing an object in the exempt namespace", {**decl(FIX_CIDRS[:1]), "openbank-infra/gitops/apps/u.yaml": [
            {"apiVersion": "argoproj.io/v1alpha1", "kind": "Application", "metadata": {"name": "h", "namespace": "argocd"},
             "spec": {"source": {"repoURL": "https://charts.example", "chart": "c", "helm": {
                 "values": "extraObjects: [{kind: Pod, metadata: {namespace: " + decl_ns + "}}]"}},
                      "destination": {"namespace": "other"}}}]}, "helm block names an exemption"),
        ("an unpatched kustomization may hold an Application", {**decl(FIX_CIDRS[:1]), "b/app.yaml": [
            argo_app("openbank-infra/gitops/components/other", ns="other")], "b/kustomization.yaml": [{"resources": ["app.yaml"]}]}, None),
        ("JSON patch copy lifting a name from the object", {**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"patches": [
            {"patch": "- {op: copy, from: /metadata/annotations/x, path: /metadata/namespace}"}]}]}, "JSON patch op ['copy']"),
        ("(a) a non-mapping document in the component", {**decl(FIX_CIDRS[:1]), decl_dir + "x.yaml": [["a"]]}, "not a mapping"),
        ("explicit exempt namespace under an overriding kustomization", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/k/kustomization.yaml": [{"namespace": "other"}],
            "openbank-infra/gitops/components/k/sub/x.yaml": [{**kafka, "metadata": {"name": "k", "namespace": decl_ns}}]},
         "not an allowed kind in " + decl_ns),
        ("(b) bound Application from a look-alike repoURL", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("repoURL", "https://evil.example/x/jiraska/open-bank-oss.git"), d)[1])(decl(FIX_CIDRS[:1])), "not this repository"),
        ("(b) bound Application, canonical https form accepted", (lambda d: (d["openbank-infra/gitops/apps/rw-bound.yaml"][0]["spec"]["source"]
            .__setitem__("repoURL", "https://github.com/JiRaska/open-bank-oss"), d)[1])(decl(FIX_CIDRS[:1])), None),
        ("(d) another Application targeting the exempt namespace", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/other.yaml": [argo_app("openbank-infra/gitops/components/other")]}, "(d) Application"),
        ("(d) kustomization setting the exempt namespace", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/other/kustomization.yaml": [{"namespace": decl_ns, "resources": ["x.yaml"]}]}, "(d) kustomization"),
        ("(e) encoded self-reference", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay5/kustomization.yaml": [{"resources": [
                "https://github.com/JiRaska/%6Fpen-bank-oss/openbank-infra/gitops/components/x/%2e%2e/regulatory-obligations-watcher"]}]},
         "(e) remote kustomize ref"),
        ("(e) unknown remote ref anywhere", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/unrelated/kustomization.yaml": [{"resources": ["github.com/someone/else//k?ref=v1"]}]},
         "(e) remote kustomize ref"),
        ("(e) remote ref in a kustomization applied into the exempt namespace", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/apps/other.yaml": [argo_app("openbank-infra/gitops/components/other")],
            "openbank-infra/gitops/components/other/kustomization.yaml": [{"resources": ["github.com/someone/repo//x?ref=v1"]}]}, "(e) remote kustomize ref"),
        ("unresolved doc elsewhere wearing the exempt label", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/elsewhere/x.yaml": [{"apiVersion": "v1", "kind": "ConfigMap",
                "metadata": {"name": "c", "labels": WLAB}}]},
         "carries the exempt label"),
        ("(c) kustomization elsewhere pulling in the exemption component", {**decl(FIX_CIDRS[:1]),
            "openbank-infra/gitops/components/overlay/kustomization.yaml": [{"resources": ["../regulatory-obligations-watcher"],
                "patches": [{"path": "p.yaml"}]}]},
         "(c) kustomization references"),
    ]
    for name, docs, needle in acases:
        _f = evaluate_network(docs, mods, allowlist_loader=fix_loader)
        ok = (not _f) if needle is None else any(needle in x for x in _f)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} argo/{name}: findings={len(_f)}")
    _f = evaluate_network({**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"patches": [{"path": "p.yaml"}]}], "o/p.yaml": []},
                          mods, allowlist_loader=fix_loader,
                          read_text=lambda _p: f"- op: replace\n  path: /metadata/namespace\n  value: {decl_ns}\n")
    ok = any("referenced patch file o/p.yaml names" in x for x in _f)
    failed += not ok
    print(f"  {'ok ' if ok else 'BAD'} argo/JSON 6902 (list) patch file naming the exempt namespace: findings={len(_f)}")
    for ref in ("../../p.yaml", "/etc/p.yaml"):  # readable and harmless, so only the confinement can object
        _f = evaluate_network({**decl(FIX_CIDRS[:1]), "o/kustomization.yaml": [{"patches": [{"path": ref}]}]},
                              mods, allowlist_loader=fix_loader, read_text=lambda _p: "spec: {replicas: 2}\n")
        ok = any("outside the repository" in x for x in _f)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} argo/patch path {ref} escaping the repository: findings={len(_f)}")
    # File names and loaders.
    gen_sh = next(iter(EXEMPTION_DIR_NON_MANIFESTS))
    tcases = [
        ("the component's generator and manifests", [(gen_sh, "file"), (decl_dir + "a.yaml", "file")], 0),
        ("a .json in the component", [(decl_dir + "p.json", "file")], 1),
        ("another .sh in the component", [(decl_dir + "x.sh", "file")], 1),
        ("an extensionless file in the component", [(decl_dir + "Kustomization", "file")], 1),
        ("a subdirectory of the component", [(decl_dir + "sub", "dir")], 1),
        ("a symlink in the component", [(decl_dir + "a.yaml", "symlink")], 1),
        ("a symlink elsewhere under gitops", [("openbank-infra/gitops/components/o/l", "symlink")], 1),
        ("jsonnet elsewhere", [("openbank-infra/gitops/components/o/x.jsonnet", "file")], 1),
        ("a local Helm chart", [("openbank-infra/gitops/components/o/Chart.yaml", "file")], 1),
        ("an .argocd-source override", [("openbank-infra/gitops/components/o/.argocd-source-x.yaml", "file")], 1),
        ("submodules", [(".gitmodules", "file")], 1),
        ("ordinary files elsewhere", [("openbank-infra/gitops/components/o/realm.json", "file"),
                                      ("openbank-infra/gitops/components/o", "dir")], 0),
    ]
    for name, tree, want in tcases:
        _f = evaluate_network(decl(FIX_CIDRS[:1]), mods, allowlist_loader=fix_loader, tree=tree)
        ok = bool(_f) == bool(want)
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} tree/{name}: findings={len(_f)}")
    pod = {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "p", "namespace": decl_ns, "labels": WLAB}}
    lcases = [
        ("json: a Kubernetes object is judged", _json_docs(json.dumps(pod)) == [pod]),
        ("json: a list of objects is judged", _json_docs(json.dumps([pod])) == [pod]),
        ("json: a realm template is ignored", _json_docs('{"realm": "x"}') == []),
        ("json: unparseable naming the exemption", _json_docs('{"a": __X__ "' + decl_ns) is None),
        ("json: unparseable and unrelated", _json_docs('{"a": __X__ "b') == []),
        ("yaml: a list is kept in the component", _yaml_docs(decl_dir + "x.yaml", "- a\n---\n") == [["a"]]),
        ("yaml: a list elsewhere is dropped", _yaml_docs("o/x.yaml", "- a\n") == []),
    ]
    _f = evaluate_network({**decl(FIX_CIDRS[:1]), "o/p.json": _json_docs(json.dumps(pod))}, mods, allowlist_loader=fix_loader)
    lcases.append(("json: a watcher-labelled Pod in the exempt namespace is a finding", bool(_f)))
    # The real loader on a scratch tree: which files it opens is itself part of the rule.
    global REPO, GITOPS
    saved = REPO, GITOPS
    with tempfile.TemporaryDirectory() as td:
        REPO, GITOPS = pathlib.Path(td), pathlib.Path(td) / "openbank-infra" / "gitops"
        GITOPS.mkdir(parents=True)
        (GITOPS / "p.json").write_text(json.dumps(pod))
        (GITOPS / "Kustomization").write_text("vars: []\n")
        (GITOPS / "l").symlink_to("p.json")
        loaded, seen = _gitops_docs(), dict(_gitops_tree())
        REPO, GITOPS = saved
    lcases += [("loader opens *.json", "openbank-infra/gitops/p.json" in loaded),
               ("loader opens an extensionless Kustomization", "openbank-infra/gitops/Kustomization" in loaded),
               ("tree reports a symlink", seen.get("openbank-infra/gitops/l") == "symlink")]
    for name, ok in lcases:
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} loader/{name}")
    # The Argo layer itself: own dir always, subdirs only with directory.recurse; meta wins.
    lay = _kustomize_namespaces({"apps/a.yaml": [argo_app("c/x")], "apps/b.yaml": [argo_app("c/y", recurse=True, ns="ry")]})
    rcases = [
        ("own dir", _resolve_ns("c/x/f.yaml", {}, lay) == decl_ns),
        ("subdir without recurse stays unresolved", _resolve_ns("c/x/s/f.yaml", {}, lay) is None),
        ("subdir with recurse", _resolve_ns("c/y/s/f.yaml", {}, lay) == "ry"),
        ("metadata.namespace beats Argo", _resolve_ns("c/x/f.yaml", {"namespace": "m"}, lay) == "m"),
        ("conflicting Applications leave it unresolved", _resolve_ns("c/x/f.yaml", {}, _kustomize_namespaces(
            {"apps/a.yaml": [argo_app("c/x")], "apps/c.yaml": [argo_app("c/x", ns="other")]})) is None),
    ]
    for name, ok in rcases:
        failed += not ok
        print(f"  {'ok ' if ok else 'BAD'} argo-layer/{name}")

    print("self-test:", "PASS" if not failed else f"FAIL ({failed})")
    return 1 if failed else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()

    doc = gatelib.load_yaml(AGENTS_YAML) or {}
    findings, count = evaluate_agents(doc)
    findings += evaluate_gitops(_gitops_files())
    modules = agpl_modules(gatelib.load_yaml(RULES_YAML) or {})
    if not modules:
        findings.append("rules.yaml agpl_modules is empty or moved — the agent plane cannot be derived")
    docs = _gitops_docs()
    baseline, berr = load_baseline(BASELINE)
    findings += berr
    findings += evaluate_network(docs, modules, baseline,
                                 read_text=lambda p: (REPO / p).read_text(encoding="utf-8"), tree=_gitops_tree())
    print(f"network: {len(baseline)} baselined agent-plane workload(s) without an Egress NetworkPolicy")
    pods = agent_plane_pods([d for ds in docs.values() if ds for d in ds if isinstance(d, dict)], modules)
    print(f"network: {len(pods)} agent-plane workloads derived from {len(modules)} agent modules")
    gatelib.subjects(count, "agent charters examined for public-web access")
    for f in findings:
        print(f"::error title=public-web fetch (ADR-0387)::{f}")
    if findings:
        print(f"FAIL: {len(findings)} finding(s)")
        return 1
    print(f"OK: {count} charters, no unbounded public-web access")
    return 0


if __name__ == "__main__":
    sys.exit(main())
