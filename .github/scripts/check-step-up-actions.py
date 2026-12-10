#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Every `rules.yaml: step_up.actions` entry is covered by the step-up rule in the shared
REST policy, names a real `@Authorize` action, and is never an M2M-declared write.

WHY (ADR-0399, #16327)

ADR-0399 lists high-impact staff actions that require a fresh passkey assertion
(`acr == step_up.acr`, `auth_time` within `max_age_seconds`). The list lives in rules.yaml and
the decision in `openbank-libs/governance/policies/rest.rego`. Three ways the list can stop
meaning anything without any test going red:

  1. The rego stops reading the list (the membership rule is renamed or reworded), so every
     entry is decorative. Proven BY EFFECT when `opa` is on PATH: each listed action is
     evaluated against the real policy with the real rules data and an input carrying no acr;
     the policy must report `step_up_required`. Without `opa` the check falls back to a
     static reading of the rule and SAYS SO — it never reports the behavioural check as done.
  2. An entry names an action no endpoint carries (typo, rename), so nothing is protected.
  3. An entry is also in `shared_m2m_matrix_write_grants.declared`: a step-up action has no
     M2M caller by construction (D2), so declaring one as M2M-reachable contradicts it.

An empty `actions` list is a failure, not a pass: the gate would be green about nothing.

Usage:
  check-step-up-actions.py [--root .] [--enforce]   advisory unless --enforce
  check-step-up-actions.py --self-test
"""
from __future__ import annotations

import argparse
import json
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

RULES = "openbank-libs/governance/rules.yaml"
REGO = "openbank-libs/governance/policies/rest.rego"
MEMBERSHIP_RE = re.compile(r"^step_up_action\s+if\s+input\.action\s+in\s+data\.rules\.step_up\.actions\s*$", re.M)
DENY_RE = re.compile(r'"reason":\s*"step_up_required"')
ALLOW_GUARD_RE = re.compile(r"^\s*not step_up_denied\s*$", re.M)
AUTHORIZE_RE = re.compile(r'@Authorize\(\s*action\s*=\s*"([^"]+)"')


def authorize_actions(root: Path) -> set[str]:
    found: set[str] = set()
    for p in root.glob("openbank-*/src/main/kotlin/**/*.kt"):
        try:
            found.update(AUTHORIZE_RE.findall(p.read_text(encoding="utf-8", errors="replace")))
        except OSError:
            continue
    return found


def opa_proof(policy_dir: Path, rules: dict, actions: list[str]) -> list[str]:
    """Evaluate the real policy per action; return findings. Caller ensures `opa` exists."""
    findings: list[str] = []
    with tempfile.TemporaryDirectory() as td:
        data = Path(td) / "data.json"
        data.write_text(json.dumps({"rules": rules}, default=str))
        for action in actions:
            inp = Path(td) / "input.json"
            inp.write_text(json.dumps({
                "principal": {"service_account": False, "id": "step-up-probe", "type": "HUMAN",
                              "roles": ["ROLE_ADMIN"]},
                "action": action,
                "attributes": {},
            }))
            proc = subprocess.run(
                ["opa", "eval", "-f", "json", "-d", str(policy_dir / "rest.rego"), "-d", str(data),
                 "-i", str(inp), "data.openbank.rest.step_up_required"],
                capture_output=True, text=True,
            )
            if proc.returncode != 0:
                findings.append(f"{action}: opa eval failed: {proc.stderr.strip()[:300]}")
                continue
            res = json.loads(proc.stdout).get("result") or []
            value = res[0]["expressions"][0]["value"] if res else None
            if value is not True:
                findings.append(f"{action}: rest.rego does not compute step_up_required for it (got {value!r})")
    return findings


def check(root: Path, use_opa: bool | None = None) -> tuple[list[str], list[str]]:
    """Return (findings, notes)."""
    findings: list[str] = []
    notes: list[str] = []
    rules = yaml.safe_load((root / RULES).read_text())
    block = rules.get("step_up")
    if not isinstance(block, dict):
        return [f"{RULES}: no step_up block"], notes
    actions = block.get("actions") or []
    if not actions:
        return [f"{RULES}: step_up.actions is empty — the gate would be green about nothing"], notes
    for key in ("acr", "max_age_seconds", "enforce"):
        if key not in block:
            findings.append(f"{RULES}: step_up.{key} missing")

    rego = (root / REGO).read_text()
    static_ok = True
    if not MEMBERSHIP_RE.search(rego):
        findings.append(f"{REGO}: no `step_up_action if input.action in data.rules.step_up.actions` rule")
        static_ok = False
    if not DENY_RE.search(rego):
        findings.append(f"{REGO}: no deny head with reason step_up_required")
    if not ALLOW_GUARD_RE.search(rego):
        findings.append(f"{REGO}: the allow head is not guarded by `not step_up_denied`")

    known = authorize_actions(root)
    for a in actions:
        if a not in known:
            findings.append(f"step_up.actions: {a!r} names no @Authorize(action=...) in any src/main")

    declared = ((rules.get("shared_m2m_matrix_write_grants") or {}).get("declared")) or []
    declared_names = {d if isinstance(d, str) else (d or {}).get("action") for d in declared}
    for a in actions:
        if a in declared_names:
            findings.append(f"step_up.actions: {a!r} is declared M2M-reachable in shared_m2m_matrix_write_grants")

    if use_opa is None:
        use_opa = shutil.which("opa") is not None
    if use_opa and static_ok:
        findings.extend(opa_proof(root / Path(REGO).parent, rules, actions))
        notes.append(f"behavioural proof: opa eval over {len(actions)} action(s)")
    else:
        notes.append("behavioural proof NOT run (opa not on PATH or rule missing) — static reading only")
    notes.append(f"SUBJECTS={len(actions)}")
    return findings, notes


def self_test() -> int:
    real = Path(__file__).resolve().parents[2]
    have_opa = shutil.which("opa") is not None
    failures = 0

    def scratch(mutate_rules=None, mutate_rego=None) -> Path:
        td = Path(tempfile.mkdtemp(prefix="stepup-selftest-"))
        (td / Path(RULES).parent).mkdir(parents=True)
        (td / Path(REGO).parent).mkdir(parents=True, exist_ok=True)
        rules = yaml.safe_load((real / RULES).read_text())
        rego = (real / REGO).read_text()
        real_actions = list(rules["step_up"]["actions"])
        if mutate_rules:
            mutate_rules(rules)
        if mutate_rego:
            rego = mutate_rego(rego)
        (td / RULES).write_text(yaml.safe_dump(rules))
        (td / REGO).write_text(rego)
        k = td / "openbank-x/src/main/kotlin/X.kt"
        k.parent.mkdir(parents=True)
        k.write_text("".join(
            f'@Authorize(action = "{action}", resource = "#id")\n'
            for action in real_actions
        ))
        return td

    def expect(name, td, want_red, use_opa=None):
        nonlocal failures
        findings, _ = check(td, use_opa)
        red = bool(findings)
        ok = red == want_red
        failures += 0 if ok else 1
        print(f"  {'ok ' if ok else 'BAD'} {name}: {'red' if red else 'green'} {findings[:1]}")
        shutil.rmtree(td, ignore_errors=True)

    print("check-step-up-actions self-test")
    expect("known-negative: real rules + rego", scratch(), False)
    expect("empty actions list", scratch(lambda r: r["step_up"].__setitem__("actions", [])), True)
    expect("action with no endpoint",
           scratch(lambda r: r["step_up"]["actions"].append("market.activate-nonexistent")), True)
    expect("step-up action declared M2M",
           scratch(lambda r: r["shared_m2m_matrix_write_grants"].__setitem__("declared", ["catalog.publish-ir"])), True)
    expect("rego membership rule removed",
           scratch(mutate_rego=lambda s: MEMBERSHIP_RE.sub("step_up_action if false", s)), True)
    expect("deny reason removed",
           scratch(mutate_rego=lambda s: s.replace('"reason": "step_up_required"', '"reason": "x"')), True)
    if have_opa:
        # Static text intact, behaviour broken: only the opa proof can see this one.
        expect("rego membership defeated by effect (opa)",
               scratch(mutate_rego=lambda s: s.replace(
                   "step_up_required if count(step_up_violations) > 0",
                   "step_up_required if { count(step_up_violations) > 0; false }")), True, use_opa=True)
    else:
        print("  SKIP behavioural case: opa not on PATH")
    print(f"self-test: {'PASS' if failures == 0 else 'FAIL'} ({failures} wrong verdict(s))")
    return 0 if failures == 0 else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    findings, notes = check(Path(args.root))
    for n in notes:
        print(n)
    for f in findings:
        print(f"::{'error' if args.enforce else 'warning'}::step-up-actions: {f}")
    if not findings:
        print("step-up-actions: OK")
    return 1 if findings and args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
