#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Generate per-namespace NetworkPolicies from the declared GitOps edges (ADR-0081).

The allow-lists are DERIVED, never hand-edited (house rule, ADR-0029/0074/0081):
every cross-namespace call a service makes is already declared in its Deployment
env (`http://<svc>.<ns>.svc:<port>`) or a service-dependencies annotation for
runtime-secret-discovered URLs, every public path in an Ingress backend,
every Kafka client in its bootstrap URL. This script walks
openbank-infra/gitops/components/, extracts those edges and emits one
`network-policies.yaml` per component DIRECTORY (each is its own ArgoCD
Application, so the app that owns the workload also owns the policy protecting
it — a namespace shared by several directories, e.g. `platform`, gets one file
per directory rather than one for the namespace):

  - pod-scoped ingress allow-lists (Postgres/Redis pods stay unselected — the
    blast radius of the existing accounts/balances drafts, generalised),
  - same-namespace traffic always allowed,
  - observability allowed on the management port (Prometheus PodMonitor) AND on
    every other port a Pod/ServiceMonitor actually scrapes (e.g. the redis_exporter
    sidecar on 9121, keycloak management on 9000) — the scrape edge is DERIVED from
    the monitor specs, not a hardcoded 8085, so a new metrics endpoint with a
    monitor is reachable by Prometheus the moment its monitor is declared,
  - immutable Temporal workers annotated `openbank.tech/worker-image-digest` are excluded
    from generated ingress allow-lists because their renderer supplies a management-only
    policy; their outbound dependency and Kafka declarations are still scanned,
  - admin-ui allowed on every service HTTP port (the BFF discovers services
    dynamically via the k8s API, ADR-0051/0056 — its edges are not in env),
  - workloads opting into `open-bank.tech/port-scoped-ingress: "true"` admit a
    declared caller only on its explicit URL port; portless/secret dependencies
    retain all HTTP ports until their actual destination can be resolved,
    EXCEPT ports named for a datastore wire protocol (INTERNAL_ONLY_PORT_NAMES,
    e.g. "redis") — those are same-namespace-only, since admin-ui never speaks
    the raw wire protocol directly,
  - named ports in `open-bank.tech/workload-scoped-ingress-ports` admit only
    workload pods whose manifests declare an explicit URL to that port,
  - ingress-nginx allowed where an Ingress backend declares it,
  - envoy-gateway-system (the shared Gateway's Envoy proxy, ADR-0324) allowed
    where an HTTPRoute backendRef names the Service — the Gateway API twin of
    the Ingress rule, so a host moved off ingress-nginx stays reachable — and
    where a SecurityPolicy's extAuth names it (the proxy calls the auth service
    itself, e.g. the ADR-0234 tool gate on admin-ui),
  - the keda namespace (KEDA HTTP add-on interceptor) allowed on the HTTP port
    of any workload fronted by an HTTPScaledObject (T1 scale-to-zero) — the
    interceptor is the one making the actual inbound connection once the
    target scales 0 -> 1, and it is not a Deployment env edge so it cannot be
    derived from the URL_RE scan like a normal caller,
  - the Strimzi broker gets a dedicated policy from the derived client set.

Enforcement is LIVE: the VPC CNI network-policy agent runs in standard mode
(aws/modules/eks: enableNetworkPolicy; NETWORK_POLICY_ENFORCING_MODE=standard,
ADR-0060). These allow-lists actively gate cross-namespace traffic — an edge a
service needs that is NOT captured here (nor in a hand-maintained policy like
temporal-network-policies.yaml) is DROPPED, and a synchronous client (e.g. a
Temporal worker started in onStart) will fail to boot. Re-run after adding a
service or a cross-service call:

    python3 openbank-infra/scripts/gen-network-policies.py
"""

import glob
import json
import os
import pathlib
import re
import sys
import tempfile
from collections import defaultdict

import yaml


class IndentedDumper(yaml.SafeDumper):
    """Indent block sequences under their parent key (repo yamllint style)."""

    def increase_indent(self, flow=False, indentless=False):
        return super().increase_indent(flow, False)


ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
COMPONENTS = os.path.join(ROOT, "gitops", "components")

URL_RE = re.compile(r"https?://([a-z0-9-]+)\.([a-z0-9-]+)\.svc(?::(\d+))?")
KAFKA_RE = re.compile(r"([a-z0-9-]+-kafka-bootstrap)\.([a-z0-9-]+)\.svc:(\d+)")

MGMT_PORT = 8085
OBSERVABILITY_NS = "observability"
SECURITY_SCANNER_NS = "security-scanner"
ADMIN_UI_NS = "admin-ui"
INGRESS_NS = "ingress-nginx"
# The shared Gateway's namespace (components/envoy-gateway). Envoy Gateway runs the
# proxy that opens the backend connection in the Gateway's own namespace, so that is
# the peer an HTTPRoute backend must admit (ADR-0324).
GATEWAY_NS = "envoy-gateway-system"
MESSAGING_NS = "messaging"
KEDA_NS = "keda"
# ARC runner pods (`runs-on: openbank-build`) live in a tofu-managed namespace with no
# GitOps manifest, so no URL scan can ever derive them as a caller. Each in-cluster
# service a workflow calls is declared here instead: (callee_ns, workload, pod port, why).
# Keep it to workflows that MUST call in-cluster; every entry admits all runner pods.
ARC_RUNNER_NS = "arc-runners"
ARC_RUNNER_CALLEES = [
    ("iam", "keycloak", 8080, "record-agent-merge.yml mints a client_credentials token"),
    ("platform", "agent-service", 8109, "record-agent-merge.yml POSTs /api/v1/agent-merge-records"),
    ("audit", "audit-service", 8443, "audit-anchor-attestation.yml reads anchors over mTLS"),
]

# A caller deployed to the cluster outside this GitOps tree (no component directory, so no Deployment
# env to derive from) is declared here: (caller_ns, caller app.kubernetes.io/name, callee_ns, workload,
# pod port, why). It is admitted as that caller's pods on that one port. The drift
# gate then holds the result like every derived edge. An entry is temporary: main() refuses it once
# the caller namespace has a workload in the tree, because its env then declares the edge itself.
# A callee listed in HAND_KEPT_CALLEES gets no generated rule; its hand-kept policy must admit the same
# pods on the same port, which check_hand_kept_callers() holds.
OUT_OF_TREE_CALLERS = [
    ("factoring", "factoring-service", "iam", "keycloak", 8080, "factoring mints its client_credentials token"),
    ("factoring", "factoring-service", "ledger", "ledger-service", 8101, "factoring posts and reads its own journals"),
    ("factoring", "factoring-service", "payments", "transaction-service", 8102,
     "factoring records posted journals (transaction.record)"),
    ("factoring", "factoring-service", "temporal", "temporal-frontend", 7233,
     "factoring runs funding and collection workflows"),
]

# Chart-deployed callees whose caller list is kept by hand:
#   (callee_ns, service) -> (file under components/, policy name).
HAND_KEPT_CALLEES = {
    ("temporal", "temporal-frontend"): ("temporal/temporal-network-policies.yaml", "temporal-platform-ingress"),
}

# Container ports that speak a datastore wire protocol, not HTTP — keyed by the
# `ports[].name` every gitops manifest already uses by convention (e.g. the
# fleet's `redis.yaml` Deployments all name their port "redis"). A port whose
# name lands here is never bucketed into http_ports, so it does NOT get the
# admin-ui BFF-discovery rule, an ingress-nginx rule, or a KEDA HTTP add-on
# rule — those all assume "reachable HTTP API", which a Redis/Postgres wire
# port is not. It still gets the same-namespace rule (unconditional), and
# still gets the management/security-scanner rules if it separately exposes a
# port literally named "management". This is the gap behind the fraud-service
# online-feature-store Redis fix (PR #706): any non-"management" port was
# unconditionally treated as an admin-ui-reachable HTTP port. ClickHouse's
# HTTP interface is a SQL endpoint, not an API the BFF discovers, so the
# Langfuse ClickHouse (ADR-0328) names its ports `ch-http`/`ch-native` to land
# here too.
# `redis-sentinel`: the Sentinel control port of a replicated store (mcp-valkey) - it names the
# primary and accepts SENTINEL commands, so it is a datastore port, never a BFF endpoint.
# The clamd wire port is also internal and is never discovered by the BFF.
INTERNAL_ONLY_PORT_NAMES = {"redis", "redis-sentinel", "postgres", "postgresql", "ch-http", "ch-native", "clamav", "clamav-mirror"}

# The kube-prometheus-stack Prometheus pods (same labels networkpolicy-ci-metrics-gateway.yaml uses),
# the only scraper a `open-bank.tech/metrics-ingress-prometheus-only` workload admits.
PROMETHEUS_POD_LABELS = (
    ("app.kubernetes.io/name", "prometheus"),
    ("app.kubernetes.io/instance", "kube-prometheus-stack-prometheus"),
)

# Sidecar ports with no application cross-namespace callers. Decisions use pod loopback;
# read-only diagnostics may bind the pod network for kubelet probes. Neither is an app
# HTTP discovery port. Keyed by `ports[].name`, like INTERNAL_ONLY_PORT_NAMES above.
#
# The OPA PDP sidecar (ADR-0034 Phase 5 / issue #1797) is the case that forced
# this: `OpaSidecarPolicyDecisionPoint.DEFAULT_BASE_URL` is
# `http://localhost:8181`, so the only client of :8181 is the app container
# sharing the pod's network namespace — which NetworkPolicy does not police at
# all. But the generator derives ingress ports mechanically from every container's
# containerPorts, so 8181 landed in the SAME rule as the app's HTTP port: on
# kyc-service that admitted customer-edge, party, admin-ui and security-scanner
# straight to a PDP that runs `opa run --server` with no `--authentication` and no
# `--authorization`. Any pod in those namespaces could POST /v1/data/openbank/rest/allow
# to probe the policy as an oracle, GET /v1/policies to read the whole rego +
# `data.agents` / `data.rules` governance data, POST /v1/query to evaluate arbitrary
# rego (a CPU-burn DoS against a money-path pod), and PUT /v1/data under any root the
# mounted bundle's .manifest does not own. Decision INTEGRITY held (a bundle root is
# write-protected, so `openbank/rest/allow` itself could not be overwritten) — the
# exposure is disclosure, oracle and DoS, on ~29 components fleet-wide.
#
# A port whose name lands here is excluded from http_ports, so it gets neither the
# derived-caller rule nor the admin-ui / ingress-nginx / KEDA rules. It stays
# reachable via the unconditional same-namespace rule (co-tenant pods of the same
# namespace) — NetworkPolicy cannot express "loopback only", and tightening the
# same-namespace rule to a port list is a separate, larger change.
SIDECAR_LOCAL_ONLY_PORT_NAMES = {"opa", "opa-diagnostics"}

HEADER = """\
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# DO NOT EDIT — generated by openbank-infra/scripts/gen-network-policies.py
# (ADR-0081: NetworkPolicy baseline derived from the declared GitOps edges).
#
# Pod-scoped ingress allow-lists: each rule admits only the namespaces whose
# Deployments declare a call to this service (env URLs), plus the static
# platform edges (same-namespace, Prometheus scrape on {mgmt}, security-scanner
# posture probe on {mgmt}, admin-ui BFF discovery, ingress-nginx where an Ingress
# backend exists, the keda namespace where an HTTPScaledObject fronts the
# workload — the KEDA HTTP add-on interceptor's proxied connection). CNPG Postgres
# pods are NOT selected (operator-managed, no Deployment) — intra-namespace
# data traffic is unaffected; Deployment-managed stores (e.g. redis) get a
# same-namespace-only policy, which is their entire caller set.
#
# ENFORCED: the VPC CNI network-policy agent runs in standard mode (ADR-0060),
# so this allow-list actively gates ingress — an undeclared caller is DROPPED.
# Rollback = delete the NetworkPolicy.
#
# SCOPE: this file holds the policies for the workloads declared in THIS component
# directory only, so the ArgoCD Application that owns the workload also owns the
# policy protecting it. A namespace shared by several component directories (e.g.
# `platform` = agent + ap2 + copilot + mcp) therefore has one such file per
# directory, not one for the whole namespace.
""".format(mgmt=MGMT_PORT)


def load_docs():
    docs = []
    for path in sorted(glob.glob(f"{COMPONENTS}/**/*.yaml", recursive=True)):
        if path.endswith("network-policies.yaml"):
            continue
        try:
            with open(path, encoding="utf-8") as fh:
                for doc in yaml.safe_load_all(fh):
                    if isinstance(doc, dict) and doc.get("kind"):
                        docs.append((path, doc))
        except yaml.YAMLError:
            print(f"  warn: skipping unparseable {path}", file=sys.stderr)
    return docs


def write_policies(out: str, policies: list[dict], *, dump=yaml.dump) -> None:
    """Publish a complete policy file without exposing a truncated intermediate state."""
    out_dir = os.path.dirname(out)
    # Same filesystem for atomic replace, but outside manifest readers' *.yaml globs.
    # A parallel CNPG gate once globbed this file just before replace removed it.
    fd, tmp = tempfile.mkstemp(dir=out_dir, prefix=".network-policies-", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(HEADER)
            for pol in policies:
                fh.write("---\n")
                dump(pol, fh, Dumper=IndentedDumper,
                     sort_keys=False, default_flow_style=False)
        try:
            mode = os.stat(out).st_mode & 0o777
        except FileNotFoundError:
            mode = 0o644
        os.chmod(tmp, mode)
        os.replace(tmp, out)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)



def job_pod_template(doc: dict) -> dict:
    """Pod template of a CronJob (spec.jobTemplate.spec.template) or a Job (spec.template)."""
    spec = doc.get("spec", {}) or {}
    if doc.get("kind") == "CronJob":
        spec = ((spec.get("jobTemplate", {}) or {}).get("spec", {}) or {})
    return spec.get("template", {}) or {}


def httproute_backends(doc: dict) -> list[tuple[str, str, int | None]]:
    """(namespace, service, port) for every Service backendRef of an HTTPRoute.

    A backendRef with no `namespace` lives in the route's own namespace; one with a
    non-core `group` or a `kind` other than Service (e.g. an Envoy `Backend`) is not a
    pod the proxy dials through a Service, so it yields no allow-list edge here.
    """
    meta = doc.get("metadata", {}) or {}
    route_ns = meta.get("namespace")
    out = []
    for rule in (doc.get("spec", {}) or {}).get("rules", []) or []:
        for ref in (rule or {}).get("backendRefs", []) or []:
            if (ref.get("group") or "") != "" or (ref.get("kind") or "Service") != "Service":
                continue
            ns = ref.get("namespace") or route_ns
            if ns and ref.get("name"):
                out.append((ns, ref["name"], ref.get("port")))
    return out



def securitypolicy_extauth_backends(doc: dict) -> list[tuple[str, str, int | None]]:
    """(namespace, service, port) for every Service an Envoy Gateway SecurityPolicy's extAuth
    names (ADR-0324 Phase 2, the ADR-0234 tool gate).

    The proxy in the Gateway's namespace makes the authorization call itself, so the auth
    service must admit that namespace exactly as an HTTPRoute backend does. Both service
    flavours (`http`, `grpc`) and both spellings (`backendRefs`, the deprecated singular
    `backendRef`) are read; a non-Service ref yields no edge, as for routes.
    """
    meta = doc.get("metadata", {}) or {}
    pol_ns = meta.get("namespace")
    ext = ((doc.get("spec", {}) or {}).get("extAuth") or {})
    out = []
    for flavour in ("http", "grpc"):
        svc = ext.get(flavour) or {}
        refs = list(svc.get("backendRefs") or [])
        if svc.get("backendRef"):
            refs.append(svc["backendRef"])
        for ref in refs:
            if (ref.get("group") or "") != "" or (ref.get("kind") or "Service") != "Service":
                continue
            ns = ref.get("namespace") or pol_ns
            if ns and ref.get("name"):
                out.append((ns, ref["name"], ref.get("port")))
    return out

def check_hand_kept_callers(workload_namespaces):
    """A hand-kept caller list holds exactly: callers deployed from this tree, and declared others.

    Fails when a declared out-of-tree caller is not admitted as its own pods, and when the list keeps a
    peer whose namespace neither has a workload in the tree nor a declaration for exactly those pods. The file is read here because
    load_docs() skips every *network-policies.yaml. A tree without the component (a self-test fixture)
    has nothing to check; a component without the policy is an error.
    """
    for (callee_ns, service), (relative, policy) in HAND_KEPT_CALLEES.items():
        path = os.path.join(COMPONENTS, relative)
        if not os.path.isdir(os.path.dirname(path)):
            continue
        found = []
        if os.path.isfile(path):
            with open(path, encoding="utf-8") as fh:
                found = [d for d in yaml.safe_load_all(fh) if isinstance(d, dict)
                         and d.get("kind") == "NetworkPolicy" and d["metadata"].get("name") == policy]
        if len(found) != 1:
            raise ValueError(f"{policy} not found in {relative}: update HAND_KEPT_CALLEES")
        doc = found[0]
        admitted = set()  # (namespace, pod app.kubernetes.io/name or None for the whole namespace, port)
        for rule in doc["spec"].get("ingress") or []:
            for peer in rule.get("from") or []:
                selector = peer.get("namespaceSelector") or {}
                names = {value for expr in selector.get("matchExpressions") or []
                         if expr.get("key") == "kubernetes.io/metadata.name" and expr.get("operator") == "In"
                         for value in expr.get("values") or []}
                if name := (selector.get("matchLabels") or {}).get("kubernetes.io/metadata.name"):
                    names.add(name)
                pods = ((peer.get("podSelector") or {}).get("matchLabels") or {}).get("app.kubernetes.io/name")
                admitted |= {(name, pods, port.get("port")) for name in names for port in rule.get("ports") or []}
        declared = {(c[0], c[1], c[4]) for c in OUT_OF_TREE_CALLERS if (c[2], c[3]) == (callee_ns, service)}
        for caller, pods, port in sorted(declared - admitted):
            raise ValueError(f"{policy} does not admit declared out-of-tree caller {caller}/{pods} on {port}")
        for caller, pods, port in sorted(admitted - declared, key=str):
            if caller not in workload_namespaces:
                raise ValueError(f"{policy} admits {caller}/{pods or '*'}, which has no workload in this tree and no "
                                 f"OUT_OF_TREE_CALLERS entry for {service}:{port}")


def self_test() -> int:
    """Falsify the dependency extractors this generator's egress rules are built from.

    A NetworkPolicy is default-deny: a call the generator does not SEE gets no egress rule,
    and the call is then blocked in the cluster while every manifest in the repo looks
    correct. That failure is not visible at review time and not visible at deploy time — it
    appears as a connection timeout under load, attributed to the callee.

    The extractors are two regexes over config text, and they fail in one direction only:
    match less, generate less, block more. Every case below is a URL shape that really occurs
    in this fleet's application.yaml files.

    SCOPE: the extraction primitives and a two-port fixture for opt-in per-caller
    ingress. The drift gate separately proves the complete rendered fleet output.
    """
    fails: list[str] = []
    # Fixture trees do not hold the real callees; the drift gate's own run checks the live entries.
    globals()["OUT_OF_TREE_CALLERS"] = []

    # Deployment directory can move independently of the already-owned NetworkPolicy.
    with tempfile.TemporaryDirectory() as tmp:
        previous = COMPONENTS
        globals()["COMPONENTS"] = tmp
        try:
            os.mkdir(os.path.join(tmp, "runtime"))
            os.mkdir(os.path.join(tmp, "platform"))
            path = os.path.join(tmp, "runtime", "deployment.yaml")
            if policy_owner_dir(path, {"runtime": "platform"}) != os.path.join(tmp, "platform"):
                fails.append("split workload did not preserve the reviewed existing policy owner")
            if policy_owner_dir(path, {}) != os.path.join(tmp, "runtime"):
                fails.append("ordinary workload did not retain its component owner")
            try:
                policy_owner_dir(path, {"runtime": "missing"})
                fails.append("invalid policy owner was accepted")
            except ValueError:
                pass
        finally:
            globals()["COMPONENTS"] = previous

    def urls(blob: str):
        return sorted(URL_RE.findall(blob))

    def case(label, got, want):
        if got != want:
            fails.append(f"{label}: expected {want}, got {got}")

    # Batch workloads: the pod template sits one level deeper in a CronJob than in a Job.
    cj = {"kind": "CronJob", "spec": {"jobTemplate": {"spec": {"template": {"spec": {
        "containers": [{"env": [{"value": "http://keycloak.iam.svc:8080"}]}]}}}}}}
    jb = {"kind": "Job", "spec": {"template": {"spec": {
        "containers": [{"env": [{"value": "http://keycloak.iam.svc:8080"}]}]}}}}
    for label, d in (("cronjob template", cj), ("job template", jb)):
        env = job_pod_template(d)["spec"]["containers"][0]["env"][0]["value"]
        case(label, urls(env), [("keycloak", "iam", "8080")])

    # The everyday shape: an in-cluster service URL with an explicit port.
    case("an http svc URL with a port is extracted",
         urls("url: http://openbank-ledger-service.openbank.svc:8080/api"),
         [("openbank-ledger-service", "openbank", "8080")])
    # HTTPS must be seen too — missing it silently drops every TLS dependency.
    case("an https svc URL is extracted",
         urls("url: https://openbank-fx-service.openbank.svc:8443/rates"),
         [("openbank-fx-service", "openbank", "8443")])
    # No explicit port is legal and common; the port group is optional.
    case("a svc URL with no port is extracted",
         urls("url: http://openbank-party-service.openbank.svc/x"),
         [("openbank-party-service", "openbank", "")])
    # A CROSS-NAMESPACE call is the case that most needs a rule — same-namespace traffic may
    # be permitted by a broader rule, cross-namespace never is.
    case("a cross-namespace URL keeps its namespace",
         urls("url: http://prometheus.observability.svc:9090"),
         [("prometheus", "observability", "9090")])
    # Several dependencies in one blob: taking only the first would silently drop the rest.
    case("every URL in a blob is extracted",
         urls("a: http://svc-one.openbank.svc:1\nb: http://svc-two.other.svc:2\n"),
         [("svc-one", "openbank", "1"), ("svc-two", "other", "2")])

    # NOT a cluster-internal call: an external host gets no egress rule from this scan, and
    # inventing one would open traffic the policy is meant to bound.
    case("an external https URL is not a svc dependency",
         urls("url: https://api.cnb.cz/rates"), [])
    case("a .cluster.local FQDN without .svc is not matched by this scan",
         urls("url: http://x.openbank.pod.cluster.local:8080"), [])

    # Kafka is extracted by its own pattern, because the bootstrap host carries the port that
    # matters and the service name is not a workload.
    kafka = sorted(KAFKA_RE.findall("bootstrap: openbank-kafka-bootstrap.messaging.svc:9093"))
    case("a kafka bootstrap host is extracted",
         kafka, [("openbank-kafka-bootstrap", "messaging", "9093")])
    # A kafka bootstrap with no port is not a usable dependency — the port is mandatory in
    # that pattern, deliberately.
    case("a kafka bootstrap without a port is not matched",
         sorted(KAFKA_RE.findall("bootstrap: openbank-kafka-bootstrap.messaging.svc")), [])

    # HTTPRoute backends (ADR-0324): the Gateway API twin of the Ingress backend rule.
    route = {"kind": "HTTPRoute", "metadata": {"namespace": "pact-broker"}, "spec": {"rules": [
        {"backendRefs": [{"name": "pact-broker", "port": 9292}]},
        {"backendRefs": [{"name": "x", "namespace": "other", "port": 80}]},
        {"backendRefs": [{"group": "gateway.envoyproxy.io", "kind": "Backend", "name": "ext"}]},
        {"filters": [{"type": "RequestRedirect"}]},
    ]}}
    case("httproute backendRefs resolve namespace and skip non-Service kinds",
         httproute_backends(route),
         [("pact-broker", "pact-broker", 9292), ("other", "x", 80)])

    # extAuth backends (ADR-0324 Phase 2): the proxy dials the auth service itself.
    sp = {"kind": "SecurityPolicy", "metadata": {"namespace": "observability"}, "spec": {
        "extAuth": {"http": {"backendRefs": [
            {"name": "admin-ui", "namespace": "admin-ui", "port": 3000},
            {"group": "gateway.envoyproxy.io", "kind": "Backend", "name": "ext"},
        ]}, "grpc": {"backendRef": {"name": "authz", "port": 9000}}}}}
    case("securitypolicy extAuth backends resolve namespace, read both flavours, skip non-Service",
         securitypolicy_extauth_backends(sp),
         [("admin-ui", "admin-ui", 3000), ("observability", "authz", 9000)])
    case("a SecurityPolicy with no extAuth (e.g. CORS only) names no backend",
         securitypolicy_extauth_backends({"kind": "SecurityPolicy", "spec": {"cors": {}}}), [])

    # The datastore-port convention: these names mark ports that must NOT be opened to the
    # whole namespace. An empty set here would quietly widen every policy that consults it.
    for name in ("redis", "redis-sentinel", "postgres", "postgresql"):
        if name not in INTERNAL_ONLY_PORT_NAMES:
            fails.append(f"{name!r} is missing from INTERNAL_ONLY_PORT_NAMES — a datastore "
                         f"port would be opened namespace-wide")
    if "http" in INTERNAL_ONLY_PORT_NAMES:
        fails.append("'http' must not be internal-only — every service port would be closed")

    # A live read: the fixtures cannot tell that the components tree still resolves, and a
    # generator pointed at nothing renders nothing, which the drift gate would then compare
    # against the committed policies and report as mass deletion — or, worse, as agreement.
    if not os.path.isdir(COMPONENTS):
        fails.append(f"the components tree {COMPONENTS} does not exist — this generator would "
                     f"produce no policies at all")

    # Force an observation mid-render. The old direct "w" implementation exposed an
    # empty file at this point and made parallel readiness collectors disagree.
    with tempfile.TemporaryDirectory() as temp_dir:
        out = os.path.join(temp_dir, "network-policies.yaml")
        old = "kind: NetworkPolicy\nmetadata:\n  name: old\n"
        with open(out, "w", encoding="utf-8") as fh:
            fh.write(old)
        observed = []
        observed_manifests = []

        def observe_dump(policy, stream, **kwargs):
            with open(out, encoding="utf-8") as fh:
                observed.append(fh.read())
            observed_manifests.append(sorted(str(p) for p in pathlib.Path(temp_dir).rglob("*.yaml")))
            return yaml.dump(policy, stream, **kwargs)

        write_policies(out, [{"kind": "NetworkPolicy", "metadata": {"name": "new"}}],
                       dump=observe_dump)
        case("readers see the complete old policy during render", observed, [old])
        case("parallel manifest readers never see the staging file", observed_manifests, [[out]])
        with open(out, encoding="utf-8") as fh:
            published = fh.read()
        case("the complete new policy is published", "name: new" in published, True)
        case("temporary policy files are removed", os.listdir(temp_dir), ["network-policies.yaml"])

    # A caller using mTLS 8443 must not inherit the legacy HTTP 8117 permission merely
    # because both listeners belong to the same workload. A no-port declaration stays
    # conservative: it still receives both until its actual URL is made explicit.
    with tempfile.TemporaryDirectory() as temp_dir:
        component = pathlib.Path(temp_dir) / "fixture"
        component.mkdir()
        (component / "workloads.yaml").write_text("""\
apiVersion: apps/v1
kind: Deployment
metadata:
  name: fixture-service
  namespace: fixture
  annotations: {open-bank.tech/port-scoped-ingress: 'true'}
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: fixture-service}
    spec:
      containers:
        - name: fixture-service
          ports:
            - {name: http, containerPort: 8117}
            - {name: https, containerPort: 8443}
        - name: opa
          ports:
            - {name: opa, containerPort: 8181}
            - {name: opa-diagnostics, containerPort: 8282}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: payment, namespace: payments}
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: payment}
    spec:
      containers:
        - name: payment
          env: [{name: TARGET_URL, value: 'https://fixture-service.fixture.svc:8443'}]
---
apiVersion: v1
kind: Service
metadata: {name: fixture-service, namespace: fixture}
spec:
  selector: {app.kubernetes.io/name: fixture-service}
  ports:
    - {port: 8443, targetPort: https}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: scanner, namespace: security-scanner}
spec:
  template:
    spec:
      containers:
        - name: scanner
          env: [{name: TARGET_URL, value: 'http://fixture-service.fixture.svc:8117'}]
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: unknown-port
  namespace: legacy
  annotations: {open-bank.tech/service-dependencies: fixture/fixture-service}
spec:
  template:
    spec:
      containers: [{name: legacy}]
""", encoding="utf-8")
        previous_components, previous_argv = COMPONENTS, sys.argv
        try:
            globals()["COMPONENTS"] = temp_dir
            sys.argv = [sys.argv[0]]
            main()
        finally:
            globals()["COMPONENTS"] = previous_components
            sys.argv = previous_argv
        documents = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
        policy = next(doc for doc in documents if doc["metadata"]["name"] == "fixture-service-ingress-allow-list")
        def allowed(namespace):
            return sorted({port["port"] for rule in policy["spec"]["ingress"]
                           for peer in rule.get("from", [])
                           if peer.get("namespaceSelector", {}).get("matchLabels", {}).get(
                               "kubernetes.io/metadata.name") == namespace
                           for port in rule.get("ports", [])})
        case("mTLS caller does not inherit HTTP", allowed("payments"), [8443])
        case("HTTP scanner does not inherit mTLS", allowed("security-scanner"), [8117])
        case("portless declaration stays conservative", allowed("legacy"), [8117, 8443])
        case("OPA decision and diagnostics are not BFF application ports", allowed("admin-ui"), [8117, 8443])
        source = component / "workloads.yaml"
        original_fixture = source.read_text(encoding="utf-8")
        source.write_text(original_fixture.replace(
            "annotations: {open-bank.tech/port-scoped-ingress: 'true'}",
            "annotations: {open-bank.tech/port-scoped-ingress: 'true', open-bank.tech/workload-scoped-ingress-ports: https}",
        ), encoding="utf-8")
        try:
            globals()["COMPONENTS"] = temp_dir
            sys.argv = [sys.argv[0]]
            main()
        finally:
            globals()["COMPONENTS"] = previous_components
            sys.argv = previous_argv
        documents = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
        policy = next(doc for doc in documents if doc["metadata"]["name"] == "fixture-service-ingress-allow-list")
        rules = policy["spec"]["ingress"]
        case("workload-only port remains reachable from the declared caller", allowed("payments"), [8443])
        case("workload-only port is absent from BFF and portless edges",
             (allowed("admin-ui"), allowed("legacy")), ([8117], [8117]))
        case("workload-only port has no same-namespace wildcard", rules[0].get("ports"),
             [{"protocol": "TCP", "port": 8117}, {"protocol": "TCP", "port": 8181},
              {"protocol": "TCP", "port": 8282}])
        case("workload-only port has one namespace-and-pod peer",
             [rule["from"] for rule in rules if {"protocol": "TCP", "port": 8443} in rule.get("ports", [])],
             [[{"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "payments"}},
                "podSelector": {"matchLabels": {"app.kubernetes.io/name": "payment"}}}]])
        source.write_text(original_fixture.replace("8117", "8080"), encoding="utf-8")
        try:
            globals()["COMPONENTS"] = temp_dir
            sys.argv = [sys.argv[0]]
            main()
        finally:
            globals()["COMPONENTS"] = previous_components
            sys.argv = previous_argv
        documents = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
        policy = next(doc for doc in documents if doc["metadata"]["name"] == "fixture-service-ingress-allow-list")
        case("ordinary HTTP 8080 remains reachable from its caller", allowed("security-scanner"), [8080])
        case("HTTP 8080 BFF discovery excludes both OPA ports", allowed("admin-ui"), [8080, 8443])
        source.write_text(original_fixture, encoding="utf-8")
        source.write_text(source.read_text(encoding="utf-8").replace(
            "  annotations: {open-bank.tech/port-scoped-ingress: 'true'}\n", ""), encoding="utf-8")
        try:
            globals()["COMPONENTS"] = temp_dir
            sys.argv = [sys.argv[0]]
            main()
        finally:
            globals()["COMPONENTS"] = previous_components
            sys.argv = previous_argv
        documents = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
        policy = next(doc for doc in documents if doc["metadata"]["name"] == "fixture-service-ingress-allow-list")
        case("non-opted workload retains both ports", allowed("payments"), [8117, 8443])

    # A store annotated with open-bank.tech/same-namespace-ingress-from admits ONLY that workload
    # from its own namespace; without the annotation every co-tenant pod is admitted (#16791).
    with tempfile.TemporaryDirectory() as temp_dir:
        component = pathlib.Path(temp_dir) / "fixture"
        component.mkdir()
        source = component / "workloads.yaml"
        source.write_text("""\
apiVersion: apps/v1
kind: Deployment
metadata:
  name: fixture-store
  namespace: fixture
  annotations: {open-bank.tech/same-namespace-ingress-from: fixture-owner}
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: fixture-store}
    spec:
      containers:
        - name: store
          ports: [{name: redis, containerPort: 6379}]
""", encoding="utf-8")

        def store_ingress():
            previous_components, previous_argv = COMPONENTS, sys.argv
            try:
                globals()["COMPONENTS"] = temp_dir
                sys.argv = [sys.argv[0]]
                main()
            finally:
                globals()["COMPONENTS"] = previous_components
                sys.argv = previous_argv
            docs = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
            pol = next(d for d in docs if d["metadata"]["name"] == "fixture-store-ingress-allow-list")
            return pol["spec"]["ingress"]

        def same_ns_from():
            return [(peer.get("podSelector"), sorted(p["port"] for p in rule.get("ports", [])))
                    for rule in store_ingress() for peer in rule["from"]
                    if "podSelector" in peer and "namespaceSelector" not in peer]

        case("annotated store admits only its named same-namespace client, on its datastore port only",
             same_ns_from(), [({"matchLabels": {"app.kubernetes.io/name": "fixture-owner"}}, [6379])])
        store_manifest = source.read_text(encoding="utf-8")
        source.write_text(store_manifest.replace("name: redis, containerPort: 6379", "name: clamav, containerPort: 3310"),
                          encoding="utf-8")
        case("clamd wire ingress admits only the named client, never Admin UI", store_ingress(), [{
            "from": [{"podSelector": {"matchLabels": {"app.kubernetes.io/name": "fixture-owner"}}}],
            "ports": [{"protocol": "TCP", "port": 3310}],
        }])
        source.write_text(store_manifest.replace(
            "  annotations: {open-bank.tech/same-namespace-ingress-from: fixture-owner}\n", ""), encoding="utf-8")
        case("unannotated store keeps the open same-namespace rule", same_ns_from(), [({}, [])])
        text = source.read_text(encoding="utf-8")
        source.write_text(text.replace(
            "metadata:\n  name: fixture-store\n",
            "metadata:\n  name: fixture-store\n"
            "  annotations: {open-bank.tech/same-namespace-ingress-from: 'fixture-owner, fixture-store'}\n", 1),
            encoding="utf-8")
        case("a comma list admits each named peer and nothing else", same_ns_from(), [
            ({"matchLabels": {"app.kubernetes.io/name": "fixture-owner"}}, [6379]),
            ({"matchLabels": {"app.kubernetes.io/name": "fixture-store"}}, [6379]),
        ])

    # A workload annotated open-bank.tech/metrics-ingress-prometheus-only exposes its scraped port to
    # the Prometheus pods only: no admin-ui rule, and the observability peer carries a podSelector.
    with tempfile.TemporaryDirectory() as temp_dir:
        component = pathlib.Path(temp_dir) / "fixture"
        component.mkdir()
        source = component / "workloads.yaml"
        source.write_text("""\
apiVersion: apps/v1
kind: Deployment
metadata:
  name: fixture-cache
  namespace: fixture
  annotations: {open-bank.tech/metrics-ingress-prometheus-only: 'true'}
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: fixture-cache}
    spec:
      containers:
        - name: store
          ports: [{name: redis, containerPort: 6379}]
        - name: exporter
          ports: [{name: redis-metrics, containerPort: 9121}]
---
apiVersion: monitoring.coreos.com/v1
kind: PodMonitor
metadata:
  name: fixture-cache-metrics
  namespace: fixture
spec:
  selector:
    matchLabels: {app.kubernetes.io/name: fixture-cache}
  podMetricsEndpoints:
    - port: redis-metrics
""", encoding="utf-8")

        def port_peers():
            previous_components, previous_argv = COMPONENTS, sys.argv
            try:
                globals()["COMPONENTS"] = temp_dir
                sys.argv = [sys.argv[0]]
                main()
            finally:
                globals()["COMPONENTS"] = previous_components
                sys.argv = previous_argv
            docs = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
            pol = next(d for d in docs if d["metadata"]["name"] == "fixture-cache-ingress-allow-list")
            return sorted(
                (peer.get("namespaceSelector", {}).get("matchLabels", {}).get("kubernetes.io/metadata.name", ""),
                 bool(peer.get("podSelector")))
                for rule in pol["spec"]["ingress"] if any(p.get("port") == 9121 for p in rule.get("ports", []))
                for peer in rule["from"])

        case("prometheus-only metrics port admits only Prometheus pods", port_peers(), [("observability", True)])
        source.write_text(source.read_text(encoding="utf-8").replace(
            "  annotations: {open-bank.tech/metrics-ingress-prometheus-only: 'true'}\n", ""), encoding="utf-8")
        case("unannotated metrics port keeps admin-ui and all of observability", port_peers(),
             [("admin-ui", False), ("observability", False)])

    # Immutable Temporal workers carry their own management-only ingress policy. A generated
    # allow-list would add same-namespace and admin-ui access to application ports that must
    # not be reachable there; outbound dependency extraction still needs their Deployment docs.
    with tempfile.TemporaryDirectory() as temp_dir:
        component = pathlib.Path(temp_dir) / "fixture"
        component.mkdir()
        (component / "workloads.yaml").write_text("""\
apiVersion: apps/v1
kind: Deployment
metadata:
  name: fixture-worker
  namespace: fixture
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: fixture-worker}
      annotations:
        openbank.tech/worker-image-digest: sha256:0123456789abcdef
    spec:
      containers:
        - name: worker
          ports:
            - {name: http, containerPort: 8102}
            - {name: management, containerPort: 8085}
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: fixture-api, namespace: fixture}
spec:
  template:
    metadata:
      labels: {app.kubernetes.io/name: fixture-api}
    spec:
      containers:
        - name: api
          ports: [{name: http, containerPort: 8102}]
""", encoding="utf-8")
        previous_components, previous_argv = COMPONENTS, sys.argv
        try:
            globals()["COMPONENTS"] = temp_dir
            sys.argv = [sys.argv[0]]
            main()
        finally:
            globals()["COMPONENTS"] = previous_components
            sys.argv = previous_argv
        documents = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
        names = sorted(doc["metadata"]["name"] for doc in documents)
        case("immutable worker is excluded from generated ingress allow-lists", names,
             ["fixture-api-ingress-allow-list"])

    # Callers deployed outside the tree: admitted on their declared callee and no other, and refused
    # when the callee port is unknown or when the caller's own manifests arrive.
    def out_of_tree(callers, caller_manifest=""):
        def workload(ns, name, port):
            return ("apiVersion: apps/v1\nkind: Deployment\n"
                    f"metadata: {{name: {name}, namespace: {ns}}}\n"
                    f"spec: {{template: {{metadata: {{labels: {{app.kubernetes.io/name: {name}}}}}, "
                    f"spec: {{containers: [{{name: c, ports: [{{name: http, containerPort: {port}}}]}}]}}}}}}\n")
        with tempfile.TemporaryDirectory() as temp_dir:
            component = pathlib.Path(temp_dir) / "fixture"
            component.mkdir()
            docs = [workload("callee", "named", 8101), workload("callee", "bystander", 8102), caller_manifest]
            (component / "workloads.yaml").write_text("---\n".join(d for d in docs if d), encoding="utf-8")
            saved = COMPONENTS, OUT_OF_TREE_CALLERS, sys.argv
            try:
                globals().update(COMPONENTS=temp_dir, OUT_OF_TREE_CALLERS=callers)
                sys.argv = [sys.argv[0]]
                main()
            except ValueError as exc:
                return str(exc).split(":")[0].split(",")[0]
            finally:
                globals().update(COMPONENTS=saved[0], OUT_OF_TREE_CALLERS=saved[1])
                sys.argv = saved[2]
            rendered = yaml.safe_load_all((component / "network-policies.yaml").read_text(encoding="utf-8"))
            return [(d["metadata"]["name"], peer.get("podSelector", {}).get("matchLabels"), rule.get("ports"))
                    for d in rendered for rule in d["spec"].get("ingress") or [] for peer in rule.get("from") or []
                    if "outside" in yaml.dump(peer)]

    declared = [("outside", "caller", "callee", "named", 8101, "fixture")]
    case("an out-of-tree caller is admitted as its own pods, to its declared callee and port only",
         out_of_tree(declared),
         [("named-ingress-allow-list", {"app.kubernetes.io/name": "caller"}, [{"protocol": "TCP", "port": 8101}])])
    case("without the declaration the caller is not admitted", out_of_tree([]), [])
    case("an out-of-tree edge to an unknown port is refused",
         out_of_tree([("outside", "caller", "callee", "named", 9999, "fixture")]),
         "OUT_OF_TREE_CALLERS names unknown workload port callee/named")
    case("an out-of-tree caller that joined the tree is refused",
         out_of_tree(declared, "apiVersion: apps/v1\nkind: Deployment\nmetadata: {name: x, namespace: outside}\n"
                               "spec: {template: {spec: {containers: [{name: c}]}}}\n"),
         "OUT_OF_TREE_CALLERS names outside")

    def hand_kept(values, callers, pods="caller"):
        doc = {"kind": "NetworkPolicy", "metadata": {"name": "temporal-platform-ingress", "namespace": "temporal"},
               "spec": {"ingress": [{"ports": [{"port": 7233}], "from": [{"namespaceSelector": {"matchExpressions": [
                   {"key": "kubernetes.io/metadata.name", "operator": "In",
                    "values": [v for v in values or [] if v != "outside"]}]}}]}]}}
        if "outside" in (values or []):
            doc["spec"]["ingress"][0]["from"].append(
                {"namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "outside"}}}
                | ({"podSelector": {"matchLabels": {"app.kubernetes.io/name": pods}}} if pods else {}))
        saved = COMPONENTS
        with tempfile.TemporaryDirectory() as temp_dir:
            (pathlib.Path(temp_dir) / "temporal").mkdir()
            if values is not None:
                (pathlib.Path(temp_dir) / "temporal" / "temporal-network-policies.yaml").write_text(
                    yaml.dump(doc), encoding="utf-8")
            globals().update(COMPONENTS=temp_dir, OUT_OF_TREE_CALLERS=callers)
            try:
                check_hand_kept_callers({"intree"})
            except ValueError as exc:
                return " ".join(str(exc).split()[1:4])
            finally:
                globals().update(COMPONENTS=saved, OUT_OF_TREE_CALLERS=[])
        return "ok"

    edge = [("outside", "caller", "temporal", "temporal-frontend", 7233, "fixture")]
    case("a hand-kept list with in-tree and declared callers passes", hand_kept(["intree", "outside"], edge), "ok")
    case("a hand-kept caller whose declaration was removed is refused", hand_kept(["intree", "outside"], []),
         "admits outside/caller, which")
    case("a declared caller admitted as a whole namespace is refused", hand_kept(["intree", "outside"], edge, None),
         "does not admit")
    case("a declared caller admitted under another pod name is refused",
         hand_kept(["intree", "outside"], edge, "other"), "does not admit")
    case("a component whose hand-kept policy is gone is refused", hand_kept(None, edge), "not found in")
    case("a declared caller missing from the hand-kept list is refused", hand_kept(["intree"], edge),
         "does not admit")

    if fails:
        for f in fails:
            sys.stderr.write(f"::error::self-test: {f}\n")
        sys.stderr.write(f"self-test FAILED ({len(fails)} case(s))\n")
        return 1
    print("self-test ok: dependency extraction, atomic publication, named clients, out-of-tree callers, "
          "workload and metrics port scoping")
    return 0

def policy_owner_dir(path, owners):
    """Explicit split-component ownership keeps existing policy resources with their owner App.

    The workload manifest path can change during an image-pin handoff without moving the
    NetworkPolicy. Resolve only exact component directories, never a path glob or namespace.
    """
    directory = os.path.dirname(path)
    component = os.path.relpath(directory, COMPONENTS)
    owner = owners.get(component)
    if owner is None:
        return directory
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]*", owner) or owner == component:
        raise ValueError(f"invalid network-policy owner for {component}")
    target = os.path.join(COMPONENTS, owner)
    if not os.path.isdir(target):
        raise ValueError(f"network-policy owner {owner} for {component} does not exist")
    return target


def main():
    if "--self-test" in sys.argv:
        sys.exit(self_test())

    docs = load_docs()
    owners = json.loads(pathlib.Path(ROOT, "scripts", "network-policy-owners.json").read_text())

    # workload key: (ns, app.kubernetes.io/name) -> {"ports": {name: num}}
    workloads = {}
    # ns -> components/<dir> that declares its workloads (dir name != ns for
    # e.g. keycloak->iam, kafka->messaging, sanctions-service->sanctions)
    ns_dir = {}
    # service key: (ns, svc-name) -> {"selector": {...}, "ports": [(port, targetPort)]}
    services = {}
    # edges: (callee_ns, callee_svc) -> set of caller namespaces
    edges = defaultdict(set)
    edge_ports = defaultdict(set)  # (callee_ns, callee_svc, caller_ns) -> service ports
    workload_edges = defaultdict(set)  # (callee_ns, callee_svc, service port) -> (caller_ns, caller label)
    unscoped_edges = set()  # annotations and URLs without a port retain every HTTP port
    ingress_backends = defaultdict(set)  # (ns, svc-name) -> ports
    gateway_backends = defaultdict(set)  # (ns, svc-name) -> ports named by an HTTPRoute
    http_scaled_targets = set()  # (ns, app.kubernetes.io/name) fronted by an HTTPScaledObject
    # ns -> the broker ports that namespace's clients actually name in their bootstrap URLs.
    # The port is DERIVED rather than hardcoded (#3393): this rule used to emit a literal
    # `port: 9092` for every client while 35 of 37 bootstrap URLs said 9093, so the allow-list
    # named the right namespaces on the wrong port. It only ever looked like it worked because
    # Strimzi's own `openbank-cluster-network-policy-kafka` opens both ports with no `from`
    # selector and NetworkPolicies union — the same blanket policy this file's ConfigMap note
    # already admits it is riding on. Hardcoding a port here is therefore a defect that cannot
    # show up until the day that blanket policy is tightened, which is when the whole fleet's
    # Kafka traffic would drop at once.
    kafka_client_ports = defaultdict(set)
    # components/<dir> that declares the Strimzi `Kafka` CR — the broker pods are
    # operator-managed (no Deployment), so the derived broker policy has no workload
    # directory of its own to inherit.
    kafka_dir = None
    # Prometheus scrape edges declared by Pod/ServiceMonitors:
    #   (target_ns, app.kubernetes.io/name) -> set of port NAMES Prometheus scrapes.
    # Resolved to container ports after the workload table is built, then admitted
    # from the observability namespace alongside the management port.
    monitors = []  # (target_namespaces, app-name, [port-names])

    for path, doc in docs:
        kind = doc.get("kind")
        meta = doc.get("metadata", {}) or {}
        ns = meta.get("namespace")

        if kind in ("Deployment", "StatefulSet", "Rollout") and ns:
            # A URL injected from a runtime Secret cannot be parsed from a tracked
            # manifest. Declare its service identity without recording the hostname.
            for dependency in (meta.get("annotations", {}) or {}).get("open-bank.tech/service-dependencies", "").split(","):
                dependency = dependency.strip()
                if not dependency:
                    continue
                if not re.fullmatch(r"[a-z0-9-]+/[a-z0-9-]+", dependency):
                    raise ValueError(f"invalid service dependency on {path}: {dependency}")
                callee_ns, svc = dependency.split("/", 1)
                if callee_ns != ns:
                    edges[(callee_ns, svc)].add(ns)
                    unscoped_edges.add((callee_ns, svc, ns))
            tpl = doc.get("spec", {}).get("template", {}) or {}
            labels = (tpl.get("metadata", {}) or {}).get("labels", {}) or {}
            name = labels.get("app.kubernetes.io/name") or meta.get("name")
            ports = {}
            blob_parts = []
            for c in (tpl.get("spec", {}) or {}).get("containers", []) or []:
                for p in c.get("ports", []) or []:
                    if p.get("containerPort"):
                        ports[p.get("name") or str(p["containerPort"])] = p["containerPort"]
                for e in c.get("env", []) or []:
                    v = e.get("value")
                    if isinstance(v, str):
                        blob_parts.append(v)
            annotations = meta.get("annotations", {}) or {}
            template_annotations = (tpl.get("metadata", {}) or {}).get("annotations", {}) or {}
            scoped_names = annotations.get("open-bank.tech/workload-scoped-ingress-ports", "").split(",")
            scoped_names = {port_name.strip() for port_name in scoped_names if port_name.strip()}
            unknown_ports = scoped_names - ports.keys()
            if unknown_ports:
                raise ValueError(f"unknown workload-scoped ingress ports on {path}: {sorted(unknown_ports)}")
            workloads[(ns, name)] = {
                "ports": ports,
                "workload_scoped_ports": {ports[port_name] for port_name in scoped_names},
                "dir": policy_owner_dir(path, owners),
                # Roll out per-caller port scoping service by service. Other multi-port
                # workloads may have callers hidden in Secrets or runtime discovery.
                "port_scoped": annotations.get(
                    "open-bank.tech/port-scoped-ingress") == "true",
                # These workers own a renderer-supplied management-only ingress policy. Keep
                # scanning their outbound declarations, but never add broader ingress authority.
                "immutable_worker": "openbank.tech/worker-image-digest" in template_annotations,
                # A store that exactly ONE workload may talk to (e.g. mcp-valkey, the customer
                # channel's replay store): its same-namespace rule names that workload instead of
                # every co-tenant pod in a shared namespace (#16791).
                "same_ns_from": (annotations.get(
                    "open-bank.tech/same-namespace-ingress-from") or "").strip() or None,
                # Scraped ports of this workload are reachable ONLY from the in-cluster Prometheus pods,
                # never from admin-ui BFF discovery nor from every pod in observability (#16791: an
                # exporter port must not be a reachable endpoint for anything but its scraper).
                "metrics_prometheus_only": annotations.get(
                    "open-bank.tech/metrics-ingress-prometheus-only") == "true",
            }
            ns_dir.setdefault(ns, policy_owner_dir(path, owners))
            blob = "\n".join(blob_parts)
            for svc, callee_ns, port in URL_RE.findall(blob):
                caller_label = labels.get("app.kubernetes.io/name")
                if port and caller_label:
                    workload_edges[(callee_ns, svc, int(port))].add((ns, caller_label))
                if callee_ns == ns:
                    continue  # ordinary same-namespace ports are admitted below
                edges[(callee_ns, svc)].add(ns)
                if port:
                    edge_ports[(callee_ns, svc, ns)].add(int(port))
                else:
                    unscoped_edges.add((callee_ns, svc, ns))
            for _, kns, kport in KAFKA_RE.findall(blob):
                if kns == MESSAGING_NS:
                    kafka_client_ports[ns].add(int(kport))

        elif kind in ("CronJob", "Job") and ns:
            # A batch workload CALLS services exactly like a Deployment does, but it was
            # invisible here: only Deployment/StatefulSet/Rollout env was scanned. Measured
            # 2026-10-01: vault/secret-rotator calls http://keycloak.iam.svc:8080, no
            # vault -> iam edge was ever generated, keycloak's derived ingress allow-list
            # dropped the packets, and the ADR-0099 client-secret rotation had never once
            # succeeded (openbao-config Degraded). Only the CALLER side is taken from a batch
            # workload — it serves nothing, so it registers no workload/ports of its own.
            tpl = job_pod_template(doc)
            blob = "\n".join(
                e["value"]
                for c in ((tpl.get("spec", {}) or {}).get("containers", []) or [])
                + ((tpl.get("spec", {}) or {}).get("initContainers", []) or [])
                for e in (c.get("env", []) or [])
                if isinstance(e.get("value"), str)
            )
            ns_dir.setdefault(ns, os.path.dirname(path))
            for svc, callee_ns, port in URL_RE.findall(blob):
                if callee_ns == ns:
                    continue
                edges[(callee_ns, svc)].add(ns)
                if port:
                    edge_ports[(callee_ns, svc, ns)].add(int(port))
                else:
                    unscoped_edges.add((callee_ns, svc, ns))
            for _, kns, kport in KAFKA_RE.findall(blob):
                if kns == MESSAGING_NS:
                    kafka_client_ports[ns].add(int(kport))

        elif kind == "ConfigMap" and ns:
            # A Kafka client edge is NOT always visible in Deployment env (issue #2163).
            # analytics-sink supplies its bootstrap URL through an `override.properties`
            # ConfigMap mounted via QUARKUS_CONFIG_LOCATIONS, precisely because SmallRye's
            # env-var reverse-mapping is ambiguous for its hyphenated channel name (#686) —
            # so scanning env alone made a live consumer structurally invisible and left
            # `analytics` out of the derived broker allow-list.
            #
            # It is not an outage today only because Strimzi's own
            # openbank-cluster-network-policy-kafka opens 9092/9093 with no `from` selector
            # and NetworkPolicies union. The defect is that the derived file reads as an
            # exhaustive inventory of Kafka clients and is not one — so the day that blanket
            # policy is tightened (a reasonable hardening step) the missing edges become a
            # silent outage with no warning from the generator.
            #
            # ConfigMaps are namespaced, so the client namespace is the ConfigMap's own — no
            # mount-tracing needed. A ConfigMap naming the broker in a namespace that does not
            # actually talk to it would over-admit by one namespace; an unmounted ConfigMap
            # naming the broker is not a shape this tree has, and over-admitting is the safe
            # direction for an allow-list compared with silently omitting a live consumer.
            for v in (doc.get("data") or {}).values():
                if not isinstance(v, str):
                    continue
                for _, kns, kport in KAFKA_RE.findall(v):
                    if kns == MESSAGING_NS:
                        kafka_client_ports[ns].add(int(kport))

        elif kind == "Kafka" and ns == MESSAGING_NS:
            kafka_dir = os.path.dirname(path)

        elif kind == "Service" and ns:
            spec = doc.get("spec", {}) or {}
            services[(ns, meta.get("name"))] = {
                "selector": spec.get("selector", {}) or {},
                "ports": [
                    (p.get("port"), p.get("targetPort", p.get("port")))
                    for p in spec.get("ports", []) or []
                ],
            }

        elif kind in ("PodMonitor", "ServiceMonitor"):
            spec = doc.get("spec", {}) or {}
            app = ((spec.get("selector", {}) or {})
                   .get("matchLabels", {}) or {}).get("app.kubernetes.io/name")
            if not app:
                continue  # only label-selected monitors are derivable here
            target_ns = (spec.get("namespaceSelector", {}) or {}).get("matchNames") or ([ns] if ns else [])
            eps = spec.get("podMetricsEndpoints") or spec.get("endpoints") or []
            port_names = [e.get("port") for e in eps if e.get("port")]
            if target_ns and port_names:
                monitors.append((target_ns, app, port_names))

        elif kind == "Ingress" and ns:
            for rule in (doc.get("spec", {}) or {}).get("rules", []) or []:
                for p in ((rule.get("http", {}) or {}).get("paths", []) or []):
                    be = (p.get("backend", {}) or {}).get("service", {}) or {}
                    if be.get("name"):
                        port = (be.get("port", {}) or {}).get("number")
                        ingress_backends[(ns, be["name"])].add(port)

        elif kind == "HTTPRoute" and ns:
            for bns, svc, port in httproute_backends(doc):
                gateway_backends[(bns, svc)].add(port)

        elif kind == "SecurityPolicy" and ns:
            for bns, svc, port in securitypolicy_extauth_backends(doc):
                gateway_backends[(bns, svc)].add(port)

        elif kind == "HTTPScaledObject" and ns:
            # ADR-0083 T1 pilot: the KEDA HTTP add-on interceptor
            # (keda-add-ons-http-interceptor.keda.svc) is the actual caller once the
            # scaleTargetRef workload scales 0 -> 1. It is not a Deployment env edge, so
            # it can't be picked up by the URL_RE scan above — derive it from the
            # HTTPScaledObject itself instead.
            labels = meta.get("labels", {}) or {}
            target = (doc.get("spec", {}) or {}).get("scaleTargetRef", {}) or {}
            name = labels.get("app.kubernetes.io/name") or target.get("service") or target.get("name")
            if name:
                http_scaled_targets.add((ns, name))

    for callee_ns, wl_name, port, _why in ARC_RUNNER_CALLEES:
        # Fail loudly on a rename: a declared edge to a workload that no longer exists
        # would otherwise generate nothing and the workflow would time out in CI. A tree
        # without the namespace at all (the self-test fixture) declares nothing to check.
        if not any(ns == callee_ns for ns, _ in workloads):
            continue
        if (callee_ns, wl_name) not in workloads:
            raise ValueError(f"ARC_RUNNER_CALLEES names unknown workload {callee_ns}/{wl_name}")
        edges[(callee_ns, wl_name)].add(ARC_RUNNER_NS)
        edge_ports[(callee_ns, wl_name, ARC_RUNNER_NS)].add(port)

    out_of_tree_peers = defaultdict(set)  # (callee_ns, callee workload, pod port) -> (caller_ns, caller label)
    for caller_ns, caller, callee_ns, wl_name, port, _why in OUT_OF_TREE_CALLERS:
        if any(ns == caller_ns for ns, _ in workloads):
            raise ValueError(f"OUT_OF_TREE_CALLERS names {caller_ns}, which now has workloads in "
                             f"this tree: remove the entry and declare the URL in its env")
        if (callee_ns, wl_name) in HAND_KEPT_CALLEES:
            continue  # no generated policy to extend; check_hand_kept_callers holds it below
        if not any(ns == callee_ns for ns, _ in workloads):
            continue  # a fixture tree without the namespace, as for ARC_RUNNER_CALLEES
        callee = workloads.get((callee_ns, wl_name))
        if callee is None or port not in callee["ports"].values():
            raise ValueError(f"OUT_OF_TREE_CALLERS names unknown workload port {callee_ns}/{wl_name}:{port}")
        out_of_tree_peers[(callee_ns, wl_name, port)].add((caller_ns, caller))
    check_hand_kept_callers({ns for ns, _ in workloads})

    def resolve_pod_port(ns, svc_name, svc_port):
        """Service port -> containerPort on the selected workload."""
        svc = services.get((ns, svc_name))
        if not svc:
            return svc_port
        for port, target in svc["ports"]:
            if svc_port in (None, port):
                if isinstance(target, int):
                    return target
                wl_name = svc["selector"].get("app.kubernetes.io/name", svc_name)
                wl = workloads.get((ns, wl_name))
                if wl and target in wl["ports"]:
                    return wl["ports"][target]
        return svc_port

    def ns_peer(name):
        return {
            "namespaceSelector": {
                "matchLabels": {"kubernetes.io/metadata.name": name}
            }
        }

    # ── resolve monitor port NAMES to container ports per workload ───────────
    # (target_ns, app-name) -> {container ports Prometheus scrapes}. A PodMonitor
    # names a container port directly; a ServiceMonitor names a Service port, which
    # we map through the Service to its targetPort. Either way the result is the
    # pod port the scrape lands on, which is what the NetworkPolicy must admit.
    scrape_ports = defaultdict(set)
    for target_ns, app, port_names in monitors:
        for tns in target_ns:
            wl = workloads.get((tns, app))
            for pn in port_names:
                cp = None
                if wl and pn in wl["ports"]:
                    cp = wl["ports"][pn]                  # PodMonitor: container port name
                else:
                    # ServiceMonitor: the endpoint names a SERVICE port. We don't track
                    # service port names here, so resolve only when the Service exposes a
                    # single (unambiguous) port — emit nothing rather than guess wrong for
                    # a multi-port service.
                    svc = services.get((tns, app))
                    if svc and len(svc["ports"]) == 1:
                        cp = resolve_pod_port(tns, app, svc["ports"][0][0])
                if cp:
                    scrape_ports[(tns, app)].add(cp)

    # ── emit one file per COMPONENT DIRECTORY that has workloads ────────────
    # Keyed by the reviewed policy owner (normally the workload directory), not by namespace: each
    # components/<dir> is its own ArgoCD Application (`path: .../components/<dir>`,
    # automated + prune), so keying by namespace made one Application own the policy
    # protecting another Application's workload. `platform` is shared by agent, ap2,
    # copilot and mcp, and the whole namespace's allow-lists landed in
    # components/agent/ (first directory alphabetically) — which is why
    # `components/mcp/` looked like it shipped no NetworkPolicy while
    # mcp-service-ingress-allow-list was in fact live (issue #2207).
    by_dir = defaultdict(list)

    # CI infrastructure is reached by ARC runner pods whose namespace lives
    # outside GitOps (tofu-managed) — a derived allow-list cannot see them and
    # would cut CI off the moment enforcement is enabled. Out of scope here.
    skip_ns = {"registry-cache", "gradle-build-cache", "external-dns"}

    for (ns, wl_name), wl in sorted(workloads.items()):
        if ns in skip_ns:
            continue
        if (ns, wl_name) == ("mcp-synthetic-sandbox", "mcp-synthetic-router"):
            # The private router admits only the fixture runner on TLS. A generated
            # same-namespace or Admin UI policy would add parallel ingress authority.
            continue
        if wl.get("immutable_worker"):
            # NetworkPolicies are additive: even a management allow-list here would duplicate
            # authority, while the ordinary same-namespace/BFF rules would expose worker APIs.
            continue
        # The fleet PodMonitor scrapes the port NAMED "management" — 8085 by
        # convention, but some workloads expose it on a different number (e.g.
        # clearing-simulator on 8087). Resolve it by name so the management port is
        # admitted to observability (not callers) regardless of its number, and is
        # not mistaken for a service HTTP port below.
        mgmt_port = wl["ports"].get("management")
        if mgmt_port is None and MGMT_PORT in wl["ports"].values():
            mgmt_port = MGMT_PORT
        internal_only_ports = {
            p for n, p in wl["ports"].items()
            if n in INTERNAL_ONLY_PORT_NAMES or n in SIDECAR_LOCAL_ONLY_PORT_NAMES
        }
        prom_only_ports = set(scrape_ports.get((ns, wl_name), set())) if wl.get("metrics_prometheus_only") else set()
        declared_http_ports = {
            p for p in wl["ports"].values()
            if p != mgmt_port and p not in internal_only_ports and p not in prom_only_ports
        }
        workload_scoped_ports = wl["workload_scoped_ports"]
        if workload_scoped_ports - declared_http_ports:
            raise ValueError(f"{ns}/{wl_name} workload-scoped ingress requires an application port")
        http_ports = sorted(declared_http_ports - workload_scoped_ports)
        callers = sorted(edges.get((ns, wl_name), set()) - {ns})
        ing_ports = {
            resolve_pod_port(ns, wl_name, p)
            for p in ingress_backends.get((ns, wl_name), set())
        }
        gw_ports = {
            resolve_pod_port(ns, wl_name, p)
            for p in gateway_backends.get((ns, wl_name), set())
        }

        if wl.get("same_ns_from"):
            # A named store peer must never receive access to a workload-scoped or metrics port.
            client_ports = (internal_only_ports or (set(wl["ports"].values()) - {mgmt_port}))
            client_ports = sorted(client_ports - workload_scoped_ports - prom_only_ports)
            # Comma-separated: a replicated store names its client AND itself (replication, Sentinel).
            peers = [n.strip() for n in wl["same_ns_from"].split(",") if n.strip()]
            rules = [{
                "from": [{"podSelector": {"matchLabels": {"app.kubernetes.io/name": n}}} for n in peers],
                "ports": [{"protocol": "TCP", "port": p} for p in client_ports],
            }] if client_ports else []
        else:
            rules = [{"from": [{"podSelector": {}}]}]  # same-namespace
            if workload_scoped_ports:
                same_namespace_ports = sorted(set(wl["ports"].values()) - workload_scoped_ports - prom_only_ports)
                rules = [{
                    "from": [{"podSelector": {}}],
                    "ports": [{"protocol": "TCP", "port": port} for port in same_namespace_ports],
                }] if same_namespace_ports else []
        if http_ports:
            port_callers = {port: {ADMIN_UI_NS} for port in http_ports}  # BFF dynamic discovery
            for caller in callers:
                edge = (ns, wl_name, caller)
                declared = {resolve_pod_port(ns, wl_name, port) for port in edge_ports[edge]}
                # An annotation or URL without a port is deliberately conservative. A port
                # not exposed by this workload also needs the old all-port behavior rather
                # than silently dropping a declared caller on an unresolved Service alias.
                if declared and declared <= workload_scoped_ports and edge not in unscoped_edges:
                    continue
                allowed = (set(http_ports) if not wl["port_scoped"] or edge in unscoped_edges or not declared or
                           not declared.issubset(declared_http_ports) else declared & set(http_ports))
                for port in allowed:
                    port_callers[port].add(caller)
            if (ns, wl_name) in http_scaled_targets:
                for peers in port_callers.values():
                    peers.add(KEDA_NS)  # HTTP add-on interceptor (ADR-0083 T1)
            # Keep one rule when the caller set is identical across ports. Only a real
            # per-port difference splits it, avoiding gratuitous fleet-wide drift.
            groups = defaultdict(list)
            for port, peers in port_callers.items():
                ordered = tuple(sorted(peers - {ADMIN_UI_NS, KEDA_NS}) +
                                [ADMIN_UI_NS] + ([KEDA_NS] if KEDA_NS in peers else []))
                groups[ordered].append(port)
            for peer_names, ports in sorted(groups.items(), key=lambda item: min(item[1])):
                rules.append({
                    "from": [ns_peer(name) for name in peer_names],
                    "ports": [{"protocol": "TCP", "port": p} for p in sorted(ports)],
                })
        if workload_scoped_ports:
            if workload_scoped_ports & (ing_ports | gw_ports | scrape_ports.get((ns, wl_name), set())):
                raise ValueError(f"{ns}/{wl_name} workload-scoped ingress conflicts with a gateway, ingress or scrape")
            scoped_callers = defaultdict(set)
            for service_port, _ in services.get((ns, wl_name), {}).get("ports", []):
                port = resolve_pod_port(ns, wl_name, service_port)
                if port in workload_scoped_ports:
                    scoped_callers[port].update(workload_edges[(ns, wl_name, service_port)])
            for port, peers in sorted(scoped_callers.items()):
                if peers:
                    rules.append({
                        "from": [
                            ns_peer(caller_ns) | {"podSelector": {"matchLabels": {"app.kubernetes.io/name": caller}}}
                            for caller_ns, caller in sorted(peers)
                        ],
                        "ports": [{"protocol": "TCP", "port": port}],
                    })
        for port in sorted(set(wl["ports"].values())):
            if peers := out_of_tree_peers.get((ns, wl_name, port)):
                rules.append({
                    "from": [
                        ns_peer(caller_ns) | {"podSelector": {"matchLabels": {"app.kubernetes.io/name": caller}}}
                        for caller_ns, caller in sorted(peers)
                    ],
                    "ports": [{"protocol": "TCP", "port": port}],
                })
        # Prometheus scrape: the Quarkus management port (the fleet PodMonitor's
        # `port: management`, resolved by name above) plus any extra port a dedicated
        # Pod/ServiceMonitor targets (redis_exporter 9121, keycloak management 9000,
        # …). Without these the scrape is silently DROPPED by this very allow-list,
        # the target goes "context deadline exceeded", and TargetDown/PaymentServiceDown
        # fire as permanent false positives.
        obs_ports = set(scrape_ports.get((ns, wl_name), set()))
        if mgmt_port is not None:
            obs_ports.add(mgmt_port)
        if obs_ports:
            obs_peer = ns_peer(OBSERVABILITY_NS)
            if wl.get("metrics_prometheus_only"):
                obs_peer = {**obs_peer, "podSelector": {"matchLabels": dict(PROMETHEUS_POD_LABELS)}}
            rules.append({
                "from": [obs_peer],
                "ports": [{"protocol": "TCP", "port": p} for p in sorted(obs_ports)],
            })
        # security-scanner posture probe (#1811): openbank-security-scanner performs
        # read-only GET hygiene checks against the Quarkus management port (/q/health,
        # /q/health/ready, CWE-312 sensitive-data check). Grant it the management port
        # ONLY — never the API/http port — so it verifies liveness and health-endpoint
        # hygiene fleet-wide without widening the API attack surface of money-path
        # services. Scoped to workloads that actually expose a management port; the
        # scanner's targets are in its own config (not env), so this static edge is the
        # derivation point (the scanner namespace is not otherwise a declared caller).
        if mgmt_port is not None:
            rules.append({
                "from": [ns_peer(SECURITY_SCANNER_NS)],
                "ports": [{"protocol": "TCP", "port": mgmt_port}],
            })
        if ing_ports:
            rules.append({
                "from": [ns_peer(INGRESS_NS)],
                "ports": [{"protocol": "TCP", "port": p} for p in sorted(ing_ports)],
            })
        if gw_ports:
            rules.append({
                "from": [ns_peer(GATEWAY_NS)],
                "ports": [{"protocol": "TCP", "port": p} for p in sorted(gw_ports)],
            })

        by_dir[wl.get("dir") or ns_dir.get(ns)].append({
            "apiVersion": "networking.k8s.io/v1",
            "kind": "NetworkPolicy",
            "metadata": {
                "name": f"{wl_name}-ingress-allow-list",
                "namespace": ns,
                "labels": {
                    "app.kubernetes.io/part-of": ns,
                    "open-bank.tech/derived": "gen-network-policies",
                },
            },
            "spec": {
                "podSelector": {
                    "matchLabels": {"app.kubernetes.io/name": wl_name}
                },
                "policyTypes": ["Ingress"],
                "ingress": rules,
            },
        })

    # ── Strimzi broker: derived client set on the client listener ───────────
    if kafka_client_ports:
        # One rule per broker port, listing the namespaces that name THAT port. Grouping this
        # way keeps the allow-list honest in both directions: a namespace on 9093 is not
        # admitted to 9092, and a port no client names produces no rule at all — so the plain
        # listener's removal (#3393) empties itself out of this file instead of leaving a rule
        # nobody notices is stale.
        ports_to_clients = defaultdict(set)
        for client_ns, ports in kafka_client_ports.items():
            for port in ports:
                ports_to_clients[port].add(client_ns)
        by_dir[kafka_dir or ns_dir.get(MESSAGING_NS)].append({
            "apiVersion": "networking.k8s.io/v1",
            "kind": "NetworkPolicy",
            "metadata": {
                "name": "kafka-broker-ingress-allow-list",
                "namespace": MESSAGING_NS,
                "labels": {
                    "app.kubernetes.io/part-of": MESSAGING_NS,
                    "open-bank.tech/derived": "gen-network-policies",
                },
            },
            "spec": {
                "podSelector": {
                    "matchLabels": {"strimzi.io/cluster": "openbank-cluster"}
                },
                "policyTypes": ["Ingress"],
                "ingress": [
                    {"from": [{"podSelector": {}}]},  # operator/entity/kafka-ui
                    *[
                        {
                            "from": [ns_peer(c) for c in sorted(ports_to_clients[port])],
                            "ports": [{"protocol": "TCP", "port": port}],
                        }
                        for port in sorted(ports_to_clients)
                    ],
                ],
            },
        })

    written = set()
    for out_dir, policies in sorted(by_dir.items()):
        if not out_dir or not os.path.isdir(out_dir):
            names = ", ".join(p["metadata"]["name"] for p in policies)
            print(f"  warn: no components dir for {names} — skipping", file=sys.stderr)
            continue
        out = os.path.join(out_dir, "network-policies.yaml")
        policies.sort(key=lambda p: p["metadata"]["name"])
        # Gates share a checkout: collectors must never see a partially rendered file.
        write_policies(out, policies)
        written.add(os.path.realpath(out))
        print(f"wrote {os.path.relpath(out, ROOT)} ({len(policies)} policies)")

    # Prune a previously generated file whose workloads have moved out of that
    # directory — otherwise the stale copy keeps applying an allow-list the
    # generator no longer derives, and two ArgoCD Applications fight over the same
    # object. Hand-authored baselines (infrastructure namespaces, ADR-0081) do not
    # carry the DO-NOT-EDIT marker and are never touched.
    marker = "generated by openbank-infra/scripts/gen-network-policies.py"
    for path in sorted(glob.glob(f"{COMPONENTS}/**/network-policies.yaml", recursive=True)):
        if os.path.realpath(path) in written:
            continue
        with open(path, encoding="utf-8") as fh:
            if marker not in fh.read():
                continue  # hand-authored (open-bank.tech/derived: gitops-manual)
        os.remove(path)
        print(f"removed stale {os.path.relpath(path, ROOT)}")


if __name__ == "__main__":
    main()
