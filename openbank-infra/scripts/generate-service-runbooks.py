#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Generate per-service operational starter runbooks (prod-readiness C9/C6).

For every openbank-<short>-service this writes docs/runbooks/svc-<short>.md with a
service-specific operational runbook grounded in the service's DECLARED facts:
governance.yaml (data domain, datastore, schema, classification, retention,
upstream/downstream lineage) + its HTTP port. Each runbook carries a "Disaster
recovery" section (RPO/RTO + restore pointer) so the readiness collector scores
C6 = Verified (documented DR procedure), not just C9.

These are STARTER runbooks: real, fact-grounded scaffolding that ops extend with
hard-won specifics. Bank-grade (C9=3 / C6=3) still requires a real on-call rotation
and an exercised DR drill — those live as TTL'd attestations, never faked here.

The generator SKIPS a runbook that already exists, so it never clobbers a
hand-extended one. Pass --force to regenerate (overwrites — use with care).

Usage:
    generate-service-runbooks.py [--force] [<short> ...]   # default: all services
"""
from __future__ import annotations
import argparse
import os
import re
import sys
import tempfile
from functools import lru_cache
from pathlib import Path

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gitops_facts  # noqa: E402  (path must be set before the import)

REPO = Path(__file__).resolve().parents[2]
RUNBOOKS = REPO / "docs" / "runbooks"
GITOPS = REPO / "openbank-infra" / "gitops"


def read(p: Path) -> str:
    try:
        return p.read_text(encoding="utf-8", errors="ignore")
    except OSError:
        return ""


def write_runbook(out: Path, content: str) -> bool:
    """Avoid needless rewrites and expose only complete documents to parallel gates."""
    if out.exists() and out.read_text(encoding="utf-8") == content:
        return False
    # The readiness collectors run alongside the drift gate and read these files.
    # write_text() truncates the destination first, so a reader can score an empty
    # or partial runbook even when the final generated document is unchanged.
    staged: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=out.parent,
            prefix=f".{out.name}.", suffix=".tmp", delete=False,
        ) as temporary:
            staged = Path(temporary.name)
            temporary.write(content)
        os.chmod(staged, out.stat().st_mode & 0o777 if out.exists() else 0o644)
        os.replace(staged, out)
    finally:
        if staged is not None:
            staged.unlink(missing_ok=True)
    return True


def gov_facts(short: str) -> dict:
    """Parse the flat scalars + lineage service names from governance.yaml."""
    txt = read(gitops_facts.module_dir(short, REPO) / "governance.yaml")
    facts = {}
    # databaseName (ADR-0196) replaced schemaName, which named a Postgres schema that existed
    # nowhere in the fleet. ownsNoDatabase is an explicit assertion, not inferred from a datastore
    # string — keep reading both here so this script doesn't reintroduce that inference.
    for key in ("dataDomain", "primaryDatastore", "databaseName", "ownsNoDatabase",
                "dataClassification", "retentionPolicy", "dataLineageRole"):
        m = re.search(rf"^{key}:\s*(.+?)\s*$", txt, re.M)
        if m:
            facts[key] = m.group(1).strip()
    # lineage service names, split by the upstream/downstream blocks
    up = re.search(r"upstream:(.*?)(?:^\s{2}\w|\Z)", txt, re.S | re.M)
    down = re.search(r"downstream:(.*?)(?:^\s{2}\w|\Z)", txt, re.S | re.M)
    facts["upstream"] = re.findall(r"serviceName:\s*([\w-]+)", up.group(1)) if up else []
    facts["downstream"] = re.findall(r"serviceName:\s*([\w-]+)", down.group(1)) if down else []
    return facts


def http_port(short: str) -> str:
    """The Quarkus HTTP port (skip 8085, the shared management port)."""
    txt = read(gitops_facts.module_dir(short, REPO) / "src" / "main" / "resources" / "application.yaml")
    for p in re.findall(r"port:\s*(\d+)", txt):
        if p != "8085":
            return p
    return "?"


def service_namespace(short: str) -> str:
    """The namespace this service's Deployment/Rollout actually lands in.

    The runbook used to interpolate the service short name as its namespace, which is wrong for
    a third of the fleet: document-service runs in `documents`, ap2 and mcp in `platform`,
    settlement/vop/card-issuance/standing-order in `payments`. Every `kubectl -n <ns>` line in
    those runbooks named a namespace that does not exist, so the first command an on-call
    engineer copied out of them returned nothing.

    The resolution itself now lives in gitops_facts, shared with the prod-readiness collector
    and the PodMonitor coverage gate — three tools were each growing their own copy of this
    question, and two of them had already answered it wrong in two different ways (#2255). Only
    the display fallback is local: a service with no workload still needs *something* to render.

    That fallback is a LIE for the one service it applies to, which is why
    [deployment_status] exists: with no workload anywhere in gitops the runbook silently
    interpolated the short name and told the on-call engineer to run `kubectl -n tax-reporting`
    against a namespace that has never existed — the exact defect this function's second
    paragraph records as fixed, surviving in the one case the fix could not resolve. The
    fallback stays (the commands need to render as something) and the banner now says the
    commands do not apply.
    """
    return declared_namespace(short, GITOPS) or short


@lru_cache(maxsize=None)
def declared_namespace(short: str, gitops: Path) -> str | None:
    """Reuse the manifest scan within one generation; fixture roots remain separate."""
    return gitops_facts.service_namespace(short, gitops)


@lru_cache(maxsize=None)
def declared_workload_name(short: str, gitops: Path) -> str | None:
    return gitops_facts.workload_name(short, gitops)


def reviewed_gitops_operations(short: str) -> bool:
    """Honor a workload's declared reviewed-GitOps-only operating mode."""
    for path in (GITOPS / "components" / short).glob("*.yaml"):
        for document in yaml.safe_load_all(read(path)):
            if not isinstance(document, dict) or document.get("kind") not in ("Deployment", "Rollout"):
                continue
            annotations = (document.get("metadata") or {}).get("annotations") or {}
            if annotations.get("open-bank.tech/operations-mode") == "reviewed-gitops":
                return True
    return False


def zero_replica_workload(short: str) -> bool:
    """True when GitOps deliberately stages this service with no runnable replicas.

    A Deployment object is desired state, not proof of a running service. In particular, a
    reviewed zero-replica manifest is an activation gate: treating it like an operational workload
    would hand an operator a `kubectl scale` bypass before the image, sync, and live-health gates
    have been satisfied.
    """
    component = GITOPS / "components" / short
    for path in component.glob("*.yaml"):
        for document in re.split(r"^---\s*$", read(path), flags=re.M):
            if not re.search(r"^kind:\s*(?:Deployment|Rollout)\s*$", document, re.M):
                continue
            if re.search(r"^\s{2}replicas:\s*0\s*$", document, re.M):
                return True
    return False


def management_port(short: str) -> str:
    """The management endpoint port declared by the workload, with config fallback.

    Health and metrics are served on the named management port for several services, not the
    public HTTP listener. Prefer the workload declaration because it is the exact deployed
    contract; retain the shared Quarkus default only when no workload declares one.
    """
    component = GITOPS / "components" / short
    for path in component.glob("*.yaml"):
        match = re.search(
            r"(?ms)^\s*- name:\s*management\s*\n\s*containerPort:\s*(\d+)\s*$",
            read(path),
        )
        if match:
            return match.group(1)
    lines = read(
        gitops_facts.module_dir(short, REPO) / "src" / "main" / "resources" / "application.yaml"
    ).splitlines()
    for index, line in enumerate(lines):
        if line.strip() != "management:":
            continue
        for nested in lines[index + 1:index + 12]:
            match = re.match(r"^\s*port:\s*(\d+)\s*$", nested)
            if match:
                return match.group(1)
    return "8085"


@lru_cache(maxsize=None)
def probe_containers(gitops: Path) -> dict[str, list[dict]]:
    """Index declared workload containers once per generator invocation."""
    result: dict[str, list[dict]] = {}
    for path in sorted(gitops.rglob("*.yaml")):
        text = read(path)
        if "openbank-" not in text or not any(kind in text for kind in ("Deployment", "Rollout")):
            continue
        for doc in yaml.load_all(text, Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader)):
            if not isinstance(doc, dict) or doc.get("kind") not in {"Deployment", "Rollout"}:
                continue
            containers = doc.get("spec", {}).get("template", {}).get("spec", {}).get("containers", [])
            result.setdefault(doc.get("metadata", {}).get("name", ""), []).extend(containers)
    return result


def declared_probes(short: str, gitops: Path = GITOPS) -> tuple[str, str]:
    """Read probes from the module's container, never from a sidecar or a framework default."""
    module_images = {f"openbank-{short}", f"openbank-{short}-service"}
    matches: set[tuple[str, str]] = set()
    index = probe_containers(gitops)
    for name in gitops_facts.module_names(short):
        for container in index.get(name, []):
            image = container.get("image", "").rsplit("/", 1)[-1].split("@", 1)[0].split(":", 1)[0]
            if image in module_images:
                matches.add(tuple(describe_probe(container, kind) for kind in ("readinessProbe", "livenessProbe")))
    if len(matches) == 1:
        return next(iter(matches))
    explanation = "not declared in a matching workload" if not matches else "multiple workload declarations; inspect GitOps"
    return explanation, explanation


def describe_probe(container: dict, kind: str) -> str:
    probe = container.get(kind) or {}
    for protocol, field in (("GET", "httpGet"), ("TCP", "tcpSocket"), ("gRPC", "grpc")):
        if field not in probe:
            continue
        settings = probe[field]
        port = settings.get("port", "?")
        if isinstance(port, str):
            declared = [p.get("containerPort") for p in container.get("ports", []) if p.get("name") == port]
            port = declared[0] if len(declared) == 1 else f"{port} (unresolved named port)"
        if field == "httpGet":
            scheme = "HTTPS " if settings.get("scheme", "HTTP") == "HTTPS" else ""
            return f"`{scheme}GET :{port}{settings.get('path', '/')}`"
        return f"`{protocol} :{port}`"
    if "exec" in probe:
        return "exec probe; inspect the container's command in the GitOps manifest"
    return "not declared"


def application_automated(short: str) -> bool | None:
    """Whether the Argo Application owning this component declares automated sync.

    A workload under a manual Application is desired state only: it is not evidence that Argo
    has ever created a pod. Resolve ownership from the source path rather than a display name.

    Parsed with a real YAML load, not a line-oriented regex: `syncPolicy.automated` is valid
    either as a block mapping (`automated:` alone on its line, nested keys indented below) or as
    flow-style (`automated: { prune: true, selfHeal: true }`, all on one line) — both are the
    same YAML value, `{prune: true, selfHeal: true}` vs `None`. A regex anchored on
    `automated:\\s*$` only matches the block form, so a flow-style Application reads as
    manual-sync when it is not: `context.yaml` declares `automated: { prune: true, selfHeal:
    true }` and was rendered into its committed runbook as "WORKLOAD DESIRED — LIVE STATUS
    UNVERIFIED / no automated sync" — the wrong operational instruction, for a service that IS
    automated (found via `service-runbook-drift` self-test drift once `incentive.yaml` stopped
    being a manual-sync example, #10783).
    """
    marker = f"path: openbank-infra/gitops/components/{short}"
    for app in sorted((GITOPS / "apps").glob("*.yaml")):
        text = read(app)
        if marker not in text:
            continue
        doc = yaml.safe_load(text) or {}
        sync_policy = ((doc.get("spec") or {}).get("syncPolicy") or {})
        return "automated" in sync_policy and sync_policy["automated"] is not None
    return None


def workload_live_unverified(short: str) -> bool:
    """True only for a declared workload whose owning Application is manual-sync."""
    return declared_namespace(short, GITOPS) is not None and application_automated(short) is False


def deployment_status(short: str) -> str:
    """A banner for a service with NO workload in gitops — Deployment, Rollout or nothing.

    Derived, never declared: the same `gitops_facts.service_namespace` question the
    prod-readiness collector asks for its NOT-DEPLOYED verdict (#5706, #5760), so the runbook
    and the matrix cannot disagree about whether a service runs. Empty for every deployed
    service, so this changes no committed runbook but the undeployed one.
    """
    if zero_replica_workload(short):
        return (
            "## Deployment status — WORKLOAD STAGED, ACTIVATION PENDING\n"
            "\n"
            "**GitOps deliberately declares zero replicas for this workload.** This is not a live\n"
            "service and does not authorize a replica increase, restart, log inspection, traffic claim,\n"
            "or metrics/health assertion. Activation remains the separately reviewed step after the\n"
            "pinned image, GitOps sync, and live cluster-health evidence are available. After that\n"
            f"step, health must be checked on the management endpoint `:{management_port(short)}`;\n"
            "the public HTTP port is not a health-evidence substitute.\n"
            "\n"
        )
    if reviewed_gitops_operations(short):
        return (
            "## Deployment status — REVIEWED GITOPS OPERATIONS\n\n"
            "Declared replicas are desired state, not proof of a running workload. Activation and\n"
            "rollback require a reviewed GitOps change and separate operator approval. Verify the\n"
            "signed image, contracts, sync and actual management health before claiming availability.\n\n"
        )
    if declared_namespace(short, GITOPS) is not None:
        if workload_live_unverified(short):
            return (
                "## Deployment status — WORKLOAD DESIRED — LIVE STATUS UNVERIFIED\n"
                "\n"
                "The GitOps manifest declares this workload, but its owning ArgoCD Application has **no\n"
                "automated sync**. This is desired state, not evidence that the Deployment, database,\n"
                "metrics scrape, or traffic path exists in the cluster. Before using any command below\n"
                "as an incident procedure, complete the separately reviewed manual sync and observe\n"
                "the resulting deployment and health checks.\n"
                "\n"
            )
        return ""
    component = GITOPS / "components" / short
    data_plane = "\n".join(read(path) for path in component.glob("*.yaml"))
    staged_namespace = re.search(
        r"^kind:\s*Namespace\s*$.*?^\s{2}name:\s*(\S+)", data_plane, re.M | re.S
    )
    staged_cnpg = bool(re.search(
        r"^apiVersion:\s*postgresql\.cnpg\.io/\S+\s*$.*?^kind:\s*Cluster\s*$",
        data_plane,
        re.M | re.S,
    ))
    if staged_namespace or staged_cnpg:
        namespace = staged_namespace.group(1) if staged_namespace else short
        data_plane_facts = []
        if staged_namespace:
            data_plane_facts.append(f"Namespace `{namespace}`")
        if staged_cnpg:
            data_plane_facts.append("CNPG cluster")
        data_plane_description = " and ".join(data_plane_facts)
        return (
            "## Deployment status — WORKLOAD NOT DEPLOYED\n"
            "\n"
            "**This service has no workload anywhere in `openbank-infra/gitops/`** — no Deployment\n"
            f"or Rollout. Its data plane is declared separately ({data_plane_description}), but\n"
            "declared GitOps state is not live evidence: do not run the workload, claim\n"
            "traffic, or treat backup configuration as healthy until the separately reviewed sync and\n"
            "cluster-health checks have completed. The operational commands below remain plans for the\n"
            "absent workload, not proof that it has ever run.\n"
            "\n"
            "The production-readiness matrix reports this as **NOT-DEPLOYED** because the service\n"
            "workload is absent; a staged namespace or database cannot close runtime-readiness cells.\n"
            "\n"
        )
    return (
        "## Deployment status — NOT DEPLOYED\n"
        "\n"
        "**This service has no workload anywhere in `openbank-infra/gitops/`** — no Deployment,\n"
        "no Rollout, and therefore no namespace, no CNPG cluster, no NetworkPolicy and no\n"
        "PodMonitor coverage. It is a released component (it has a `version.txt`) that has never\n"
        "run, so **every `kubectl` command below names a namespace that does not exist** and every\n"
        "procedure here is a plan rather than a rehearsed one.\n"
        "\n"
        "The production-readiness matrix reports it as **NOT-DEPLOYED** rather than NO-GO for the\n"
        "same reason: the cells it fails are consequences of the absent workload, not controls\n"
        "someone skipped, and none of them can be closed by a repo change. Whether this service\n"
        "should be deployed is an owner decision — see the service's own `CLAUDE.md`.\n"
        "\n"
    )


def is_stateless(datastore: str) -> bool:
    """A service that declares no primary datastore. `none` / `n/a` / empty all count."""
    return gitops_facts.is_stateless(datastore)


def owns_no_database(facts: dict) -> bool:
    """True iff the service owns no database — the ADR-0196 `ownsNoDatabase: true` assertion,
    falling back to the old string-inference for a governance.yaml this script can still parse
    but that predates the assertion (defensive; the CI schema gate should already reject that
    shape). NOT the same question as `is_stateless(datastore)`: a service can own no database
    while still holding real state elsewhere — copilot and customer-edge both declare
    `primaryDatastore: Redis` + `ownsNoDatabase: true`, and customer-edge's Redis entries include
    durable, TTL-less passkey credentials. Conflating the two is exactly the inaccuracy that
    caused this runbook to tell an on-call engineer "restore from the datastore's managed
    backup" for a service with no database and no such backup."""
    if facts.get("ownsNoDatabase", "").strip().lower() == "true":
        return True
    return is_stateless(facts.get("primaryDatastore", ""))


def backup_configured(short: str) -> bool:
    """True iff a deployed manifest configures a backup for this service's datastore
    (a CNPG `kind: Cluster` declaring `spec.backup.barmanObjectStore`). Mirrors the readiness
    collector's C5 detection so the runbook's DR text never claims a backup the cluster
    doesn't actually have.

    This used to be a whole-file substring test — `"barmanObjectStore" in text and short in text`
    over every file under `components/` — which matched PROSE, not configuration. See
    `gitops_facts.cnpg_backup_configured` for the collision it produced and why the answer is
    now read structurally."""
    return gitops_facts.cnpg_backup_configured(short, GITOPS)


def dr_for(datastore: str, has_backup: bool, owns_no_db: bool = None) -> str:
    d = (datastore or "").lower()
    # owns_no_db defaults to the old string-inference for any caller that still passes only
    # `datastore` (kept so this stays a narrow, additive change to a stable public function).
    no_db = is_stateless(datastore) if owns_no_db is None else owns_no_db
    if no_db and is_stateless(datastore):
        # Nothing declared at all — nothing to restore, and telling an on-call engineer to
        # "restore from the datastore's managed backup" sends them hunting for a backup
        # that does not exist — during an incident, at 3am. Its recovery is a redeploy.
        return ("- **Mechanism:** none needed — this service declares no primary datastore, so it "
                "holds no state to lose. Recovery is a redeploy from the GitOps manifests, which "
                "are the source of truth.\n"
                "- **Restore:** re-sync the ArgoCD Application (or `kubectl rollout restart` the "
                "Deployment). Any state this service reads lives in its upstream services above — "
                "recover those first, using their own runbooks.\n"
                "- **Verify:** health endpoint green, then re-drive one request end to end against "
                "an upstream that is already known-good.")
    if no_db:
        # Owns no DATABASE (ADR-0196 `ownsNoDatabase: true`) but declares a real datastore —
        # copilot and customer-edge both keep state in Redis with no database behind it. Do NOT
        # claim "nothing to lose": customer-edge's Redis entries include durable, TTL-less
        # passkey credentials, so a blanket "safe to lose" claim would be actively wrong there.
        return (f"- **Mechanism:** this service owns no database — there is no managed backup to "
                f"restore, and none is expected. It does hold state in **{datastore}**.\n"
                f"- **Before assuming zero impact:** check this service's own `governance.yaml` "
                f"and `{datastore}` keys for anything with a long or no TTL (a durable credential, "
                f"not a session cache) — losing that requires its own recovery path, not a redeploy.\n"
                "- **Restore:** re-sync the ArgoCD Application (or `kubectl rollout restart` the "
                f"Deployment). Verify against the `{datastore}` cluster's own health/backup posture, "
                "which this runbook does not track.\n"
                "- **Verify:** health endpoint green, then re-drive one request end to end.")
    if "postgres" in d:
        proc = ("- **Restore:** create a `Cluster` with `bootstrap.recovery` pointing at the "
                "backup object store; CNPG replays WAL to the target time. See runbook 0003 "
                "(PG major upgrade) for the cluster-recreate mechanics.\n"
                "- **Verify:** `kubectl cnpg status <db>-rw -n <ns>` shows the recovered cluster "
                "Healthy and the `*-app` secret regenerated.")
        if has_backup:
            return ("- **Mechanism:** CloudNativePG continuous WAL archiving + base backups to "
                    "S3 (`barmanObjectStore`). Point-in-time recovery (PITR).\n" + proc)
        return ("- **⚠ Prerequisite NOT met:** this PostgreSQL cluster has **no backup configured** "
                "(`barmanObjectStore` absent — prod-readiness C5=1). **DR is not achievable today** "
                "and the RPO/RTO targets above do NOT yet apply. Enabling the CNPG backup is the "
                "blocking prerequisite (see the backup sweep). Once enabled, the procedure is:\n"
                "- **Mechanism (after enablement):** CNPG continuous WAL + base backups → PITR.\n" + proc)
    if "cassandra" in d:
        return ("- **Mechanism:** node-level snapshots + commitlog archiving to S3 (verify a "
                "snapshot schedule is actually configured before relying on this).\n"
                "- **Restore:** stop writes, restore the snapshot to a fresh ring, replay "
                "commitlog to the target time, then re-point the service at the recovered keyspace.\n"
                "- **Verify:** `nodetool status` shows all nodes UN and a row-count spot check "
                "against the last known-good figure.")
    return ("- **Mechanism:** restore from the datastore's managed backup to a fresh instance "
            "(confirm a backup is actually configured for this datastore first).\n"
            "- **Restore:** provision a new datastore from the latest backup, replay any "
            "incremental logs, re-point the service.\n"
            "- **Verify:** health endpoint green + a domain spot check against last known-good.")


def dr_supplement(short: str) -> str:
    if short == "factoring":
        return ("\n- **Factoring-specific recovery:** follow the [backup and recovery runbook]"
                "(factoring-backup-recovery.md) for staged backup rollout, restore evidence and "
                "reconciliation before resuming the accounting worker.")
    return ""


REGWATCHER_ACTIVATION = """## Activation with partial provisioning

The Deployment sets `OPENBANK_REGULATORY_WATCHER_ENABLED: "false"`; keep that GitOps value until
the read path has passed its smoke tests. The kill switch
skips every scheduled or operator-triggered run. Missing secrets are optional and fail closed, but
they are not a substitute for the kill switch during provisioning.

1. Keep the kill switch off. Create `openbank-regulatory-obligations-watcher` in the live Keycloak
   realm and seed `keycloak/regulatory-obligations-watcher` property `client_secret` in OpenBao.
   Updating the realm import artifact alone does not update a live realm: import runs on cold start
   only (runbook 0009).
2. Seed `litellm` property `KEY_REGULATORY_OBLIGATIONS_WATCHER`. Smoke the client-credentials token,
   an allowlisted broker `web.fetch`, the LiteLLM chat path and the OPA `draft.ticket` decision.
3. If those checks pass, enable the watcher and run it once without a GitHub token. Fetched sources
   and model calls are expected; writer results must remain `NOT_FILED_WRITER_UNAVAILABLE`, with no
   issue created. Do not treat this as live provisioning evidence until it has actually been run.
4. Only after the read-path smoke succeeds, seed `regulatory-obligations-watcher` property
   `GITHUB_TOKEN` (fine-grained, issues:write on this repository only) as the last activation step,
   roll out the revised secret and verify one operator-triggered run. If any earlier smoke fails,
   disable the watcher and leave the GitHub token unseeded.

"""


TEMPLATE = """<!-- Generated starter runbook (generate-service-runbooks.py) from declared
service facts. Real scaffolding — EXTEND with operational specifics; do not delete.
Bank-grade ops (prod-readiness C9=3 / C6=3) still needs a real on-call rotation and an
exercised DR drill, tracked as TTL'd attestations, never faked here. -->

# Runbook — {module}

> Operational runbook for the `{short}` service. Data domain **{domain}**,
> classification **{classification}**, datastore **{datastore}**.

{deployment_status}## Service identity

| Field | Value |
|---|---|
| Service | `{module}` |
| HTTP port | `{port}` |
| Data domain | {domain} |
| Datastore | {datastore} (database `{database}`) |
| Classification | {classification} |
| Retention | {retention} |
| Lineage role | {role} |

## Dependencies

- **Upstream (this service consumes):** {upstream}
- **Downstream (depends on this service):** {downstream}

A failure here propagates to the downstream services above — check them when
triaging an incident that starts on `{short}`.

{runtime_sections}

## Common failure modes

{failure_modes}
- **Downstream errors:** verify the upstream dependencies above are healthy before
  assuming the fault is local.

## Disaster recovery

{rpo}
{dr}

> RPO/RTO above are documented targets. They become **Bank-grade** (prod-readiness
> C6=3) only once a restore/failover drill has actually been rehearsed and attested
> (`openbank-libs/governance/attestations.yaml: {short}.dr_drill`).

## Escalation & break-glass

- First responder: the owning squad's on-call (rotation tracked as the
  `{short}.oncall` attestation — until that is live, escalate via the team channel).
- Break-glass cluster access is audited; use it only for a declared incident and
  record the justification.
"""


def ops_commands(short: str, ns: str) -> dict[str, str]:
    """The three incident commands, correct for the kind that actually carries this service.

    21 of the fleet's workloads are Argo Rollouts — essentially the whole money path — and kubectl
    does not treat them as Deployments. Every runbook used to say `deploy/<svc>`, so `logs`,
    `restart` and `scale` all answered `Error from server (NotFound)` for ledger, consent,
    sepa-payment, transaction, settlement, fraud, sanctions, kyc and twelve more (issue #2662).

    Swapping in `rollout/` fixes only ONE of the three, which is why each form below was run against
    the live cluster before being written here:

      | command | deploy/ | rollout/ | works |
      |---------|---------|----------|-------|
      | logs    | no      | **no**   | `-l app.kubernetes.io/name=<svc>` |
      | scale   | no      | yes      | `scale rollout/<svc>` |
      | restart | no      | **no**   | `kubectl argo rollouts restart` |

    `kubectl logs` and `kubectl rollout restart` do not understand the Rollout CRD at all. The
    plugin-free restart is offered alongside the plugin form on purpose: a runbook that assumes a
    kubectl plugin on the reader's laptop fails in exactly the situation it exists for.
    """
    # The workload's real name, not `<short>-service`: released modules without the suffix deploy
    # under their bare name (customer-edge, admin-ui), so the suffix would address nothing (#6253).
    svc = declared_workload_name(short, GITOPS) or f"{short}-service"
    if gitops_facts.workload_kind(short, GITOPS) == "Rollout":
        return {
            "logs_cmd": f"`kubectl logs -n {ns} -l app.kubernetes.io/name={svc} -f`",
            "restart_cmd": (
                f"`kubectl argo rollouts restart {svc} -n {ns}` (Argo Rollout — plain "
                f"`kubectl rollout restart` does NOT work on the CRD). Without the plugin: "
                f"`kubectl patch rollout {svc} -n {ns} --type merge "
                f'-p \'{{"spec":{{"restartAt":"<RFC3339-now>"}}}}\'`.'
            ),
            "scale_cmd": f"`kubectl scale rollout/{svc} -n {ns} --replicas=<n>`",
        }
    return {
        "logs_cmd": f"`kubectl logs -n {ns} deploy/{svc} -f`",
        "restart_cmd": f"`kubectl rollout restart deploy/{svc} -n {ns}` (rolling, zero-downtime at >1 replica).",
        "scale_cmd": f"`kubectl scale deploy/{svc} -n {ns} --replicas=<n>`",
    }


def runtime_sections(short: str, ns: str) -> str:
    """Render operational commands only for a workload that is intended to run."""
    readiness, liveness = declared_probes(short, GITOPS)
    if zero_replica_workload(short):
        return (
            "## Runtime operations — DEFERRED\n"
            "\n"
            "Do not increase replicas, restart, or use log/metrics commands to activate this staged\n"
            "workload. The reviewed activation procedure must first establish the signed image,\n"
            "GitOps sync, and actual cluster health. The declared probes are:\n\n"
            f"- Readiness: {readiness} · Liveness: {liveness}\n"
        )
    if reviewed_gitops_operations(short):
        return (
            "## Runtime operations — REVIEWED GITOPS ONLY\n\n"
            "Use reviewed GitOps changes for activation, replica changes, restart and rollback;\n"
            "do not use direct scale or restart commands to bypass approval. Retain the database\n"
            "and published copy during rollback. After the separately approved rollout, verify\n"
            "the actual image digest and management probes before claiming health.\n\n"
            f"- Readiness: {readiness} · Liveness: {liveness}\n"
        )
    commands = ops_commands(short, ns)
    live_unverified = workload_live_unverified(short)
    metrics = (
        f"declared for the fleet PodMonitor (namespace `{ns}`), but live scrape status is unverified "
        "until manual sync and health observation."
        if live_unverified else
        f"scraped by the fleet PodMonitor (namespace `{ns}`); dashboards in Grafana."
    )
    caveat = (
        "> **Live status unverified:** the commands below are planned procedures until the manual "
        "ArgoCD sync and cluster health checks have been observed.\n\n"
        if live_unverified else ""
    )
    return (
        "## Health & probes\n"
        "\n"
        f"- Readiness: {readiness} · Liveness: {liveness}\n"
        f"- Metrics: {metrics}\n"
        f"- Logs: {commands['logs_cmd']}, or Loki\n"
        f"  `{{namespace=\"{ns}\"}}`.\n"
        "\n"
        "## Routine operations\n"
        "\n"
        f"{caveat}"
        f"- **Restart:** {commands['restart_cmd']}\n"
        f"- **Scale:** {commands['scale_cmd']} (or edit the GitOps manifest — GitOps is source of truth, "
        "a later ArgoCD sync reconciles manual changes).\n"
        "- **Config/secret change:** edit the GitOps manifest; ArgoCD syncs. Never `kubectl edit` in place.\n"
    )


def render(short: str) -> str:
    f = gov_facts(short)
    up = ", ".join(f"`{s}`" for s in f.get("upstream", [])) or "_none declared_"
    down = ", ".join(f"`{s}`" for s in f.get("downstream", [])) or "_none declared_"
    datastore = f.get("primaryDatastore", "—")
    owns_none = owns_no_database(f)
    nothing_at_all = owns_none and is_stateless(datastore)
    has_backup = False if owns_none else backup_configured(short)
    if nothing_at_all:
        rpo = ("- **RPO: n/a** — no persistent state. **RTO target:** ≤ 10 min "
               "(image pull + rollout).")
        failure_modes = (
            "- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret\n"
            "  (`ExternalSecret` not synced). Check `kubectl describe pod` events and the\n"
            "  first 50 log lines.\n"
            "- **Readiness flapping:** this service holds no datastore, so look outward — an\n"
            "  upstream dependency below, or the OPA sidecar if `AUTHZ_ENFORCE` is on (with no\n"
            "  reachable PDP, `@Authorize` fails closed)."
        )
    elif owns_none:
        # Owns no database but declares a real datastore (copilot, customer-edge: Redis). RPO/RTO
        # for THAT store is a separate question this runbook does not answer — see dr_for().
        rpo = (f"- **RPO/RTO: not this service's to promise** — it owns no database. Its "
               f"**{datastore}** state has its own recovery posture; see the mechanism below "
               "before assuming zero impact.")
        failure_modes = (
            "- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret\n"
            "  (`ExternalSecret` not synced). Check `kubectl describe pod` events and the\n"
            "  first 50 log lines.\n"
            f"- **Readiness flapping:** this service owns no database, but check its **{datastore}**\n"
            "  connectivity before ruling out the datastore — an upstream dependency below, or the\n"
            "  OPA sidecar if `AUTHZ_ENFORCE` is on (with no reachable PDP, `@Authorize` fails\n"
            "  closed), are the other likely causes."
        )
    else:
        rpo = ("- **RPO target:** ≤ 5 min (continuous archiving). **RTO target:** ≤ 30 min (restore + warm-up)."
               if has_backup else
               "- **RPO/RTO: undefined** — no backup is configured yet (see the prerequisite below), so "
               "no recovery-point/time guarantee can be made today.")
        failure_modes = (
            "- **Pod CrashLoopBackOff at boot:** usually a missing/invalid config or secret\n"
            "  (`ExternalSecret` not synced) or a Flyway checksum mismatch. Check\n"
            "  `kubectl describe pod` events and the first 50 log lines.\n"
            f"- **Readiness flapping:** datastore ({datastore}) unreachable or saturated — check the\n"
            "  datastore pod/cluster health and connection-pool metrics."
        )
    runtime = runtime_sections(short, service_namespace(short)).rstrip()
    if short == "regulatory-obligations-watcher":
        runtime += f"\n\n{REGWATCHER_ACTIVATION.rstrip()}"
    return TEMPLATE.format(
        short=short,
        module=gitops_facts.module_dir(short, REPO).name,
        ns=service_namespace(short),
        deployment_status=deployment_status(short),
        failure_modes=failure_modes,
        domain=f.get("dataDomain", "—"),
        datastore=datastore,
        database=f.get("databaseName", "—"),
        classification=f.get("dataClassification", "—"),
        retention=f.get("retentionPolicy", "—"),
        role=f.get("dataLineageRole", "—"),
        port=http_port(short),
        upstream=up,
        downstream=down,
        rpo=rpo,
        dr=dr_for(datastore, has_backup, owns_none) + dr_supplement(short),
        runtime_sections=runtime,
    )


def all_services() -> list[str]:
    out = []
    out = set()
    for d in REPO.glob("openbank-*-service"):
        m = re.match(r"openbank-(.+)-service", d.name)
        if m:
            out.add(m.group(1))
    # Every module rules.yaml declares money-path needs a runbook too — the `-service` glob alone
    # skipped openbank-sepa-payment, openbank-sepa-instant and openbank-domestic-payment, so the
    # three modules that move SEPA and domestic payments had no operational runbook at all (#2364).
    for short in gitops_facts.money_path_services(REPO):
        if gitops_facts.module_dir(short, REPO).is_dir():
            out.add(short)
    # Every RELEASED module that is actually DEPLOYED needs one too (#6253). The `-service` glob
    # plus the money-path list left 14 out — customer-edge (durable passkey state in Redis),
    # product-catalog, security-scanner, admin-ui and the control-plane agents — and
    # `git diff --exit-code docs/runbooks/` could never report a runbook nobody generated.
    # Released = has a version.txt (rules.yaml: released_unit_marker); deployed = a Deployment or
    # Rollout in gitops whose own metadata.name is the module, so a merely-mentioned module or an
    # undeployed one (no workload to operate) does not get a runbook of fictional commands.
    for version_txt in REPO.glob("openbank-*/version.txt"):
        short = version_txt.parent.name.removeprefix("openbank-")
        short = short.removesuffix("-service")
        if declared_workload_name(short, GITOPS) is not None:
            out.add(short)
    return sorted(out)



def self_test() -> int:
    """Falsify the DR-text classifier.

    These runbooks are read by an on-call engineer at 3am, so a wrong branch here is not a
    documentation defect — it is an instruction. The incident this function's docstring
    records is exactly that: a runbook told the engineer to "restore from the datastore's
    managed backup" for a service that has no database and no such backup.

    Two distinctions carry the whole thing, and they are NOT the same question:
      * is_stateless(datastore) — declares no primary datastore at all
      * ownsNoDatabase — owns no DATABASE, but may still hold real state (copilot and
        customer-edge both declare Redis + ownsNoDatabase, and customer-edge's Redis holds
        durable TTL-less passkey credentials)
    Conflating them produces confident, wrong instructions in both directions: "you have
    nothing to lose" for a service holding credentials, or a backup-restore procedure for a
    service with no backup.
    """
    global GITOPS, REPO

    fails: list[str] = []
    cases = 0

    def says(text: str, *needles: str) -> bool:
        return all(n in text for n in needles)

    def case(label: str, ok: bool) -> None:
        nonlocal cases
        cases += 1
        if not ok:
            fails.append(label)

    with tempfile.TemporaryDirectory() as tmp:
        output = Path(tmp) / "svc-example.md"
        output.write_text("## Disaster recovery\n", encoding="utf-8")
        os.utime(output, ns=(1_000_000_000, 1_000_000_000))
        original_inode = output.stat().st_ino
        case("identical force regeneration leaves the readable file untouched",
             not write_runbook(output, "## Disaster recovery\n")
             and output.stat().st_ino == original_inode
             and output.stat().st_mtime_ns == 1_000_000_000)
        case("changed regeneration replaces a complete file and cleans staging",
             write_runbook(output, "## Disaster recovery\nRestore steps.\n")
             and output.stat().st_ino != original_inode
             and output.read_text(encoding="utf-8") == "## Disaster recovery\nRestore steps.\n"
             and not list(Path(tmp).glob(".svc-example.md.*.tmp")))

    tcp = {"ports": [{"name": "http", "containerPort": 3000}],
           "readinessProbe": {"tcpSocket": {"port": "http"}},
           "livenessProbe": {"exec": {"command": ["/check-health"]}}}
    case("TCP probe stays TCP and resolves the container's named port",
         describe_probe(tcp, "readinessProbe") == "`TCP :3000`")
    case("exec probe is not represented as an HTTP endpoint",
         describe_probe(tcp, "livenessProbe").startswith("exec probe"))
    case("an absent probe does not invent a framework endpoint",
         describe_probe({}, "readinessProbe") == "not declared")
    case("HTTP path and named management port come from the container",
         describe_probe({"ports": [{"name": "management", "containerPort": 8087}],
                         "readinessProbe": {"httpGet": {"port": "management", "path": "/ready"}}},
                        "readinessProbe") == "`GET :8087/ready`")
    with tempfile.TemporaryDirectory() as tmp:
        fixture = Path(tmp)
        container = {**tcp, "name": "app", "image": "registry.example/openbank-example:v1"}
        sidecar = {"name": "sidecar", "image": "registry.example/opa:v1",
                   "readinessProbe": {"httpGet": {"port": 8181, "path": "/health"}}}
        doc = {"kind": "Deployment", "metadata": {"name": "example"},
               "spec": {"template": {"spec": {"containers": [sidecar, container]}}}}
        (fixture / "workload.yaml").write_text(yaml.safe_dump(doc).replace("kind: Deployment", 'kind: "Deployment"'))
        case("matching workload selects the app container even when a sidecar is first",
             declared_probes("example", fixture) == ("`TCP :3000`", describe_probe(tcp, "livenessProbe")))
        case("an unrelated workload does not supply fallback probes",
             declared_probes("unrelated", fixture) == ("not declared in a matching workload",) * 2)
    admin = runtime_sections("admin-ui", "admin-ui")
    case("the deployed admin-ui TCP probes never render Quarkus health URLs",
         "TCP :3000" in admin and "/q/health" not in admin)

    watcher_runbook = render("regulatory-obligations-watcher")
    case("the watcher runbook carries its staged activation order",
         says(watcher_runbook, "## Activation with partial provisioning", "last activation step"))
    case("watcher activation guidance is not copied into unrelated runbooks",
         "## Activation with partial provisioning" not in render("ledger"))

    case("factoring DR links the independently maintained recovery instructions",
         says(dr_supplement("factoring"), "factoring-backup-recovery.md", "reconciliation"))
    case("factoring DR guidance remains service-scoped", dr_supplement("ledger") == "")

    # STATELESS: no datastore at all. Recovery is a redeploy, and the text must say so without
    # ever mentioning a backup.
    t = dr_for("none", has_backup=False)
    case("a stateless service is told to redeploy, not restore",
         says(t, "no primary datastore", "redeploy"))
    case("a stateless service is NOT offered a backup restore", "managed backup" not in t)

    # OWNS NO DATABASE but holds state — the incident case. It must NOT claim zero impact, and
    # must point at the TTL question rather than a restore procedure.
    t = dr_for("Redis", has_backup=False, owns_no_db=True)
    case("a no-database service with state is told there is no backup to restore",
         says(t, "owns no database", "no managed backup"))
    case("...and is told to check for durable, TTL-less keys",
         says(t, "TTL"))
    case("...and is NOT told it holds nothing to lose",
         "holds no state to lose" not in t)

    # POSTGRES WITH a backup: PITR is real and the procedure applies.
    t = dr_for("PostgreSQL", has_backup=True)
    case("a backed-up postgres gets the PITR mechanism", says(t, "WAL archiving", "PITR"))
    case("...and carries no unmet-prerequisite warning", "NOT met" not in t)

    # POSTGRES WITHOUT a backup: the sharpest case. The procedure must be prefixed by the fact
    # that DR IS NOT ACHIEVABLE — printing the same steps without that line is the failure
    # that reads as a working runbook at the exact moment it is being followed.
    t = dr_for("PostgreSQL", has_backup=False)
    case("an unbacked-up postgres says DR is not achievable today",
         says(t, "no backup configured", "not achievable"))
    case("...and still shows the procedure for after enablement", "bootstrap.recovery" in t)

    # The has_backup flag must actually change the answer — if the two postgres texts were
    # identical, the flag would be decorative and the warning could never appear.
    case("has_backup changes the postgres text",
         dr_for("PostgreSQL", has_backup=True) != dr_for("PostgreSQL", has_backup=False))

    # owns_no_db must override the datastore-based inference. Defaulting it to the inference
    # is what conflates the two questions the docstring warns about.
    case("owns_no_db=True changes the answer for a service WITH a datastore",
         dr_for("Redis", has_backup=False, owns_no_db=True)
         != dr_for("Redis", has_backup=False, owns_no_db=False))

    # --- the NOT-DEPLOYED banner (#5706, #5760) ---------------------------------------------
    # The banner and the readiness matrix answer the SAME question from the SAME resolver
    # (gitops_facts.service_namespace). The undeployed side is falsified against a synthetic
    # service further down (#18196); this deployed side only reads gitops, never a service tree.
    deployed = [x for x in all_services() if gitops_facts.service_namespace(x, GITOPS) is not None]
    case("a deployed service gets no deployment banner",
         all(deployment_status(x) == "" for x in deployed[:5]))
    # A zero-replica Deployment is a deliberate activation gate, not an operational workload.
    # Falsified against a SYNTHETIC fixture, never a named real service: referral was the live
    # exemplar until #12813 activated it (replicas 0 -> 1), which silently un-falsified these
    # cases overnight — the gate stayed red on main while "passing" nothing. Same lesson as the
    # `incentive` manual-sync fixture below: a rollout state under the assertion goes stale,
    # a synthetic component cannot.
    with tempfile.TemporaryDirectory() as tmp:
        fixture_gitops = Path(tmp)
        (fixture_gitops / "components" / "zero-replica-fixture").mkdir(parents=True)
        (fixture_gitops / "components" / "zero-replica-fixture" / "zero-replica-fixture-service.yaml").write_text(
            "apiVersion: apps/v1\n"
            "kind: Deployment\n"
            "metadata:\n"
            "  name: zero-replica-fixture-service\n"
            "  namespace: zero-replica-fixture\n"
            "spec:\n"
            "  replicas: 0\n"
            "  template:\n"
            "    spec:\n"
            "      containers:\n"
            "        - name: zero-replica-fixture-service\n"
            "          image: registry.example/openbank-zero-replica-fixture-service:v1\n"
            "          ports:\n"
            "            - name: management\n"
            "              containerPort: 8091\n"
            "          readinessProbe:\n"
            "            httpGet:\n"
            "              path: /q/health/ready\n"
            "              port: management\n"
            "          livenessProbe:\n"
            "            httpGet:\n"
            "              path: /q/health/live\n"
            "              port: management\n",
            encoding="utf-8",
        )
        real_gitops = GITOPS
        GITOPS = fixture_gitops
        try:
            status = deployment_status("zero-replica-fixture")
            runtime = runtime_sections("zero-replica-fixture", "zero-replica-fixture")
            case("a zero-replica workload is rendered as staged rather than operational",
                 zero_replica_workload("zero-replica-fixture")
                 and says(status, "WORKLOAD STAGED", "ACTIVATION PENDING")
                 and says(runtime, "Runtime operations — DEFERRED"))
            case("a zero-replica workload never offers a manual scale bypass",
                 "kubectl scale" not in status + runtime)
            case("a staged workload names its declared management health port",
                 "GET :8091/q/health/ready" in runtime and "GET :8155/q/health/ready" not in runtime)
        finally:
            GITOPS = real_gitops
    # `application_automated()` itself, falsified against a SYNTHETIC fixture rather than a named
    # real service: which service (if any) is manual-sync is a live rollout fact that drifts —
    # `incentive` was this fixture until #10783 activated its automated sync, which silently
    # untested this whole classifier until the fixture below was added (the self-test still
    # "passed" while the classifier had a live regex bug: see `application_automated`'s
    # docstring). A synthetic Application, both in flow style (`automated: {...}`, one line) and
    # block style (`automated:` alone, nested keys below), can never go stale this way.
    with tempfile.TemporaryDirectory() as tmp:
        fixture_gitops = Path(tmp)
        (fixture_gitops / "apps").mkdir()
        (fixture_gitops / "apps" / "flow-sync.yaml").write_text(
            "apiVersion: argoproj.io/v1alpha1\n"
            "kind: Application\n"
            "metadata: {name: flow-sync, namespace: argocd}\n"
            "spec:\n"
            "  source: {path: openbank-infra/gitops/components/flow-sync-fixture}\n"
            "  syncPolicy:\n"
            "    automated: {prune: true, selfHeal: true}\n"
        )
        (fixture_gitops / "apps" / "block-sync.yaml").write_text(
            "apiVersion: argoproj.io/v1alpha1\n"
            "kind: Application\n"
            "metadata: {name: block-sync, namespace: argocd}\n"
            "spec:\n"
            "  source: {path: openbank-infra/gitops/components/block-sync-fixture}\n"
            "  syncPolicy:\n"
            "    automated:\n"
            "      prune: true\n"
            "      selfHeal: true\n"
        )
        (fixture_gitops / "apps" / "manual-sync.yaml").write_text(
            "apiVersion: argoproj.io/v1alpha1\n"
            "kind: Application\n"
            "metadata: {name: manual-sync, namespace: argocd}\n"
            "spec:\n"
            "  source: {path: openbank-infra/gitops/components/manual-sync-fixture}\n"
            "  syncPolicy:\n"
            "    syncOptions: [ServerSideApply=true]\n"
        )
        # Component Deployments for the same two fixtures, so `deployment_status()`,
        # `runtime_sections()` and `management_port()` — which read the workload, not the
        # Application — are falsified against a hermetic fixture too, never a named real service
        # whose rollout state (like `incentive`'s, #10783) can drift out from under the assertion.
        (fixture_gitops / "components" / "manual-sync-fixture").mkdir(parents=True)
        (fixture_gitops / "components" / "manual-sync-fixture" / "manual-sync-fixture-service.yaml").write_text(
            "apiVersion: apps/v1\n"
            "kind: Deployment\n"
            "metadata:\n"
            "  name: manual-sync-fixture-service\n"
            "  namespace: manual-sync-fixture\n"
            "spec:\n"
            "  replicas: 1\n"
            "  template:\n"
            "    spec:\n"
            "      containers:\n"
            "        - name: manual-sync-fixture-service\n"
            "          image: registry.example/openbank-manual-sync-fixture-service:v1\n"
            "          ports:\n"
            "            - name: management\n"
            "              containerPort: 8087\n",
            encoding="utf-8",
        )
        (fixture_gitops / "components" / "flow-sync-fixture").mkdir(parents=True)
        (fixture_gitops / "components" / "flow-sync-fixture" / "flow-sync-fixture-service.yaml").write_text(
            "apiVersion: apps/v1\n"
            "kind: Deployment\n"
            "metadata:\n"
            "  name: flow-sync-fixture-service\n"
            "  namespace: flow-sync-fixture\n"
            "spec:\n"
            "  replicas: 1\n"
            "  template:\n"
            "    spec:\n"
            "      containers:\n"
            "        - name: flow-sync-fixture-service\n"
            "          image: registry.example/openbank-flow-sync-fixture-service:v1\n"
            "          ports:\n"
            "            - name: management\n"
            "              containerPort: 8090\n",
            encoding="utf-8",
        )
        real_gitops = GITOPS
        GITOPS = fixture_gitops
        try:
            case("flow-style `automated: {...}` on one line is detected as automated",
                 application_automated("flow-sync-fixture") is True)
            case("block-style `automated:` with nested keys is detected as automated",
                 application_automated("block-sync-fixture") is True)
            case("an Application with no `automated` key at all is manual-sync",
                 application_automated("manual-sync-fixture") is False)
            case("a component path owned by no Application resolves to unknown, not manual",
                 application_automated("no-such-fixture") is None)

            manual_status = deployment_status("manual-sync-fixture")
            manual_runtime = runtime_sections("manual-sync-fixture", "manual-sync-fixture")
            case(
                "a manual-sync workload is explicitly live-unverified",
                workload_live_unverified("manual-sync-fixture")
                and says(manual_status, "WORKLOAD DESIRED — LIVE STATUS UNVERIFIED", "no\nautomated sync")
                and "live scrape status is unverified" in manual_runtime,
            )
            case(
                "the fixture workload supplies the management health port",
                management_port("manual-sync-fixture") == "8087",
            )

            automatic_status = deployment_status("flow-sync-fixture")
            automatic_runtime = runtime_sections("flow-sync-fixture", "flow-sync-fixture")
            case(
                "an automated-sync workload is presented as live",
                not workload_live_unverified("flow-sync-fixture")
                and automatic_status == ""
                and "scraped by the fleet PodMonitor" in automatic_runtime
                and "live scrape status is unverified" not in automatic_runtime,
            )
        finally:
            GITOPS = real_gitops

    # A manual-sync Application is a third state: its Deployment YAML is desired state, not proof
    # that Argo has ever created a pod. Resolved dynamically (never a hardcoded service name) —
    # which deployed service, if any, is manual-sync today is a live rollout fact, and hardcoding
    # one is exactly what went stale when #10783 activated `incentive`'s automated sync.
    manual_sync_deployed = [x for x in deployed if application_automated(x) is False]
    if manual_sync_deployed:
        target = manual_sync_deployed[0]
        rendered = render(target)
        case("a manual-sync workload is explicitly live-unverified",
             says(rendered, "WORKLOAD DESIRED — LIVE STATUS UNVERIFIED", "no\nautomated sync"))
        case("a manual-sync workload does not present declared metrics as a live scrape",
             says(rendered, "live scrape status is unverified"))
    # No `else` that passes: every deployed service being automated-sync is the expected steady
    # state now, and the synthetic fixture above is what keeps the classifier itself falsifiable.
    # The NOT-DEPLOYED banners are falsified against a SYNTHETIC service (#18196), never the real
    # undeployed set. render() reads the service's governance.yaml and application.yaml, so
    # iterating the real undeployed services made every newly released-but-undeployed service an
    # undeclared input of this gate's self-test: the input tracer reddened main (#18195 had to
    # baseline openbank-legal-process-service/). A synthetic REPO + GITOPS pair has no such
    # dependency on rollout state, and the cases below fail on the banner logic alone.
    with tempfile.TemporaryDirectory() as tmp:
        fixture_repo = Path(tmp) / "repo"
        fixture_gitops = Path(tmp) / "gitops"
        (fixture_gitops / "components").mkdir(parents=True)
        for name in ("absent-fixture", "staged-fixture"):
            module = fixture_repo / f"openbank-{name}-service"
            (module / "src" / "main" / "resources").mkdir(parents=True)
            (module / "version.txt").write_text("0.1.0\n", encoding="utf-8")
            (module / "governance.yaml").write_text(
                "primaryDatastore: PostgreSQL\ndatabaseName: fixture\nownsNoDatabase: false\n",
                encoding="utf-8",
            )
            (module / "src" / "main" / "resources" / "application.yaml").write_text(
                "quarkus:\n  http:\n    port: 8099\n", encoding="utf-8")
        staged = fixture_gitops / "components" / "staged-fixture"
        staged.mkdir()
        (staged / "staged-fixture-data.yaml").write_text(
            "apiVersion: v1\nkind: Namespace\nmetadata:\n  name: staged-fixture\n", encoding="utf-8")
        real_repo, real_gitops = REPO, GITOPS
        REPO, GITOPS = fixture_repo, fixture_gitops
        try:
            absent = deployment_status("absent-fixture")
            case(
                "an undeployed service without a staged data plane is told its kubectl commands name a namespace that does not exist",
                says(absent, "NOT DEPLOYED", "namespace that does not exist"),
            )
            staged_banner = deployment_status("staged-fixture")
            case(
                "an undeployed service with a staged data plane never calls that declared namespace absent",
                says(staged_banner, "WORKLOAD NOT DEPLOYED", "data plane is declared separately")
                and "namespace that does not exist" not in staged_banner,
            )
            case("...and every undeployed banner reaches its rendered runbook",
                 all("NOT DEPLOYED" in render(x) for x in ("absent-fixture", "staged-fixture")))
        finally:
            REPO, GITOPS = real_repo, real_gitops

    # --- the ownsNoDatabase assertion itself ------------------------------------------------
    case("an explicit ownsNoDatabase: true is honoured",
         owns_no_database({"ownsNoDatabase": "true", "primaryDatastore": "Redis"}) is True)
    case("a service with a real database is not 'owns no database'",
         owns_no_database({"ownsNoDatabase": "false", "primaryDatastore": "PostgreSQL"}) is False)
    # The legacy fallback: no assertion at all, infer from the datastore.
    case("with no assertion, a stateless datastore infers owns-no-database",
         owns_no_database({"primaryDatastore": "none"}) is True)
    case("with no assertion, a real datastore infers a database",
         owns_no_database({"primaryDatastore": "PostgreSQL"}) is False)
    # Whitespace and case must not decide a DR instruction.
    case("the assertion is read case- and whitespace-insensitively",
         owns_no_database({"ownsNoDatabase": " TRUE ", "primaryDatastore": "PostgreSQL"}) is True)

    # ORPHANS (#6253): the drift gate cannot see a runbook the generator stops producing — the file
    # stays on disk and diffs clean. Reverting the population widening proved it (gate green).
    case("a committed runbook the population no longer generates is an orphan",
         orphan_runbooks({"svc-ledger.md", "svc-customer-edge.md"}, {"ledger"}) == ["svc-customer-edge.md"])
    case("a population that generates every committed runbook has no orphans",
         orphan_runbooks({"svc-ledger.md", "svc-customer-edge.md"}, {"ledger", "customer-edge"}) == [])

    if fails:
        for f in fails:
            sys.stderr.write(f"::error::self-test: {f}\n")
        sys.stderr.write(f"self-test FAILED ({len(fails)} case(s))\n")
        return 1
    print(f"self-test ok: runbook deployment/DR classifier is falsifiable ({cases} cases)")
    return 0


def orphan_runbooks(existing: set[str], population: set[str]) -> list[str]:
    """`svc-*.md` filenames on disk that no module in the population generates.

    The drift gate regenerates and diffs, so it sees a runbook whose CONTENT drifted and one that
    is MISSING — but a file the generator simply stops writing stays on disk unchanged and diffs
    clean. Measured (#6253): reverting the population widening dropped 14 modules from the
    population and the gate still passed. An orphan is exactly that silent state.
    """
    wanted = {f"svc-{short}.md" for short in population}
    return sorted(name for name in existing if name not in wanted)


def main():
    if "--self-test" in sys.argv:
        # Every fixture tree is fully written before it is first queried, so a snapshot is safe
        # here too — and the self-test runs on every push to main, inside the gate's budget.
        with gitops_facts.frozen_tree():
            rc = self_test()
        sys.exit(rc)

    ap = argparse.ArgumentParser()
    ap.add_argument("services", nargs="*")
    ap.add_argument("--force", action="store_true", help="overwrite existing runbooks")
    args = ap.parse_args()
    RUNBOOKS.mkdir(parents=True, exist_ok=True)
    created, skipped = 0, 0
    # Nothing below writes under the gitops tree, so it is read once rather than ~600 times.
    with gitops_facts.frozen_tree():
        targets = args.services or all_services()
        for short in targets:
            if not gitops_facts.module_dir(short, REPO).is_dir():
                print(f"skip: no module directory for {short!r}", file=sys.stderr)
                continue
            out = RUNBOOKS / f"svc-{short}.md"
            if out.exists() and not args.force:
                skipped += 1
                continue
            if write_runbook(out, render(short)):
                created += 1
            else:
                skipped += 1
    print(f"runbooks: {created} written, {skipped} kept (existing)")
    # Only a FULL run knows the whole population; a run naming services cannot judge the rest.
    if not args.services:
        existing = {p.name for p in RUNBOOKS.glob("svc-*.md")}
        orphans = orphan_runbooks(existing, set(targets))
        for name in orphans:
            print(
                f"::error file=docs/runbooks/{name}::{name} is committed but no module in the "
                f"generator's population produces it, so it can never be regenerated and will go "
                f"stale unseen. Either the module left the population (restore it) or it is gone "
                f"(delete the runbook)."
            )
        if orphans:
            sys.exit(1)


if __name__ == "__main__":
    main()
