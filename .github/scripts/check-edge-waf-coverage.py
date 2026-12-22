#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every HTTPS listener on the shared edge has a WAF policy or a written reason not to.

Until 2026-12 one of sixteen public hosts had a WAF and nothing said so: a listener without a
policy looks exactly like one that was considered and exempted. This compares the listeners in
envoy-gateway/gateway.yaml with the targets and the exemption annotation in waf-baseline.yaml.
Whether the policies WORK is a different question, answered by openbank-infra/tests/edge-waf.

Usage:
    check-edge-waf-coverage.py [--root DIR]
    check-edge-waf-coverage.py --selftest
"""
from __future__ import annotations

import argparse
import shutil
import sys
import tempfile
from pathlib import Path

import gatelib

REPO = Path(__file__).resolve().parents[2]
EDGE = "openbank-infra/gitops/components/envoy-gateway"
EXEMPT = "open-bank.tech/waf-exempt-listeners"


def docs(path: Path) -> list[dict]:
    return [d for d in gatelib.loads_all(path.read_text(encoding="utf-8"), pure_python=True) if d]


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
    for m in policy["spec"]["dynamicModule"]:
        modes = [d.split()[1] for d in m["config"]["directives"] if d.startswith("SecRuleEngine")]
        if modes not in (["On"], ["DetectionOnly"]):
            bad.append(f"waf-baseline.yaml sets SecRuleEngine to {modes}; it must be On or DetectionOnly, once")
    if "waf-baseline.yaml" not in docs(edge / "kustomization.yaml")[0]["resources"]:
        bad.append("waf-baseline.yaml is not in kustomization.yaml, so it is never applied")
    return bad, len(listeners)


def selftest() -> int:
    if scan(REPO)[0]:
        print("SELFTEST FAIL: the committed tree is not clean, so a negative control proves nothing")
        return 1
    cases = [
        ("new listener", "gateway.yaml", "- name: https-api\n", "- name: https-new\n", "https-new has no WAF policy"),
        ("dropped exemption", "waf-baseline.yaml", "      https-glitchtip:", "      # gone:", "https-glitchtip has no WAF policy"),
        ("empty reason", "waf-baseline.yaml", "https-glitchtip: machine", "https-glitchtip:\n      # machine", "has no reason"),
        ("engine off", "waf-baseline.yaml", "SecRuleEngine DetectionOnly", "SecRuleEngine Off", "must be On or DetectionOnly"),
        ("not applied", "kustomization.yaml", "  - waf-baseline.yaml\n", "", "never applied"),
    ]
    failed = 0
    for name, file, old, new, want in cases:
        with tempfile.TemporaryDirectory() as tmp:
            shutil.copytree(REPO / EDGE, Path(tmp) / EDGE)
            p = Path(tmp) / EDGE / file
            text = p.read_text(encoding="utf-8")
            if old not in text:
                print(f"SELFTEST FAIL: {name}: fixture text is gone from {file}")
                failed += 1
                continue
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
