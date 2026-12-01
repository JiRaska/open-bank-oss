#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""A Quarkus pod's shutdown budget must fit inside its terminationGracePeriodSeconds.

On SIGTERM a service spends, in order: the graceful HTTP phase (`quarkus.shutdown.timeout`,
which waits for in-flight requests), the ShutdownQuiescer drain
(`openbank.shutdown.quiesce.timeout`, default 10 s), and then the Kafka connector close and
pool teardown. The kubelet sends SIGKILL when `terminationGracePeriodSeconds` (Kubernetes
default 30 s) elapses. 55 services set `quarkus.shutdown.timeout: 30S` while no workload set
the grace period, so 30 + 10 > 30: a pod busy on both fronts was killed mid-teardown.

Per Quarkus workload (Rollout/Deployment/StatefulSet whose image is an `openbank-<name>` with
a Quarkus build file under components/):

  need  = quarkus.shutdown.timeout   (container env QUARKUS_SHUTDOWN_TIMEOUT wins over the
                                      service's application.yaml; unset => Quarkus does no
                                      graceful wait => 0)
        + openbank.shutdown.quiesce.timeout  (env OPENBANK_SHUTDOWN_QUIESCE_TIMEOUT, else
                                      application.yaml, else the 10 s library default; 0 when
                                      openbank.shutdown.quiesce.enabled is false)
        + MARGIN_SECONDS           (Kafka close + pool teardown)
  grace = pod spec terminationGracePeriodSeconds, else the Kubernetes default (30)

Exit 1 (with --enforce) when grace < need. The quiesce term is charged to every Quarkus
service, which over-charges one that lacks the libs-runtime bean; that errs towards a longer
grace period, never a shorter one.

Not caught: a `${VAR:default}` timeout whose runtime value differs from the default, a value
set in a ConfigMap-mounted override, and the actual duration of the Kafka close (the margin
is a constant, not a measurement). `--selftest` proves both directions on synthetic input.
"""
from __future__ import annotations

import argparse
import re
import sys
import tempfile
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
COMPONENTS = ROOT / "openbank-infra" / "gitops" / "components"
WORKLOAD_KINDS = {"Rollout", "Deployment", "StatefulSet"}
QUARKUS_MARKERS = re.compile(r"openbank\.quarkus-service|io\.quarkus")
IMAGE_RE = re.compile(r"/(openbank-[a-z0-9-]+)(?::|@|$)")
K8S_DEFAULT_GRACE = 30
QUIESCE_DEFAULT = 10.0
MARGIN_SECONDS = 5.0
DURATION_RE = re.compile(r"^(\d+(?:\.\d+)?)\s*([smhd]?)$", re.I)
ISO_RE = re.compile(r"^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$", re.I)
PLACEHOLDER_RE = re.compile(r"^\$\{[^:}]+:([^}]*)\}$")


def parse_duration(raw) -> float | None:
    """Seconds for a Quarkus/MicroProfile duration ('30S', 'PT10S', '2m', 30); None if unparseable."""
    if raw is None:
        return None
    s = str(raw).strip()
    m = PLACEHOLDER_RE.match(s)
    if m:
        s = m.group(1).strip()
    if not s:
        return None
    iso = ISO_RE.match(s)
    if iso and any(iso.groups()):
        h, mi, sec = iso.groups()
        return int(h or 0) * 3600 + int(mi or 0) * 60 + float(sec or 0)
    d = DURATION_RE.match(s)
    if d:
        return float(d.group(1)) * {"": 1, "s": 1, "m": 60, "h": 3600, "d": 86400}[d.group(2).lower()]
    return None


def is_quarkus_service(repo_root: Path, image_basename: str) -> bool:
    build = repo_root / image_basename / "build.gradle.kts"
    return build.is_file() and bool(QUARKUS_MARKERS.search(build.read_text(errors="replace")))


def dig(d, *keys):
    for k in keys:
        if not isinstance(d, dict):
            return None
        d = d.get(k)
    return d


def app_config(repo_root: Path, image_basename: str) -> dict:
    p = repo_root / image_basename / "src" / "main" / "resources" / "application.yaml"
    if not p.is_file():
        return {}
    try:
        doc = yaml.safe_load(p.read_text())
    except yaml.YAMLError:
        return {}
    return doc if isinstance(doc, dict) else {}


def strict_duration(label: str, raw) -> float | None:
    """None only when the value is absent; a present value that does not parse is an error."""
    if raw is None:
        return None
    v = parse_duration(raw)
    if v is None:
        raise ValueError(f"{label}={raw!r} is not a parseable duration (or an unresolvable placeholder)")
    return v


def budget(cfg: dict, envs: dict) -> tuple[float, float]:
    """(quarkus graceful timeout, quiesce timeout) in seconds; ValueError on an unparseable value."""
    q = strict_duration("quarkus.shutdown.timeout", envs.get("QUARKUS_SHUTDOWN_TIMEOUT", dig(cfg, "quarkus", "shutdown", "timeout"))) or 0.0
    enabled = str(envs.get("OPENBANK_SHUTDOWN_QUIESCE_ENABLED", dig(cfg, "openbank", "shutdown", "quiesce", "enabled")))
    if enabled.lower() == "false":
        return q, 0.0
    qt = strict_duration("openbank.shutdown.quiesce.timeout",
                         envs.get("OPENBANK_SHUTDOWN_QUIESCE_TIMEOUT", dig(cfg, "openbank", "shutdown", "quiesce", "timeout")))
    return q, QUIESCE_DEFAULT if qt is None else qt


def evaluate(components_dir: Path, repo_root: Path):
    subjects, findings = [], []
    kind_re = re.compile(
        r"^\s*kind:\s*[\"']?(" + "|".join(map(re.escape, sorted(WORKLOAD_KINDS))) + r")[\"']?\s*$", re.M
    )
    for path in sorted(components_dir.rglob("*.yaml")):
        text = path.read_text()
        if not kind_re.search(text):
            continue
        try:
            docs = list(yaml.safe_load_all(text))
        except yaml.YAMLError as exc:
            # A file that declares a workload kind but cannot be parsed is unverified, not clean.
            findings.append((str(path.relative_to(components_dir)), None, 0, 0, 0, f"unparseable YAML ({type(exc).__name__})"))
            continue
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") not in WORKLOAD_KINDS:
                continue
            pod = dig(doc, "spec", "template", "spec") or {}
            grace = pod.get("terminationGracePeriodSeconds", K8S_DEFAULT_GRACE)
            for c in pod.get("containers") or []:
                m = IMAGE_RE.search(str(c.get("image", "")))
                if not m or not is_quarkus_service(repo_root, m.group(1)):
                    continue
                envs = {e["name"]: e["value"] for e in (c.get("env") or []) if isinstance(e, dict) and "value" in e}
                name = f"{path.relative_to(components_dir)}:{doc['metadata'].get('name')}/{c.get('name')}"
                subjects.append(name)
                try:
                    q, qt = budget(app_config(repo_root, m.group(1)), envs)
                except ValueError as exc:
                    findings.append((name, grace, 0, 0, 0, str(exc)))
                    continue
                need = q + qt + MARGIN_SECONDS
                if not isinstance(grace, (int, float)) or grace < need:
                    findings.append((name, grace, q, qt, need, ""))
    return subjects, findings


def selftest() -> int:
    def mk(td: Path, shutdown: str | None, grace: int | None, extra_cfg: str = "", env: str = ""):
        (td / "openbank-x-service" / "src/main/resources").mkdir(parents=True, exist_ok=True)
        (td / "openbank-x-service" / "build.gradle.kts").write_text('id("openbank.quarkus-service")\n')
        cfg = "quarkus:\n  application:\n    name: x\n"
        if shutdown:
            cfg += f"  shutdown:\n    timeout: {shutdown}\n"
        (td / "openbank-x-service" / "src/main/resources/application.yaml").write_text(cfg + extra_cfg)
        comp = td / "components"
        comp.mkdir(exist_ok=True)
        g = f"      terminationGracePeriodSeconds: {grace}\n" if grace is not None else ""
        (comp / "a.yaml").write_text(
            "apiVersion: apps/v1\nkind: Deployment\nmetadata: {name: x}\nspec:\n  template:\n    spec:\n"
            + g + "      containers:\n        - name: x\n          image: 1.dkr.ecr/openbank-x-service:sandbox-1\n" + env
        )
        return comp

    cases = [  # (label, shutdown, grace, extra_cfg, env, expect_finding)
        ("30S + 10 default quiesce, k8s default grace -> FAIL", "30S", None, "", "", True),
        ("grace 44 is one second short of 45 -> FAIL", "30S", 44, "", "", True),
        ("grace 45 covers 30+10+5 -> OK", "30S", 45, "", "", False),
        ("no shutdown timeout, default grace: 0+10+5 <= 30 -> OK", None, None, "", "", False),
        ("quiesce raised in application.yaml to PT25S, grace 45 -> FAIL", "30S", 45,
         "openbank:\n  shutdown:\n    quiesce:\n      timeout: PT25S\n", "", True),
        ("quiesce disabled, 30S + 0 + 5 = 35 > default 30 -> FAIL", "30S", None,
         "openbank:\n  shutdown:\n    quiesce:\n      enabled: false\n", "", True),
        ("quiesce disabled, grace 35 -> OK", "30S", 35,
         "openbank:\n  shutdown:\n    quiesce:\n      enabled: false\n", "", False),
        ("env QUARKUS_SHUTDOWN_TIMEOUT=60S overrides yaml 30S, grace 45 -> FAIL", "30S", 45, "",
         "          env:\n            - name: QUARKUS_SHUTDOWN_TIMEOUT\n              value: 60S\n", True),
        ("non-numeric grace -> FAIL", "30S", '"45"', "", "", True),
        ("garbage QUARKUS_SHUTDOWN_TIMEOUT env, grace 45 -> FAIL (not read as 0)", "30S", 45, "",
         "          env:\n            - name: QUARKUS_SHUTDOWN_TIMEOUT\n              value: soon\n", True),
        ("unresolvable ${VAR} timeout without default in yaml -> FAIL", "${SHUTDOWN_T}", 45, "", "", True),
        ("empty-default placeholder timeout -> FAIL", "${SHUTDOWN_T:}", 45, "", "", True),
        ("garbage quiesce timeout in yaml -> FAIL", "30S", 45,
         "openbank:\n  shutdown:\n    quiesce:\n      timeout: later\n", "", True),
    ]
    bad = 0
    for label, sd, g, cfg, env, want in cases:
        with tempfile.TemporaryDirectory() as t:
            td = Path(t)
            if isinstance(g, str):
                comp = mk(td, sd, 1, cfg, env)
                f = comp / "a.yaml"
                f.write_text(f.read_text().replace("terminationGracePeriodSeconds: 1", f"terminationGracePeriodSeconds: {g}"))
            else:
                comp = mk(td, sd, g, cfg, env)
            subjects, findings = evaluate(comp, td)
            if len(subjects) != 1 or bool(findings) != want:
                print(f"selftest FAIL: {label}: subjects={subjects} findings={findings}")
                bad += 1
    # An unparseable workload file is a finding, not a skip.
    with tempfile.TemporaryDirectory() as t:
        td = Path(t)
        comp = mk(td, "30S", 45)
        (comp / "broken.yaml").write_text("kind: Deployment\nspec: [unclosed\n  - x: : :\n")
        _, findings = evaluate(comp, td)
        if [f[0] for f in findings] != ["broken.yaml"]:
            print(f"selftest FAIL: unparseable workload file was not reported: {findings}")
            bad += 1
    # Out-of-scope image: a non-Quarkus openbank image is not a subject at all.
    with tempfile.TemporaryDirectory() as t:
        td = Path(t)
        comp = mk(td, "30S", None)
        (td / "openbank-x-service" / "build.gradle.kts").write_text("plain\n")
        subjects, _ = evaluate(comp, td)
        if subjects:
            print(f"selftest FAIL: non-Quarkus image counted as subject: {subjects}")
            bad += 1
    for raw, want in (("30S", 30), ("PT10S", 10), ("2m", 120), (45, 45), ("${X:30S}", 30), ("junk", None)):
        if parse_duration(raw) != want:
            print(f"selftest FAIL: parse_duration({raw!r}) = {parse_duration(raw)!r}, want {want!r}")
            bad += 1
    if bad:
        return 1
    print("selftest OK")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--enforce", action="store_true")
    args = ap.parse_args()
    if args.selftest:
        return selftest()
    subjects, findings = evaluate(COMPONENTS, ROOT)
    print(f"SUBJECTS={len(subjects)}")
    for name, grace, q, qt, need, why in findings:
        if why:
            print(f"::error::check-shutdown-budget: {name} cannot be checked: {why} — fix the value or the file")
            continue
        print(f"::error::check-shutdown-budget: {name} terminationGracePeriodSeconds={grace} but "
              f"quarkus.shutdown.timeout {q:g}s + quiesce {qt:g}s + {MARGIN_SECONDS:g}s margin = {need:g}s — "
              "the kubelet SIGKILLs the pod mid-shutdown; raise terminationGracePeriodSeconds on the pod spec")
    if findings:
        return 1 if args.enforce else 0
    print(f"check-shutdown-budget: OK — {len(subjects)} Quarkus workloads fit their shutdown budget")
    return 0


if __name__ == "__main__":
    sys.exit(main())
