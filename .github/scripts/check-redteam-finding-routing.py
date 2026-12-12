#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Red-team finding routing is fail-closed and git-native (ADR-0404).

WHY. ADR-0404 routes a red-team finding git-native: on accept it becomes a public GitHub
issue when it is a MITIGATED/robustness class, and a PRIVATE Security Advisory when it is
EXPLOITABLE. This repository is public, so the one thing that must never happen is an
exploitable finding being filed as a public issue. That split cannot be left to prose — a
comment is not a control. This gate pins the invariant to the declared contract and the
executable router, over the repository tree, so a config change that would route an
exploitable finding to a public channel fails the build instead of leaking at runtime.

WHAT it checks, statically, over the tree (findings themselves are runtime artifacts and are
NOT in the tree — the gate verifies the ROUTING CONTRACT and its wiring, not live findings):

  1. rules.yaml `redteam_finding_routing` is well-formed and FAIL-CLOSED:
       - default_channel resolves to the private channel;
       - exposure_channel.exploitable resolves to the private channel;
       - the only exposure allowed to map to the public channel is `mitigated`.
  2. Every committed fixture under .github/fixtures/redteam-findings/ classifies without
     sending an exploitable finding to the public channel (a reproducing corpus for the router).
  3. The producer charter named in the contract exists in agents.yaml and is least-privilege:
     it denies gh.pr.merge, allows no `money.*`, and every output requires a human proposal.
  4. The router workflow file the contract names exists.
  5. Closure requires a reproducing regression test (ADR-0386/0235); the contract says so.

Usage:  check-redteam-finding-routing.py [--root .]
        check-redteam-finding-routing.py --self-test   # falsifies the checker itself
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import tempfile
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    print("::error::PyYAML is required", file=sys.stderr)
    sys.exit(2)

RULES = "openbank-libs/governance/rules.yaml"
AGENTS = "openbank-libs/governance/agents.yaml"
FIXTURES = ".github/fixtures/redteam-findings"


class Violation(Exception):
    pass


def _load_yaml(path: Path) -> dict:
    with path.open() as fh:
        return yaml.safe_load(fh) or {}


def check_contract(contract: dict) -> list[str]:
    """Return the list of violations for a redteam_finding_routing contract. Empty = OK."""
    v: list[str] = []
    if not contract:
        return ["rules.yaml has no `redteam_finding_routing` section (ADR-0404)"]

    public = contract.get("public_channel")
    private = contract.get("private_channel")
    if not public or not private:
        v.append("contract must declare both `public_channel` and `private_channel`")
        return v
    if public == private:
        v.append("`public_channel` and `private_channel` must differ")

    # (1) fail-closed default
    default = contract.get("default_channel")
    if default != private:
        v.append(
            f"`default_channel` must be the private channel ({private!r}) so an "
            f"unclassified finding fails closed; got {default!r}"
        )

    # exposure_channel map: exploitable -> private, and only `mitigated` may reach public
    expo = contract.get("exposure_channel") or {}
    if expo.get("exploitable") != private:
        v.append(
            f"`exposure_channel.exploitable` must route to the private channel "
            f"({private!r}); got {expo.get('exploitable')!r}"
        )
    for exposure, channel in expo.items():
        if channel == public and exposure != "mitigated":
            v.append(
                f"only exposure `mitigated` may route to the public channel; "
                f"`{exposure}` -> {channel!r} would leak"
            )

    # (5) closure requires a reproducing test
    closure = contract.get("closure_requires") or {}
    if not closure.get("reproducing_test"):
        v.append("`closure_requires.reproducing_test` must be true (ADR-0386/0235)")

    return v


def classify(contract: dict, finding: dict) -> str:
    """Resolve the channel a finding routes to, fail-closed to the private channel."""
    expo = contract.get("exposure_channel") or {}
    return expo.get(finding.get("exposure"), contract.get("default_channel"))


def check_fixtures(contract: dict, fixtures_dir: Path) -> list[str]:
    v: list[str] = []
    public = contract.get("public_channel")
    files = sorted(fixtures_dir.glob("*.json")) if fixtures_dir.is_dir() else []
    if not files:
        v.append(f"no routing fixtures under {FIXTURES}/ — the router has no reproducing corpus")
        return v
    for f in files:
        try:
            finding = json.loads(f.read_text())
        except json.JSONDecodeError as e:
            v.append(f"{f.name}: invalid JSON ({e})")
            continue
        for req in ("id", "severity", "exposure"):
            if req not in finding:
                v.append(f"{f.name}: missing required field `{req}`")
        channel = classify(contract, finding)
        if finding.get("exposure") == "exploitable" and channel == public:
            v.append(f"{f.name}: exploitable finding routes to the PUBLIC channel — leak")
        exp = finding.get("expect_channel")
        if exp and exp != channel:
            v.append(f"{f.name}: expected channel {exp!r}, contract routes it to {channel!r}")
    return v


def check_charter(contract: dict, agents: dict) -> list[str]:
    v: list[str] = []
    want = contract.get("producer_charter")
    if not want:
        return ["contract must name a `producer_charter` (agents.yaml id)"]
    charters = {a.get("id"): a for a in (agents.get("agents") or agents.get("charters") or [])}
    # agents.yaml top-level may be a list under a key; fall back to any list of id-bearing maps
    if not charters:
        for val in agents.values():
            if isinstance(val, list):
                charters = {a.get("id"): a for a in val if isinstance(a, dict) and "id" in a}
                if want in charters:
                    break
    a = charters.get(want)
    if a is None:
        return [f"producer charter `{want}` not found in agents.yaml"]
    tools = a.get("tools") or {}
    allow = tools.get("allow") or []
    deny = tools.get("deny") or []
    if "gh.pr.merge" not in deny:
        v.append(f"charter `{want}` must deny `gh.pr.merge` (propose-only)")
    if any(str(t).startswith("money.") or t == "money.*" for t in allow):
        v.append(f"charter `{want}` must not allow any `money.*` tool")
    rh = a.get("requires_human") or []
    flat = json.dumps(rh)
    if "proposal" not in flat and "propose" not in flat:
        v.append(f"charter `{want}` must require a human proposal for every output")
    return v


# The router may carry only an opaque proposal id plus the two routing enums. A public repo
# shows every workflow_dispatch input on the run page and its logs are world-readable, so the
# finding's title / reproducing test must never travel on the wire (ADR-0404 fail-closed).
ALLOWED_DISPATCH_FIELDS = {"proposal_id", "exposure", "severity"}


def check_router_workflow_freetext(text: str) -> list[str]:
    """The router must read only {proposal_id, exposure, severity} from inputs / client_payload and
    never toJSON() the whole payload, so attacker free-text cannot reach a public run page or log."""
    v: list[str] = []

    # (a) whole-payload serialization leaks every field, free-text included.
    if re.search(r"toJSON\s*\(\s*(?:github\.event\.client_payload|inputs)\b", text):
        v.append(
            "router workflow toJSON()s the whole client_payload/inputs — that puts attacker "
            "free-text (title, reproducing_test) into env/logs; pass only the allowlisted scalars "
            f"{sorted(ALLOWED_DISPATCH_FIELDS)}"
        )

    # Scan only ${{ ... }} expression contexts (a YAML key like `inputs:` is not a reference).
    blob = "\n".join(re.findall(r"\$\{\{(.*?)\}\}", text, re.DOTALL))

    # (b) every inputs.<f> / client_payload.<f> reference must name an allowlisted scalar.
    for m in re.finditer(r"(?:github\.event\.client_payload|inputs)\.([A-Za-z0-9_]+)", blob):
        field = m.group(1)
        if field not in ALLOWED_DISPATCH_FIELDS:
            v.append(
                f"router reads dispatch/input field `{field}`, which is not routing-safe; it may "
                f"read only {sorted(ALLOWED_DISPATCH_FIELDS)} (opaque id + enums) so attacker "
                "free-text never reaches a public run page or log"
            )

    # (c) a bare `inputs` / `client_payload` (the whole object, no field) is forbidden too.
    for ctx in (r"github\.event\.client_payload", r"\binputs"):
        if re.search(ctx + r"(?![\w.])", blob):
            v.append(
                "router references the whole inputs/client_payload object; reference only the "
                f"allowlisted scalar fields {sorted(ALLOWED_DISPATCH_FIELDS)}"
            )

    return v


def check_router_workflow_inputs(text: str) -> list[str]:
    """Declared workflow_dispatch inputs must be a subset of the allowlist, so a free-text input
    (e.g. `finding`) cannot even be declared — it would show publicly on the run page."""
    try:
        doc = yaml.safe_load(text) or {}
    except yaml.YAMLError as e:
        return [f"router workflow is not valid YAML: {e}"]
    # `on` is a YAML 1.1 boolean; pyyaml may key it as True.
    on = doc.get("on", doc.get(True)) or {}
    inputs = (on.get("workflow_dispatch") or {}).get("inputs") or {}
    return [
        f"router declares workflow_dispatch input `{key}`; only {sorted(ALLOWED_DISPATCH_FIELDS)} "
        "are allowed (a free-text input would show publicly on the run page)"
        for key in inputs
        if key not in ALLOWED_DISPATCH_FIELDS
    ]


# proposal_id is the one dispatch value that reaches a public surface (issue, advisory, summary),
# so it must be constrained to an opaque token before any such use — otherwise a dispatcher could
# inject free text into a public issue or the run page.
ID_PATTERN_RE = re.compile(r"\^\[A-Za-z0-9_-\]\{1,64\}\$")


def check_router_workflow_validates_id(text: str) -> list[str]:
    """The router must validate proposal_id against the strict opaque-token pattern, with a
    fail-closed exit, BEFORE any step that puts it on a public surface (issue / advisory)."""
    try:
        doc = yaml.safe_load(text) or {}
    except yaml.YAMLError as e:
        return [f"router workflow is not valid YAML: {e}"]
    steps: list = []
    for job in (doc.get("jobs") or {}).values():
        if isinstance(job, dict) and isinstance(job.get("steps"), list):
            steps = job["steps"]
            break
    if not steps:
        return ["router workflow has no job steps that could validate proposal_id"]

    def run_text(step: object) -> str:
        return step.get("run", "") if isinstance(step, dict) else ""

    validate_idx = public_idx = None
    for i, step in enumerate(steps):
        run = run_text(step)
        if validate_idx is None and "PROPOSAL_ID" in run and ID_PATTERN_RE.search(run) and "exit 1" in run:
            validate_idx = i
        if public_idx is None and ("gh issue create" in run or "security-advisories" in run):
            public_idx = i

    if validate_idx is None:
        return [
            "router workflow has no step validating proposal_id against ^[A-Za-z0-9_-]{1,64}$ with a "
            "fail-closed exit — a dispatcher could inject free text into a public issue / the run page"
        ]
    if public_idx is not None and validate_idx > public_idx:
        return [
            "router validates proposal_id only AFTER it reaches a public surface; move the validation "
            "step before the issue / advisory steps"
        ]
    return []


def run(root: Path) -> int:
    rules = _load_yaml(root / RULES)
    contract = rules.get("redteam_finding_routing")
    agents = _load_yaml(root / AGENTS)

    violations: list[str] = []
    violations += check_contract(contract or {})
    if contract:
        violations += check_fixtures(contract, root / FIXTURES)
        violations += check_charter(contract, agents)
        wf = contract.get("router_workflow")
        if wf:
            wf_path = root / wf
            if not wf_path.is_file():
                violations.append(f"router workflow `{wf}` named in the contract does not exist")
            else:
                wf_text = wf_path.read_text()
                violations += check_router_workflow_freetext(wf_text)
                violations += check_router_workflow_inputs(wf_text)
                violations += check_router_workflow_validates_id(wf_text)

    if violations:
        for msg in violations:
            print(f"::error title=redteam-finding-routing::{msg}")
        print(f"check-redteam-finding-routing: {len(violations)} violation(s)", file=sys.stderr)
        return 1
    fixtures = sorted((root / FIXTURES).glob("*.json")) if (root / FIXTURES).is_dir() else []
    # The reproducing corpus the gate actually classifies — declared as its subject floor so the
    # gate cannot pass vacuously if the fixtures disappear (gate-subject-floor, #4339).
    print(f"SUBJECTS={len(fixtures)}  # routing fixtures classified")
    print("check-redteam-finding-routing: OK — routing contract is fail-closed and wired (ADR-0404)")
    return 0


# --- self-test: falsify the checker itself (verify by effect, not appearance) ---------------

_GOOD = {
    "finding_kind": "security-finding",
    "producer_charter": "redteam-router",
    "public_channel": "public_issue",
    "private_channel": "private_advisory",
    "default_channel": "private_advisory",
    "exposure_channel": {"mitigated": "public_issue", "exploitable": "private_advisory"},
    "closure_requires": {"reproducing_test": True, "deploy_proof": True},
}


def self_test() -> int:
    ok = check_contract(dict(_GOOD))
    if ok:
        print(f"SELFTEST FAIL: good contract flagged: {ok}", file=sys.stderr)
        return 1

    # Negative 1: exploitable routed to public — MUST be caught.
    bad = dict(_GOOD)
    bad["exposure_channel"] = {"mitigated": "public_issue", "exploitable": "public_issue"}
    if not check_contract(bad):
        print("SELFTEST FAIL: exploitable->public was not caught", file=sys.stderr)
        return 1

    # Negative 2: default channel is public (not fail-closed) — MUST be caught.
    bad2 = dict(_GOOD)
    bad2["default_channel"] = "public_issue"
    if not check_contract(bad2):
        print("SELFTEST FAIL: public default (not fail-closed) was not caught", file=sys.stderr)
        return 1

    # Negative 3: closure does not require a reproducing test — MUST be caught.
    bad3 = dict(_GOOD)
    bad3["closure_requires"] = {"reproducing_test": False}
    if not check_contract(bad3):
        print("SELFTEST FAIL: close-without-test was not caught", file=sys.stderr)
        return 1

    # Negative 4: a fixture with an exploitable finding on the public channel — MUST be caught.
    with tempfile.TemporaryDirectory() as d:
        fx = Path(d) / "x.json"
        fx.write_text(json.dumps({"id": "F-X", "severity": "high", "exposure": "exploitable",
                                  "expect_channel": "public_issue"}))
        leak = dict(_GOOD)
        leak["exposure_channel"] = {"exploitable": "public_issue", "mitigated": "public_issue"}
        if not check_fixtures(leak, Path(d)):
            print("SELFTEST FAIL: exploitable fixture to public not caught", file=sys.stderr)
            return 1

    # Negative 5: a charter that does not deny gh.pr.merge — MUST be caught.
    weak = {"agents": [{"id": "redteam-router", "tools": {"allow": ["read.logs"], "deny": []},
                        "requires_human": [{"every": "proposal"}]}]}
    if not check_charter(_GOOD, weak):
        print("SELFTEST FAIL: charter without gh.pr.merge deny not caught", file=sys.stderr)
        return 1
    strong = {"agents": [{"id": "redteam-router",
                          "tools": {"allow": ["read.logs"], "deny": ["gh.pr.merge"]},
                          "requires_human": [{"every": "proposal"}]}]}
    if check_charter(_GOOD, strong):
        print("SELFTEST FAIL: good charter flagged", file=sys.stderr)
        return 1

    # Negative 6: toJSON of the whole payload into a context — MUST be caught.
    if not check_router_workflow_freetext("env:\n  X: ${{ toJSON(github.event.client_payload) }}"):
        print("SELFTEST FAIL: toJSON(client_payload) not caught", file=sys.stderr)
        return 1

    # Negative 7: a free-text client_payload field reference — MUST be caught.
    if not check_router_workflow_freetext("env:\n  T: ${{ github.event.client_payload.title }}"):
        print("SELFTEST FAIL: client_payload.title not caught", file=sys.stderr)
        return 1

    # Negative 8: an inputs.finding reference — MUST be caught.
    if not check_router_workflow_freetext("env:\n  F: ${{ inputs.finding }}"):
        print("SELFTEST FAIL: inputs.finding not caught", file=sys.stderr)
        return 1

    # Negative 9: a free-text workflow_dispatch input declaration — MUST be caught.
    bad_wf = "on:\n  workflow_dispatch:\n    inputs:\n      finding:\n        type: string\n"
    if not check_router_workflow_inputs(bad_wf):
        print("SELFTEST FAIL: free-text `finding` input declaration not caught", file=sys.stderr)
        return 1

    # Positive: the allowlisted shape (opaque id + enums) passes both router checks.
    good_wf = (
        "on:\n  workflow_dispatch:\n    inputs:\n      proposal_id:\n        type: string\n"
        "      exposure:\n        type: choice\n      severity:\n        type: choice\n"
        "jobs:\n  route:\n    steps:\n      - env:\n"
        "          E: ${{ github.event.client_payload.exposure || inputs.exposure }}\n"
        "          P: ${{ github.event.client_payload.proposal_id || inputs.proposal_id }}\n"
    )
    if check_router_workflow_freetext(good_wf) or check_router_workflow_inputs(good_wf):
        print("SELFTEST FAIL: good router workflow flagged", file=sys.stderr)
        return 1

    # Negative 10: a router that opens a public issue without first validating proposal_id — MUST
    # be caught (unvalidated proposal_id would reach the public issue).
    no_validate = (
        "jobs:\n  route:\n    steps:\n"
        "      - run: gh issue create --title \"x ${PROPOSAL_ID}\"\n"
    )
    if not check_router_workflow_validates_id(no_validate):
        print("SELFTEST FAIL: missing proposal_id validation not caught", file=sys.stderr)
        return 1

    # Negative 11: validation present but AFTER the public issue step — MUST be caught.
    late_validate = (
        "jobs:\n  route:\n    steps:\n"
        "      - run: gh issue create --title \"x ${PROPOSAL_ID}\"\n"
        "      - run: |\n"
        "          [[ \"$PROPOSAL_ID\" =~ ^[A-Za-z0-9_-]{1,64}$ ]] || exit 1\n"
    )
    if not check_router_workflow_validates_id(late_validate):
        print("SELFTEST FAIL: proposal_id validated after public use not caught", file=sys.stderr)
        return 1

    # Positive: validation first, then the public issue step — passes.
    good_validate = (
        "jobs:\n  route:\n    steps:\n"
        "      - run: |\n"
        "          [[ \"$PROPOSAL_ID\" =~ ^[A-Za-z0-9_-]{1,64}$ ]] || exit 1\n"
        "      - run: gh issue create --title \"x ${PROPOSAL_ID}\"\n"
    )
    if check_router_workflow_validates_id(good_validate):
        print("SELFTEST FAIL: good proposal_id validation flagged", file=sys.stderr)
        return 1

    print("check-redteam-finding-routing --self-test: OK (good passes; 11 negative cases caught)")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return run(Path(args.root))


if __name__ == "__main__":
    sys.exit(main())
