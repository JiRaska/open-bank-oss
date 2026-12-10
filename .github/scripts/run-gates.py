#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# The gate runner: executes the gates declared in .github/gates/gates.yaml.
#
# WHY THIS EXISTS
#   The gates used to be 79 sequential steps in ci.yml's `validate` job — one runner, one
#   checkout, run end to end. The job grew 35 -> 97 steps in four weeks and its median wall
#   time 0.7 -> 2.4 min, linearly, on a REQUIRED check that every PR pays. This runner is
#   the second half of the fix (the first is the matrix shard in ci.yml): within a shard it
#   runs the gates CONCURRENTLY, so a shard costs max(gate) rather than sum(gates), and it
#   loads rules.yaml once instead of once per checker process.
#
# WHAT IT GUARANTEES — and the ordering that makes the guarantee real
#   For every gate that declares one, the SELF-TEST runs FIRST, and the gate does not run
#   at all if it did not get the expected verdict. This repo has been burnt three separate
#   times by a gate whose failure path had never once executed (#2165 printed a TypeError
#   instead of a finding, #2154 exited 1 while printing nothing, #2177 reported 455 findings
#   against a true 920), so a green gate is evidence only if its red is reachable.
#
#   Two shapes exist here and they have OPPOSITE exit conventions — conflating them is how
#   this runner's first draft declared all 11 existing self-tests "unfalsified" on a repo
#   where all 11 were fine:
#
#     selftest_expect: pass  (the DEFAULT, and what every checker in this repo uses today)
#       The command is the checker's own `--self-test` harness. It builds a fixture the gate
#       must flag, runs the gate against it, and asserts the gate went red — so the HARNESS
#       exits 0 when the gate is falsifiable. Exit 0 is the good news.
#
#     selftest_expect: fail
#       The command IS the known-positive: it invokes the gate directly against input the
#       gate must reject, so a zero exit means the gate did not reject it. Use this when a
#       checker has no --self-test mode but a one-line broken fixture exists.
#
#   Declare it, don't infer it. There is no signal in the command text that distinguishes
#   the two, and guessing wrong is silent in the safe-looking direction.
#
#   The runner applies the same standard to itself: `--self-test` runs a synthetic manifest
#   whose gates and self-tests are rigged to fail in each distinct way, and asserts the
#   runner reports each one. It is wired into CI as its own gate (see gates.yaml:
#   `gate-runner-self-test`), so this file cannot silently stop failing either.
#
# WHY NOT `continue-on-error` FOR ADVISORY GATES
#   Because 11 of the 12 advisory gates here are advisory INSIDE the script — they print
#   ::warning and exit 0 unless passed --enforce — so `continue-on-error` describes only 1
#   of them and a sweep for it reports the other 11 as enforced (#2392). `mode:` in the
#   manifest is the single declared answer, and check-advisory-gate-registration.py reads
#   it directly rather than inferring from a step name.
#
# Usage:
#   python3 .github/scripts/run-gates.py --group kotlin
#   python3 .github/scripts/run-gates.py --all
#   python3 .github/scripts/run-gates.py --only domain-purity-gate-hexagonal-invariant
#   python3 .github/scripts/run-gates.py --list
#   python3 .github/scripts/run-gates.py --self-test

import argparse
import concurrent.futures
import json
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import selftest_input_trace as sit  # noqa: E402  (sibling module; see its header)

try:
    import yaml
except ImportError:
    sys.stderr.write("PyYAML required: pip install pyyaml\n")
    sys.exit(2)

MANIFEST = ".github/gates/gates.yaml"
# Must match gatelib.CACHE_DIR_ENV. Not imported from it: run-gates.py has to load and validate
# the manifest even where a checker's dependencies are missing, and the string is the contract.
PARSE_CACHE_ENV = "GATE_PARSE_CACHE"
SUBJECTS_PREFIX = "SUBJECTS="  # must match gatelib.SUBJECTS_PREFIX
SUBJECTS_UNRESOLVED = "UNRESOLVED"  # must match gatelib.SUBJECTS_UNRESOLVED
# A gate that could not READ its subject (a timed-out API, an unreachable carrier member) prints this
# and exits non-zero. Must match merge_train_carrier.NOT_EVALUATED_LINE. #13400.
NOT_EVALUATED_LINE = "GATE_VERDICT=NOT_EVALUATED"
# Why a failed gate failed, in the --json record (`failure_kind`), so a machine reader never has to
# re-parse the log. Only "budget" and "not_evaluated" carry no finding about the change: the merge
# train treats a carrier red ONLY for those as inconclusive, never as a culprit (ADR-0343).
FAILURE_KINDS = ("content", "budget", "not_evaluated", "timeout", "unfalsified", "setup")
VALID_MODES = {"enforced", "advisory"}
VALID_WHEN = {"always", "pull_request"}
# The hard per-gate kill, unless a gate declares `timeout_seconds`. A `budget_seconds` above the
# effective timeout can never be enforced: the kill lands first and reads as a timeout, not as a
# budget finding. load() therefore refuses that pairing (#16788).
DEFAULT_TIMEOUT = 420
# Headroom warning threshold: a gate at or above this share of its budget or timeout (this run,
# or the main p95 in gate-runtime-measurements.json) is flagged BEFORE it reddens main.
HEADROOM_WARN = 0.8
MAX_TIMEOUT = 1800  # cap on a per-gate `timeout_seconds`
MEASUREMENTS = ".github/gates/gate-runtime-measurements.json"
VALID_EXPECT = {"pass", "fail"}

# ADR-0389 operational knob: ONE repository variable scales every SAFE gate's `budget_seconds`
# and hard timeout, so a slower runner fleet is answered by a var change instead of a PR that
# re-tunes dozens of gates.yaml lines (6 such PRs before this knob existed). Security,
# money-path and authorization/policy gates are NEVER scaled (ADR-0389 tie-break: the stricter
# class wins): their budgets are part of the control, not a performance hint.
BUDGET_MULTIPLIER_ENV = "GATE_BUDGET_MULTIPLIER"
# Floor 1.0: below it, 17 enforced gates would redden on their CPU budget, i.e. a "speed-up"
# knob that manufactures findings. The knob only ever buys headroom.
BUDGET_MULTIPLIER_MIN, BUDGET_MULTIPLIER_MAX = 1.0, 4.0
# ALLOW-list, not a deny-list: a gate is scaled ONLY if its group is explicitly SAFE AND its id
# names no security / money-path / policy / evidence control. Everything else — every gate in
# `security`, `supplychain`, `gitops`, any group added later, and any denied id — is exempt by
# default (ADR-0389 tie-break: the stricter class wins). Widening either list is a reviewed change,
# and the self-test pins a set of real gates that must stay unscaled.
BUDGET_SCALED_GROUPS = frozenset({"lint", "kotlin", "registry", "data", "api"})
BUDGET_DENY_ID_RE = re.compile(
    r"money|authz|opa|rego|policy|secret|threat|ledger|idempoten|four-eyes|realm|oidc|pdp|principal"
    r"|pci|ruleset|agent-merge|agent-review|mtls|tls|credential|outbox|card|provenance|attest|cosign"
    r"|honeytoken|dlq|deploy-hold|release-evidence|approval|supply|security|audit|sanction|payment"
    r"|matrix|acl|delegation|value-movement|screening|treasury|asvs|crypto|dast|enforcement|write"
    r"|scope|evidence|compliance|regulatory|high-risk|merge-train|merged-past-red|deregistered"
    r"|gate-runner|agent-pr-guard|lock-integrity|gh-token|gate-invocation|gate-selftest"
    r"|gate-subject-floor|selftest-inputs|armed-prs|taint|synthetic|pg-extension"
)
# The `gates` job in ci.yml runs under a 25-minute gate budget; a scaled per-gate kill above that
# (minus a margin for setup/report) could never fire — the job would be cancelled first, which
# reads as "not a verdict" rather than a timeout finding. The self-test pins this to ci.yml.
GATES_JOB_TIMEOUT_SECONDS = 25 * 60
# Preserve the per-gate ADR-0389 cap when the aggregate job gets extra tracing time.
SCALED_GATE_TIMEOUT_CAP_SECONDS = 14 * 60
GATES_JOB_TIMEOUT_MARGIN = 60


GATES_JOB_PER_SLUG_TIMEOUT_RE = re.compile(
    r"^\$\{\{ matrix\.slug == '([a-z0-9-]+)' && ([0-9]+) \|\| ([0-9]+) \}\}$")
GATES_FETCH_SLUG_IF_RE = re.compile(r"^matrix\.slug == '([a-z0-9-]+)'$")


def gates_job_timeout_error(job) -> str | None:
    """None when ci.yml's gates job gives every shard exactly GATES_JOB_TIMEOUT_SECONDS for its GATES.
    One shard may add time, but only exactly the `timeout-minutes` of its evidence-receive step
    (id current-evidence, `if: matrix.slug == '<that slug>'`), which runs before `Run gates`: its
    gates keep the same ceiling (#11442)."""
    base = GATES_JOB_TIMEOUT_SECONDS // 60
    tmo = job.get("timeout-minutes")
    msg = f"GATES_JOB_TIMEOUT_SECONDS ({GATES_JOB_TIMEOUT_SECONDS}s) disagrees with ci.yml jobs.gates.timeout-minutes ({tmo})"
    if tmo == base:
        return None
    m = GATES_JOB_PER_SLUG_TIMEOUT_RE.fullmatch(tmo) if isinstance(tmo, str) else None
    fetch = [s for s in job.get("steps") or [] if s.get("id") == "current-evidence"]
    tmo_f = fetch[0].get("timeout-minutes") if len(fetch) == 1 else None
    cond = GATES_FETCH_SLUG_IF_RE.fullmatch(str(fetch[0].get("if", ""))) if len(fetch) == 1 else None
    # The extra time belongs to the ONE shard that runs the fetch: same slug, or it is a free budget.
    if not m or not cond or m.group(1) != cond.group(1) or int(m.group(3)) != base \
            or type(tmo_f) is not int or int(m.group(2)) != base + tmo_f:
        return msg + (f"; a per-slug value must name the slug in the current-evidence step's `if:` and be "
                      f"{base} + that step's timeout-minutes")
    return None


def budget_multiplier_exempt(gate) -> bool:
    return (gate.get("group") not in BUDGET_SCALED_GROUPS
            or bool(BUDGET_DENY_ID_RE.search(gate["id"])))


def parse_budget_multiplier(raw):
    """(multiplier, warning-or-None). Unset/empty is 1.0 silently; anything invalid is 1.0 + a warning."""
    if raw is None or str(raw).strip() == "":
        return 1.0, None
    try:
        m = float(str(raw).strip())
    except ValueError:
        m = None
    if m is None or m != m or not (BUDGET_MULTIPLIER_MIN <= m <= BUDGET_MULTIPLIER_MAX):
        return 1.0, (f"::warning::run-gates: {BUDGET_MULTIPLIER_ENV}=`{raw}` is not a number in "
                     f"[{BUDGET_MULTIPLIER_MIN}, {BUDGET_MULTIPLIER_MAX}]; using 1.0")
    return m, None


def apply_budget_multiplier(gates, m: float, default_timeout: int):
    """Scale budget_seconds and the hard timeout of every SAFE gate in place; return exempt ids.
    The scaled timeout is clamped to MAX_TIMEOUT and to the gates job's own limit minus a margin,
    and the budget is clamped to that timeout so the pairing load() enforces stays enforceable."""
    exempt = []
    cap = min(MAX_TIMEOUT, SCALED_GATE_TIMEOUT_CAP_SECONDS, GATES_JOB_TIMEOUT_SECONDS - GATES_JOB_TIMEOUT_MARGIN)
    for g in gates:
        if budget_multiplier_exempt(g):
            exempt.append(g["id"])
            continue
        if m == 1.0:
            continue
        base_tmo = g.get("timeout_seconds", default_timeout)
        tmo = max(base_tmo, min(cap, int(round(base_tmo * m))))  # never BELOW the declared value
        g["timeout_seconds"] = tmo
        if g.get("budget_seconds") is not None:
            g["budget_seconds"] = max(g["budget_seconds"], min(round(g["budget_seconds"] * m, 3), tmo))
    return exempt


# Variables the Actions runner sets and a laptop does not. A gate reading one of these BARE dies
# under `bash -euo pipefail` with `unbound variable`, which is the same failure the PR_DIFF_BASE
# guard below already exists to dress properly — see its comment: "refusing to run vacuously" says
# what went wrong, `unbound variable` does not. Measured 2026-09-12: 3 of 220 gates read one bare,
# and locally they produced a red that reads exactly like a finding. `security-checklist-money-path`
# walked GITHUB_REPOSITORY -> PR_NUMBER one crash at a time, and the 5 gates that looked like
# "pre-existing red on main" in a local `--all` were all this.
#
# A hand-kept list of EXTERNAL FACTS (what the runner provides), not of coverage: a name missing
# here leaves the old `unbound variable` crash, i.e. failing towards today's behaviour, never
# towards a gate that silently passes. PR_DIFF_BASE is deliberately absent — it has its own
# richer required/optional derivation below.
CI_ONLY_ENV = (
    "BASE_REF",
    "GH_TOKEN",
    "GITHUB_ACTOR",
    "GITHUB_BASE_REF",
    "GITHUB_EVENT_NAME",
    "GITHUB_EVENT_PATH",
    "GITHUB_HEAD_REF",
    "GITHUB_OUTPUT",
    "GITHUB_REF",
    "GITHUB_REPOSITORY",
    "GITHUB_RUN_ID",
    "GITHUB_SERVER_URL",
    "GITHUB_SHA",
    "GITHUB_TOKEN",
    "GITHUB_WORKSPACE",
    "PR_BODY",
    "PR_NUMBER",
    "PR_TITLE",
)


# ---------------------------------------------------------------------------
# Manifest
# ---------------------------------------------------------------------------
def unbuffer():
    """Line-buffer stdout/stderr, unconditionally.

    THE ISSUE THIS EXISTS FOR (#6068). Python block-buffers stdout when it is not a TTY,
    and this runner printed nothing until the very end. Measured 2026-08-21 on `--all`:
    the redirect file held **0 bytes for the whole 81-second run** and every byte appeared
    at exit. A `--group` shard finishes in seconds, so its window is invisible — which is
    exactly why all four reported observations were `--all` and none were per-shard.

    That silence is the failure. Anything that samples the output early, or kills the run
    (a harness timeout, a cancelled job, a closed session) and reports the WRAPPER's exit
    code, reads "exit 0, no output" — indistinguishable from "all gates passed". With line
    buffering a killed run leaves its partial verdicts behind, which is the difference
    between an unexplained silence and a truncated log naming the gate it died on.
    """
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(line_buffering=True)
        except (AttributeError, OSError):
            pass  # not a reconfigurable stream (a StringIO under the self-test); harmless


TEXT_GATE_ID = re.compile(r"^  - id:\s*\S", re.M)


def gate_count_by_text(root: pathlib.Path, path: str = MANIFEST) -> int:
    """Count gate entries by TEXT SCAN — deliberately not the YAML parser.

    The cross-count (#6068 suggestion 2, the convention `check_ruler_wiring()` and
    `check-audit-money-path-subscription.py` adopted): a reach figure derived twice by the
    same method is one figure. If PyYAML ever silently drops entries — a duplicate mapping
    key keeps only the LAST, the trap CLAUDE.md documents for application.yaml — the parse
    shrinks and nothing disagrees with it. A regex over the raw bytes cannot make that
    mistake, and a mismatch between the two is a hard failure rather than a smaller run.
    """
    f = root / path
    try:
        return len(TEXT_GATE_ID.findall(f.read_text()))
    except OSError:
        return -1


def strip_comments(body: str) -> str:
    """Drop whole-line shell comments. See the ${{ }} check in load() for why."""
    return "\n".join(l for l in body.split("\n") if not l.lstrip().startswith("#"))

def load(root: pathlib.Path, path: str = MANIFEST):
    f = root / path
    if not f.is_file():
        sys.stderr.write(f"::error::{path} not found — cannot run gates\n")
        sys.exit(2)
    doc = yaml.safe_load(f.read_text()) or {}
    gates = doc.get("gates") or []
    if not gates:
        # An empty manifest must never read as "everything passed". This is the exact
        # failure shape of a gate whose SCOPE is a hand-kept list: short list, green run,
        # no work done (pact-drift-check.yml, issue #2284).
        sys.stderr.write(f"::error::{path} declares no gates — refusing to report success\n")
        sys.exit(2)
    seen = set()
    for g in gates:
        for k in ("id", "name", "run"):
            if k not in g:
                sys.stderr.write(f"::error::gate {g.get('id', '<no id>')} is missing `{k}`\n")
                sys.exit(2)
        # A `run:` that is present but says nothing executes `bash -c ""` and exits 0 — a gate
        # that reports PASS having done no work, which is the exact failure this runner exists
        # to make impossible. Presence was checked; emptiness was not, and one gate in the
        # manifest was shipping that shape deliberately. Comments are stripped first for the
        # same reason as the ${{ }} check below: a run: block that is only prose is equally a
        # no-op, and this is the one place that can tell.
        if not strip_comments(str(g["run"])).strip():
            sys.stderr.write(
                f"::error::gate {g['id']}: `run:` is empty (or only comments). `bash -c \"\"` "
                f"exits 0, so this gate would report PASS without executing anything. Give it "
                f"a command, or delete the gate.\n"
            )
            sys.exit(2)
        if g["id"] in seen:
            sys.stderr.write(f"::error::duplicate gate id `{g['id']}`\n")
            sys.exit(2)
        seen.add(g["id"])
        g.setdefault("mode", "enforced")
        g.setdefault("when", "always")
        g.setdefault("group", "ungrouped")
        if g["mode"] not in VALID_MODES:
            sys.stderr.write(f"::error::gate {g['id']}: mode `{g['mode']}` not in {VALID_MODES}\n")
            sys.exit(2)
        if g["when"] not in VALID_WHEN:
            sys.stderr.write(f"::error::gate {g['id']}: when `{g['when']}` not in {VALID_WHEN}\n")
            sys.exit(2)
        budget = g.get("budget_seconds")
        if budget is not None:
            if isinstance(budget, bool) or not isinstance(budget, (int, float)) or budget <= 0:
                sys.stderr.write(
                    f"::error::gate {g['id']}: budget_seconds `{budget}` must be a positive "
                    f"number\n"
                )
                sys.exit(2)
        tmo = g.get("timeout_seconds")
        if tmo is not None and (isinstance(tmo, bool) or not isinstance(tmo, (int, float)) or tmo <= 0):
            sys.stderr.write(
                f"::error::gate {g['id']}: timeout_seconds `{tmo}` must be a positive number\n"
            )
            sys.exit(2)
        if tmo is not None and tmo > MAX_TIMEOUT:
            sys.stderr.write(
                f"::error::gate {g['id']}: timeout_seconds {tmo} exceeds the cap of {MAX_TIMEOUT}s "
                f"(a gate that needs longer belongs in its own shard or a faster self-test)\n"
            )
            sys.exit(2)
        eff_timeout = tmo if tmo is not None else DEFAULT_TIMEOUT
        if budget is not None and budget > eff_timeout:
            sys.stderr.write(
                f"::error::gate {g['id']}: budget_seconds {budget} exceeds the effective hard "
                f"timeout {eff_timeout}s ({'timeout_seconds' if tmo is not None else 'the runner default'}). "
                f"The kill lands first, so that budget is unenforceable. Raise `timeout_seconds` "
                f"above the budget, or lower the budget.\n"
            )
            sys.exit(2)
        # selftest_inputs. The one way this optimisation can HARM: a declared path that
        # matches nothing — a typo, or a file since renamed — makes the gate's self-test skip
        # on every pull request forever, and the skip is silent because "no declared input
        # changed" is the normal, expected message. So every declared path must exist in the
        # tree right now, and the check is here rather than at execution time because a
        # manifest that cannot be trusted must stop the run, not degrade it.
        inputs = g.get("selftest_inputs")
        if inputs is not None:
            if not g.get("selftest"):
                sys.stderr.write(
                    f"::error::gate {g['id']}: declares `selftest_inputs` but has no "
                    f"`selftest` to scope. Remove it, or add the falsification.\n"
                )
                sys.exit(2)
            if not isinstance(inputs, list) or not inputs or not all(
                isinstance(x, str) and x.strip() for x in inputs
            ):
                sys.stderr.write(
                    f"::error::gate {g['id']}: `selftest_inputs` must be a non-empty list of "
                    f"repo-relative paths.\n"
                )
                sys.exit(2)
            for decl in inputs:
                if decl in UNIVERSAL_SELFTEST_INPUTS:
                    sys.stderr.write(
                        f"::error::gate {g['id']}: `selftest_inputs` names `{decl}`, which is "
                        f"already universal — every gate's self-test re-runs when it changes. "
                        f"Listing it hides that fact from the next reader.\n"
                    )
                    sys.exit(2)
                if not (root / decl).exists():
                    sys.stderr.write(
                        f"::error::gate {g['id']}: `selftest_inputs` names `{decl}`, which does "
                        f"not exist. A path that matches nothing skips this gate's self-test on "
                        f"every pull request, silently and forever.\n"
                    )
                    sys.exit(2)

        floor = g.get("min_subjects")
        if floor is not None:
            if not isinstance(floor, int) or isinstance(floor, bool) or floor < 1:
                sys.stderr.write(
                    f"::error::gate {g['id']}: min_subjects `{floor}` must be a positive "
                    f"integer. A floor of 0 states nothing — every gate clears it, including "
                    f"one whose corpus has vanished, which is the case it exists for.\n"
                )
                sys.exit(2)
        exp = g.setdefault("selftest_expect", "pass")
        if exp not in VALID_EXPECT:
            sys.stderr.write(
                f"::error::gate {g['id']}: selftest_expect `{exp}` not in {VALID_EXPECT}\n"
            )
            sys.exit(2)
        if "selftest_expect" in g and not g.get("selftest") and exp != "pass":
            sys.stderr.write(
                f"::error::gate {g['id']}: selftest_expect is set but there is no selftest\n"
            )
            sys.exit(2)
        # A ${{ }} expression is a WORKFLOW construct. Nothing expands it here, so bash gets
        # the literal text and dies with "bad substitution" — noisy in CI but silent to a
        # reader, and the shape is easy to reintroduce by copying a step in from a workflow.
        # Export the value as an env var from the shard job instead.
        #
        # COMMENT LINES ARE STRIPPED FIRST, deliberately. On its first run this check flagged
        # the gate whose comment EXPLAINS why the expression was removed — the same shape
        # that made check-advisory-gate-registration.py flag itself (#2450). Code-about-code
        # has to be out of scope or a guard like this manufactures its own findings; the cost
        # is that a commented-out command carrying the bug is invisible, which is the right
        # trade for a file whose comments are most of its value.
        for key in ("run", "selftest"):
            if "${{" in strip_comments(str(g.get(key) or "")):
                sys.stderr.write(
                    f"::error::gate {g['id']}: `{key}` contains a ${{{{ }}}} workflow expression, "
                    f"which nothing expands outside a workflow. Export it as an env var from the "
                    f"shard job in ci.yml and read $NAME here.\n"
                )
                sys.exit(2)
        # $PR_DIFF_BASE handling. `needs_base` is DERIVED from the command and then checked
        # against the declaration, in both directions, so the two cannot drift.
        #
        #   required  the command reads $PR_DIFF_BASE bare. An empty base would diff against
        #             nothing and pass — a gate green about work it never did — so the runner
        #             fails instead of running it vacuously.
        #   optional  the command reads ${PR_DIFF_BASE:-}, i.e. it supplies its own default
        #             and is written to work without one.
        #   absent    the command does not read it at all.
        #
        # The distinction is not academic. `identifier-intent-guard` is `when: always` and
        # reads ${PR_DIFF_BASE:-}; conflating "reads it" with "requires it" made it fail every
        # push to main, where there is no PR and hence no base — the shard went red on main
        # within minutes of this landing. Hence also the `required` + `when: always`
        # contradiction check below: that combination can only ever fail on a push, so it is
        # rejected at load time rather than discovered on the default branch.
        run = g["run"]
        if "${PR_DIFF_BASE:-" in run:
            derived = "optional"
        elif "PR_DIFF_BASE" in run:
            derived = "required"
        else:
            derived = None
        declared = g.get("needs_base")
        if declared is True:
            declared = "required"
        elif declared is False:
            declared = None
        if declared not in (None, "required", "optional"):
            sys.stderr.write(
                f"::error::gate {g['id']}: needs_base `{g.get('needs_base')}` must be "
                f"`required`, `optional`, or absent\n"
            )
            sys.exit(2)
        if declared != derived:
            sys.stderr.write(
                f"::error::gate {g['id']}: needs_base declares `{declared}` but the command "
                f"is `{derived}` (bare $PR_DIFF_BASE = required, ${{PR_DIFF_BASE:-}} = "
                f"optional, absent = neither)\n"
            )
            sys.exit(2)
        g["needs_base"] = derived
        # Same treatment for the other runner-only variables, DERIVED the same way so there is
        # nothing to declare and nothing to drift: a bare `$NAME` is required, `${NAME:-}` supplies
        # its own default and is not. No `when` restriction — unlike PR_DIFF_BASE these are set on
        # push as well as on pull_request, so a required one is satisfiable under either event.
        g["needs_env"] = sorted(
            v for v in CI_ONLY_ENV
            if re.search(r"\$\{?" + v + r"\b", run) and not re.search(r"\$\{" + v + r":[-=]", run)
        )
        if derived == "required" and g["when"] != "pull_request":
            sys.stderr.write(
                f"::error::gate {g['id']}: needs_base `required` with when `{g['when']}` can "
                f"only fail on push to main, where there is no PR and no diff base. Either "
                f"set `when: pull_request`, or make the command tolerate an empty base with "
                f"${{PR_DIFF_BASE:-}} and declare `optional`.\n"
            )
            sys.exit(2)
    return gates


# ---------------------------------------------------------------------------
# Execution
# ---------------------------------------------------------------------------
class Result:
    def __init__(self, gate):
        self.gate = gate
        self.status = "pending"  # ok | failed | warned | skipped | unfalsified
        self.failure_kind = None  # one of FAILURE_KINDS when status is failed/warned/unfalsified
        self.output = ""
        self.seconds = 0.0
        # Split out separately (ADR-0255 Gate Tax follow-up, external review 2026-08-10):
        # `seconds` used to be self-test + run: combined, which made "how much does the
        # self-test itself cost" unanswerable from the JSON without re-deriving it from the
        # text log — measured live at 894s of gate CPU in one CI run with no way to say how
        # much of that was falsification overhead vs the check doing its actual job.
        self.selftest_seconds = 0.0
        # True when the self-test was deliberately not run for this pull request because
        # none of the gate's declared inputs changed. Distinct from `selftest_declared`
        # being false: the falsification EXISTS and simply did not need re-proving here.
        self.selftest_skipped = False
        # User+system CPU of the gate's process tree (self-test + run:), from wait4. With
        # `seconds` (wall) it decides a budget overrun: see the budget block in execute().
        self.cpu_seconds = 0.0
        # Wall time over budget while CPU was not: the runner was loaded, or the gate waited
        # on I/O. Reported (annotation + JSON), never a failure.
        self.wall_over_budget = False
        # The hard timeout this gate ran under (per-gate `timeout_seconds` or the runner's), and the
        # wall time of a traced self-test (tracer cost, kept out of headroom just as out of budget).
        self.timeout = None
        self.traced_wall = 0.0
        # Repo files the traced self-test read without declaring them in `selftest_inputs`
        # (selftest_input_trace.py), baselined ones included. None = not traced this run.
        self.selftest_undeclared_reads = None

    @property
    def id(self):
        return self.gate["id"]


def git_index_path(root: pathlib.Path):
    """Absolute path of this checkout's git index, or None outside a repo.

    Not `.git/index`: in a worktree `.git` is a FILE pointing elsewhere, and this runs in
    worktrees constantly. Ask git.
    """
    try:
        p = subprocess.run(
            ["git", "rev-parse", "--git-path", "index"],
            cwd=root, capture_output=True, text=True, timeout=30,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if p.returncode != 0:
        return None
    idx = pathlib.Path(p.stdout.strip())
    if not idx.is_absolute():
        idx = root / idx
    return idx if idx.is_file() else None


def _read_streams(*files) -> str:
    # Each stream decoded INDEPENDENTLY, with replacement: a gate (or a timeout cutting one
    # off mid-character) can emit bytes that are not UTF-8, and that must never turn a
    # verdict into a stack trace that takes the whole shard down.
    parts = []
    for f in files:
        f.seek(0)
        parts.append(f.read().decode("utf-8", "replace"))
    return "".join(parts)


def _run(cmd: str, cwd: pathlib.Path, extra_env: dict, timeout: int, index: pathlib.Path = None,
         trace_file: str = None):
    env = dict(os.environ)
    for k, v in (extra_env or {}).items():
        env[k] = str(v)
    # Each gate gets a PRIVATE copy of the git index. Two of them (gen-network-policies,
    # service-runbook-drift) run `git add --intent-to-add` so that a generated file which
    # was never committed shows up as drift rather than staying invisible as untracked
    # (#2064). Serially that was harmless; concurrently they race for .git/index.lock, and
    # the loser fails with an error about locking that has nothing to do with the gate.
    # A private index also stops any gate leaking staged state into another's `git diff` —
    # coupling the old sequential job had and nobody had reason to notice.
    scratch = None
    if index is not None:
        scratch = tempfile.NamedTemporaryFile(prefix="gate-index-", delete=False)
        scratch.close()
        shutil.copyfile(index, scratch.name)
        env["GIT_INDEX_FILE"] = scratch.name
    if trace_file:
        # A traced tree must not start a nested tracer: ptrace cannot attach twice, so an inner
        # run-gates in `require` mode would fail every gate as untraceable.
        env.pop(sit.TRACE_ENV, None)
    # Popen + os.wait4 rather than subprocess.run, for ONE reason: wait4 hands back the
    # rusage of the reaped child, which includes every descendant it waited for. That is the
    # gate's CPU time, measured per gate even though gates run concurrently in threads
    # (RUSAGE_CHILDREN is process-wide and would mix them). Output goes to temp files, not
    # pipes, so a chatty gate cannot block on a full pipe while nobody reads it.
    out_f = tempfile.TemporaryFile()
    err_f = tempfile.TemporaryFile()
    try:
        proc = subprocess.Popen(
            (sit.strace_argv(trace_file) if trace_file else [])
            + ["bash", "-euo", "pipefail", "-c", cmd],
            cwd=cwd, env=env, stdout=out_f, stderr=err_f, stdin=subprocess.DEVNULL,
            start_new_session=True,  # own process group, so a timeout kills the whole tree
        )
        deadline = time.monotonic() + timeout
        status = ru = None
        while True:
            pid, status, ru = os.wait4(proc.pid, os.WNOHANG)
            if pid:
                break
            if time.monotonic() >= deadline:
                # The HARD bound, independent of any budget: a hung gate is killed and fails.
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                _, status, ru = os.wait4(proc.pid, 0)
                proc.returncode = -9
                return 124, _read_streams(out_f, err_f) + f"\n[run-gates] TIMEOUT after {timeout}s\n", \
                    ru.ru_utime + ru.ru_stime
            time.sleep(0.02)
        proc.returncode = os.waitstatus_to_exitcode(status)
        rc = proc.returncode if proc.returncode >= 0 else 128 - proc.returncode
        return rc, _read_streams(out_f, err_f), ru.ru_utime + ru.ru_stime
    finally:
        out_f.close()
        err_f.close()
        if scratch is not None:
            try:
                os.unlink(scratch.name)
            except OSError:
                pass


def last_verdict(out: str):
    """The LAST `GATE_VERDICT=...` line of a gate's own output (comment stripped), or None."""
    found = None
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("GATE_VERDICT="):
            found = line.split("#")[0].strip()
    return found


def last_subject_count(out: str):
    """The LAST `SUBJECTS=<n>` line in a gate's output, or None.

    Last, not first: a checker that reports per-corpus counts should end with the one that
    decides, and a self-test fixture's count must never be mistaken for the real run's.
    """
    found = None
    for line in out.splitlines():
        line = line.strip()
        if line.startswith(SUBJECTS_PREFIX):
            value = line[len(SUBJECTS_PREFIX):].split("#")[0].strip()
            if value.isdigit():
                found = int(value)
            elif value == SUBJECTS_UNRESOLVED:
                found = SUBJECTS_UNRESOLVED
    return found


# Files whose content can change a self-test's verdict for EVERY gate, so a change to any of
# them re-falsifies the whole estate regardless of what a gate declares. gates.yaml carries the
# selftest command and its expected verdict; run-gates.py decides what a verdict MEANS; gatelib
# is imported by most checkers. Anything else is per-gate and must be declared.
UNIVERSAL_SELFTEST_INPUTS = (
    ".github/gates/gates.yaml",
    ".github/scripts/run-gates.py",
    ".github/scripts/gatelib.py",
    # Decides whether a traced self-test passes (undeclared-input findings + its baseline).
    ".github/scripts/selftest_input_trace.py",
    ".github/gates/selftest-undeclared-inputs.baseline",
)


def changed_paths(root: pathlib.Path, base: str):
    """Repo-relative paths this PR changed against the already-resolved merge-base.

    Returns None when the set cannot be established — no base, not a repo, git failed. None is
    NOT an empty set: an empty set means "this PR changed nothing here" and would let every
    self-test be skipped, so the caller must treat None as "run everything". That distinction is
    the whole safety property of this function (CLAUDE.md: a probe's silence is not evidence).
    """
    if not base:
        return None
    try:
        out = subprocess.run(
            ["git", "diff", "--name-only", base],
            cwd=root, capture_output=True, text=True, timeout=60,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if out.returncode != 0:
        return None
    return {line.strip() for line in out.stdout.splitlines() if line.strip()}


def selftest_is_needed(gate, changed):
    """(needed, reason). Whether this gate's self-test must run on THIS pull request.

    A self-test proves the gate's red path is reachable. That is a property of the gate's own
    code -- its checker, its fixture, its manifest entry -- and re-running it on a pull request
    that touched none of them re-proves an identical static fact. Measured 2026-09-02 over the
    ci_gate_runs warehouse: 266.1 of 889.1 gate-hours in 23 days were self-test, 193.4 h of it
    on the pull_request lane alone.

    What is NOT weakened, and why this is not a cache:
      * nothing is stored, trusted or replayed -- there is no recorded verdict anywhere, so
        there is nothing to poison or to go stale;
      * every push to main runs every self-test unconditionally (`changed` is None off a pull
        request), so a self-test broken by anything at all is caught on the merge commit that
        introduced it, not a day later;
      * any pull request touching a gate's declared inputs, the manifest, or the runner itself
        falsifies that gate before it is allowed to gate the change;
      * a gate that declares no `selftest_inputs` keeps today's behaviour exactly.
    """
    if not gate.get("selftest"):
        return False, ""
    inputs = gate.get("selftest_inputs")
    if not inputs:
        return True, ""
    if changed is None:
        return True, "the changed-file set could not be established"
    for path in changed:
        if path in UNIVERSAL_SELFTEST_INPUTS:
            return True, f"`{path}` changed (universal self-test input)"
        for decl in inputs:
            if path == decl or path.startswith(decl.rstrip("/") + "/"):
                return True, f"`{path}` changed (declared input `{decl}`)"
    return False, "no declared input changed on this pull request"


def _trace_mode() -> str:
    return os.environ.get(sit.TRACE_ENV, "").strip().lower()


def _selftest_trace_file(gate, is_pr: bool):
    """(trace_file or None, note). Tracing is opt-in via OB_SELFTEST_TRACE (CI sets `require`)."""
    mode = _trace_mode()
    # Every event, push to main included (#16895). This used to be pull-request-only, on the
    # argument that tracing costs ~2x the self-test time (estate: 420 s -> 919 s) and that the PR
    # introducing an undeclared read is where it gets caught. The second half is false: a
    # corpus-walking self-test starts reading a NEW file when an unrelated PR adds one (#16621
    # added e2e/mcp-harness/; three self-tests read it), and that PR need not touch the gate, so
    # its own run skips the self-test. main then stayed green while every later PR touching those
    # shards went red, and the merge train blamed them. Red on main at the commit that caused
    # the drift is the point. The cost is paid per shard, inside the 2x traced timeout already
    # granted below, and is excluded from the budget comparison (traced_cost) -- the same
    # envelope every PR touching run-gates.py already runs in, since that traces all self-tests.
    del is_pr  # kept in the signature: callers pass it, and the event no longer decides
    if mode not in ("1", "true", "require") or not gate.get("selftest_inputs"):
        return None, ""
    # A self-test that drives Gradle (a daemon plus forked JVMs) does not finish under `strace -f`
    # within the shard timeout: test-provenance-cache's ran >10 min traced and the shard was
    # cancelled at 15 min, twice. Such a gate opts out with `selftest_trace: false` and a reason;
    # its declaration is then reviewed by hand. The skip is printed, never silent.
    if gate.get("selftest_trace") is False:
        return None, (f"[run-gates] {gate['id']}: self-test NOT traced (selftest_trace: false); "
                      f"undeclared inputs are not checked for this gate.\n")
    ok, why = sit.strace_usable()
    if not ok:
        return None, (f"[run-gates] {sit.TRACE_ENV}={mode} but the self-test cannot be traced: "
                      f"{why}. Undeclared self-test inputs are NOT being checked on this run.\n")
    f = tempfile.NamedTemporaryFile(prefix="selftest-trace-", delete=False,
                                    dir=os.environ.get("RUNNER_TEMP") or None)
    f.close()
    return f.name, ""


def _trace_refused(gate, trace_file) -> bool:
    """`require` mode fails a self-test that could not be traced — but not one that opted out."""
    return trace_file is None and _trace_mode() == "require" and gate.get("selftest_trace") is not False


_BASELINE_CACHE = {}


def _judge_trace(gate, root: pathlib.Path, trace_file: str, r, buf) -> bool:
    """True when the self-test read a repo file it neither declares nor has baselined."""
    key = str(root)
    if key not in _BASELINE_CACHE:
        _BASELINE_CACHE[key] = sit.load_baseline(root)
    entries = _BASELINE_CACHE[key].get(gate["id"], [])
    new, based, stale = sit.analyse(trace_file, str(root), gate, entries)
    r.selftest_undeclared_reads = sorted(new + based)
    if stale:
        buf.append("\n[run-gates] notice: baselined undeclared self-test input(s) not read on this "
                   f"run (drop from {sit.BASELINE} if that holds on main): {', '.join(stale)}\n")
    if not new:
        return False
    buf.append(
        "\n[run-gates] this gate's self-test READ repo file(s) its `selftest_inputs` does not "
        "declare:\n" + "".join(f"    {p}\n" for p in new)
        + "A pull request changing one of them would SKIP this self-test, and the breakage would "
        "surface on main instead (2026-11-09: mermaid-parses and admin-ui's package-lock.json). "
        "Add them to `selftest_inputs` in gates.yaml (a directory prefix ending in `/` is fine).\n"
    )
    return True


def execute(gate, root: pathlib.Path, is_pr: bool, timeout: int, index=None, changed=None) -> Result:
    r = Result(gate)
    # A per-gate `timeout_seconds` wins over the runner-wide --timeout, up or down. The traced
    # multiplier below still applies on top of it.
    timeout = gate.get("timeout_seconds", timeout)
    r.timeout = timeout
    if gate["when"] == "pull_request" and not is_pr:
        r.status = "skipped"
        r.output = "skipped: pull_request-only gate, this is not a pull_request event\n"
        return r
    if gate.get("needs_base") == "required" and not os.environ.get("PR_DIFF_BASE"):
        # Fail loudly. Running the gate with an empty base would diff against nothing and
        # pass — a gate green about work it never did. `optional` gates fall through: they
        # supply their own default and are written to work without a base.
        r.status, r.failure_kind = "failed", "setup"
        r.output = "PR_DIFF_BASE is empty but this gate requires it — refusing to run vacuously\n"
        return r
    missing_env = [v for v in gate.get("needs_env", ()) if not os.environ.get(v)]
    if missing_env:
        # Say which variable and that the runner provides it. Without this the gate dies on
        # `unbound variable` — same red, but it names a shell symptom instead of the cause, and
        # reads like a finding to anyone running the manifest locally.
        r.status, r.failure_kind = "failed", "setup"
        r.output = (
            f"{', '.join(missing_env)} {'is' if len(missing_env) == 1 else 'are'} empty but this "
            f"gate requires {'it' if len(missing_env) == 1 else 'them'} — refusing to run "
            f"vacuously. The Actions runner sets {'this' if len(missing_env) == 1 else 'these'}; "
            f"locally, export {'it' if len(missing_env) == 1 else 'them'} to run this gate.\n"
        )
        return r

    t0 = time.monotonic()
    buf = []
    undeclared_fail = False
    traced_cost = (0.0, 0.0)  # (wall, cpu) of a TRACED self-test, excluded from the budget

    selftest = gate.get("selftest")
    needed, why = selftest_is_needed(gate, changed)
    if selftest and not needed:
        # Skipped, and SAID SO in the gate's own output — a falsification that silently did not
        # happen would be indistinguishable from one that passed, which is the failure mode this
        # whole runner exists to prevent.
        r.selftest_skipped = True
        buf.append(
            f"--- self-test SKIPPED on this pull request: {why} ---\n"
            "[run-gates] the gate below still runs. Its self-test runs unconditionally on every\n"
            "push to main, and on any pull request touching its declared `selftest_inputs`,\n"
            "gates.yaml, run-gates.py or gatelib.py.\n"
        )
        selftest = None
    if selftest:
        want_pass = gate.get("selftest_expect", "pass") == "pass"
        st0 = time.monotonic()
        trace_file, trace_note = _selftest_trace_file(gate, is_pr)
        if trace_note:
            buf.append(trace_note)
            if _trace_refused(gate, trace_file):
                r.status, r.failure_kind = "failed", "setup"
                r.output = "".join(buf)
                return r
        try:
            # A traced self-test gets twice the hard timeout: ptrace roughly doubles a fork-heavy
            # self-test (merge-train-declaration: 176 s untraced, 351 s traced, against 420 s).
            rc, out, cpu = _run(selftest, root, gate.get("env"), timeout * 2 if trace_file else timeout,
                                index, trace_file)
            r.cpu_seconds += cpu
            r.selftest_seconds = time.monotonic() - st0
            if trace_file:
                # strace is now the reaped process, so its own CPU and the ptrace stops land in
                # this figure. Kept out of the budget comparison below: the budget measures the
                # gate's work, not the tracer's (a traced run must not redden main on budget).
                traced_cost = (r.selftest_seconds, cpu)
                r.traced_wall = r.selftest_seconds
            buf.append(f"--- self-test (must {'PASS' if want_pass else 'FAIL'}) ---\n" + out)
            if trace_file and rc != 124 and (rc == 0) == want_pass:
                found = _judge_trace(gate, root, trace_file, r, buf)
                # Fails on every event, push to main included (#16895): a scanning self-test's
                # corpus grows with no one touching the gate, and main must go red at the commit
                # that grew it, not leave the red to whichever PR next runs the self-test.
                undeclared_fail = found
        finally:
            if trace_file:
                try:
                    os.unlink(trace_file)
                except OSError:
                    pass
        if rc == 124:
            # KILLED by the timeout: the self-test never completed, so it says nothing either way.
            # Without this, a `selftest_expect: fail` gate read the kill's non-zero exit as "the
            # known-positive was rejected" and counted as falsified, and a tiny per-gate
            # timeout_seconds made a broken self-test look healthy.
            r.status, r.failure_kind = "unfalsified", "timeout"
            buf.append(
                "\n[run-gates] the self-test was KILLED by the timeout before it finished, so it "
                "proves nothing about this gate, whichever way it was expected to exit: unfalsified.\n"
            )
            r.output = "".join(buf)
            r.seconds = time.monotonic() - t0
            return r
        if (rc == 0) != want_pass:
            r.status, r.failure_kind = "unfalsified", "unfalsified"
            buf.append(
                "\n[run-gates] the self-test "
                + (
                    "FAILED. It drives this gate against a fixture the gate must flag and "
                    "asserts the gate went red, so a failure means the gate no longer "
                    "catches what it was written to catch"
                    if want_pass
                    else "PASSED. It IS a known-positive — input this gate must reject — so "
                    "a zero exit means the gate did not reject it"
                )
                + ". Either way the gate's failure path is not reachable: it is unfalsified "
                "and its green means nothing.\n"
            )
            r.output = "".join(buf)
            r.seconds = time.monotonic() - t0
            return r

    rc, out, cpu = _run(gate["run"], root, gate.get("env"), timeout, index)
    r.cpu_seconds += cpu
    buf.append("--- gate ---\n" + out)
    # NOT EVALUATED is only ever a non-zero exit: a gate that could not read its subject must never
    # read as PASS (#13400), and it must not be mistaken for a finding either.
    not_evaluated = rc != 0 and rc != 124 and last_verdict(out) == NOT_EVALUATED_LINE

    # The subject floor. A gate that examined nothing passes everything, and its output says
    # so out loud — `0 .kt files checked`, `0 @RolesAllowed site(s) checked` — while exiting 0.
    # Measured 2026-08-09 by deleting the corpus: nine kotlin gates and ten gitops gates stayed
    # green with their subject gone (#4339). Where the manifest declares `min_subjects:`, the
    # gate must print how many things it looked at, and clear the floor.
    floor = gate.get("min_subjects")
    if floor is not None and rc == 0:
        found = last_subject_count(out)
        if found == SUBJECTS_UNRESOLVED:
            # THIRD STATE. The gate says it could not read its corpus at all (a rate-limited
            # or unreachable API), so the floor has nothing to hold: 0 subjects here means
            # "not measured", not "corpus collapsed". Enforcing it would turn every transient
            # outage into a red PR — exactly what gatelib.subjects_unresolved exists to stop.
            buf.append(
                "\n[run-gates] this gate reported its corpus UNRESOLVED; min_subjects "
                f"({floor}) not applied to this run. Not a pass and not a failure.\n"
            )
        elif found is None:
            rc = 1
            buf.append(
                f"\n[run-gates] this gate declares min_subjects: {floor} but printed no "
                f"`{SUBJECTS_PREFIX}<n>` line. The floor cannot be checked, so the gate's green "
                f"means nothing — call gatelib.subjects(n) (python) or echo the line (shell).\n"
            )
        elif found < floor:
            rc = 1
            buf.append(
                f"\n[run-gates] this gate examined {found} subject(s), below its declared "
                f"floor of {floor}. Either its corpus moved (a renamed directory, a changed "
                f"glob, a moved source root) and the gate is now a no-op, or the fleet really "
                f"did shrink and the floor in gates.yaml needs a deliberate edit.\n"
            )

    r.seconds = time.monotonic() - t0
    if undeclared_fail and rc == 0:
        rc = 1

    # Budget. Nothing here ever went red for being slow, and that is how `ci.yml`'s required
    # check went from a 0.7 min median to 2.4 min in four weeks — each gate cheap, the total
    # unbounded, and no single change big enough to argue with (ADR-0255).
    #
    # The budget FAILS only when BOTH wall time and CPU time exceed it. Wall time alone measures
    # the shared 20-slot hosted pool, not the gate: measured 2026-11-02/03, service-ci-explicit-jobs
    # went red at 10.0-10.4s against 10s, merge-train-declaration at 134.8s/182.5s against
    # 120/180s (77-109s on main), and msg-channel-image-parity at 172.9s ON MAIN — which turned
    # main red and stalled the whole strict merge-train lane on a timing artifact. Contention
    # stretches wall time and leaves CPU time nearly untouched; a genuine regression (more work)
    # raises both. CPU alone is not the test either: a gate fanning out to parallel workers can
    # burn more CPU than wall, so a min() of the two is the measure that is inflated by neither
    # load nor parallelism.
    #
    # Wall over budget with CPU under it is REPORTED — a ::warning annotation and
    # `wall_over_budget` in --json — not failed. That includes a regression that only waits
    # (a new network call): such a gate is still bounded by the per-gate hard --timeout, which
    # kills it and FAILS regardless of any budget, so a hang cannot pass.
    #
    # ENFORCED ONLY UNDER CI. A developer laptop running eight gates across four cores is not a
    # measurement; off the runner the overrun is printed and nothing fails.
    budget = gate.get("budget_seconds")
    content_rc = rc
    over_budget = False
    if not_evaluated:
        # Already red and already explained; a slow, unreadable subject is the same event, so it is
        # not ALSO reported as a budget regression (a gate that could not read anything has no
        # timing worth profiling).
        buf.append("\n[run-gates] this gate is NOT EVALUATED on this run: it could not read its "
                   "subject. Not a pass and not a finding — re-run the job.\n")
    elif budget is not None and content_rc != 124 and r.seconds - traced_cost[0] > budget:
        on_ci = os.environ.get("CI") == "true"
        if r.cpu_seconds - traced_cost[1] > budget:
            buf.append(
                f"\n[run-gates] this gate took {r.seconds:.1f}s wall and {r.cpu_seconds:.1f}s CPU "
                f"against a budget of {budget}s. CPU over budget is work, not runner load — "
                f"profile it, or raise the number in gates.yaml deliberately.\n"
            )
            if on_ci:
                over_budget = content_rc == 0
                rc = rc or 1
            else:
                buf.append("[run-gates] not on CI (CI != true), so the overrun does not fail.\n")
        else:
            r.wall_over_budget = True
            buf.append(
                f"\n[run-gates] wall time {r.seconds:.1f}s exceeded the budget of {budget}s but CPU "
                f"time was {r.cpu_seconds:.1f}s: the runner was loaded or the gate waited on I/O. "
                f"Reported, not failed (the hard --timeout still bounds a hang).\n"
            )

    r.output = "".join(buf)
    if rc != 0:
        r.failure_kind = ("not_evaluated" if not_evaluated else "budget" if over_budget
                          else "timeout" if content_rc == 124 else "content")
    if rc == 0:
        r.status = "ok"
    elif gate["mode"] == "advisory":
        r.status = "warned"
    else:
        r.status = "failed"
    return r


ICON = {
    "ok": "PASS",
    "warned": "WARN",
    "failed": "FAIL",
    "skipped": "SKIP",
    "unfalsified": "UNFALSIFIED",
}


# A shard whose ONLY failures are NOT EVALUATED gates found nothing: every red row means "could
# not read its subject" (an exhausted installation API quota, an unreachable endpoint), not "found
# a defect". Measured 2026-11-10..12: `pdp-flag-rollout-complete` and `ruleset-bypass-actors` went
# red that way in every quota burst, and the job summary read exactly like a real finding. This
# line (stdout) plus the job-summary block make the two distinguishable, and
# `spot-kill-retry.sh` keys its quota-reset re-run on the verdict roster this report prints.
ONLY_NOT_EVALUATED_LINE = "GATES_RUN_VERDICT=NOT_EVALUATED_ONLY"


def only_not_evaluated(failed) -> bool:
    return bool(failed) and all(
        r.status == "failed" and r.failure_kind == "not_evaluated" for r in failed
    )


def load_measurements(root=None):
    """gate id -> main p95 seconds, from the derived snapshot. Missing or unreadable is NOT an
    error: the p95 trigger is advisory, and this run's own timing still applies."""
    f = (pathlib.Path(root) if root else pathlib.Path(__file__).resolve().parents[2]) / MEASUREMENTS
    try:
        gates = json.loads(f.read_text()).get("gates", {})
        return {k: v["p95_seconds"] for k, v in gates.items()
                if isinstance(v.get("p95_seconds"), (int, float))}
    except (OSError, ValueError, AttributeError, TypeError):
        return {}


def dispatch_order(selected, measurements, jobs):
    """Prioritize expensive gates without changing the report's manifest order."""
    if jobs <= 1:
        return selected

    def predicted_seconds(gate):
        measured = measurements.get(gate["id"])
        if type(measured) in (int, float) and 0 < measured < float("inf"):
            return measured
        return (gate.get("budget_seconds") or 0) / 1.5

    return sorted(selected, key=predicted_seconds, reverse=True)


def headroom_findings(r, p95=None):
    """Reasons a passing gate is within HEADROOM_WARN of its budget or hard timeout, as text.
    Advisory only: callers print a ::warning::, never a failure. A gate that already failed, was
    skipped, or already carries the wall-over-budget warning is not repeated here."""
    if r.status != "ok" or r.wall_over_budget:
        return []
    budget = r.gate.get("budget_seconds")
    out = []
    for label, val in (("this run", r.seconds - r.traced_wall),
                       ("main p95", p95 if r.seconds > 0 else None)):
        if val is None:
            continue
        for what, cap in (("budget", budget), ("timeout", r.timeout)):
            if cap and val >= HEADROOM_WARN * cap:
                out.append(f"{label} {val:.1f}s = {100 * val / cap:.0f}% of {what} {cap}s")
    return out


def report(results, jobs, summary_path=None, measured=None):
    # ZERO GATES IS NOT A PASS (#6068). Without this, report([]) printed "0 gates" and
    # returned 0 — the one line in this file that could answer "everything is fine" about
    # a run that evaluated nothing. Every other vacuity guard here (empty manifest, empty
    # run:, unknown group, missing subject floor) exists to prevent exactly that shape;
    # the function that computes the exit code did not have one.
    if not results:
        sys.stderr.write(
            "::error::run-gates: ZERO gates ran, so there is nothing to report success "
            "about. A run that evaluated nothing is not a pass — exiting 2. If a shard is "
            "genuinely meant to be empty, delete it from the matrix rather than letting it "
            "report green.\n"
        )
        return 2

    # Print each gate's output inside its own collapsible group, in manifest order — the
    # concurrent completion order is not reproducible and makes logs hard to diff.
    failed, warned = [], []
    for r in results:
        icon = ICON[r.status]
        print(f"::group::{icon} [{r.gate['group']}] {r.gate['name']}  ({r.seconds:.1f}s)")
        print(r.output.rstrip() or "(no output)")
        print("::endgroup::")
        if r.status in ("failed", "unfalsified"):
            failed.append(r)
        elif r.status == "warned":
            warned.append(r)

    print()
    print(f"{'=' * 78}")
    counts = {k: sum(1 for r in results if r.status == k) for k in ICON}
    total = sum(r.seconds for r in results)
    wall = max((r.seconds for r in results), default=0.0)
    print(
        f"{len(results)} gates  "
        + "  ".join(f"{ICON[k]}={counts[k]}" for k in ICON if counts[k])
        + f"   cpu={total:.1f}s  slowest={wall:.1f}s  jobs={jobs}"
    )
    # The per-gate roster, printed UNCONDITIONALLY — on the pass path as much as the fail
    # path (#6068). The ::group:: blocks above are collapsed by default in the CI UI and
    # absent entirely from a truncated log, so on a green run the only surviving evidence
    # used to be a single count line. A caller has to be able to see WHICH gates ran, not
    # just how many, without expanding anything.
    print(f"--- verdicts ({len(results)} gates) ---")
    for r in results:
        print(f"  {ICON[r.status]:12s} {r.gate['id']:{max(len(x.gate['id']) for x in results)}s}"
              f"  {r.seconds:6.1f}s  [{r.gate.get('group')}]"
              + (f"  ({r.failure_kind.replace('_', ' ')})" if r.failure_kind in ("budget", "not_evaluated") else ""))

    for r in results:
        if r.wall_over_budget:
            print(f"::warning title={r.gate['id']}::wall {r.seconds:.1f}s over budget "
                  f"{r.gate.get('budget_seconds')}s, CPU {r.cpu_seconds:.1f}s under it — runner load, not failed")
    measured = load_measurements() if measured is None else measured
    for r in results:
        found = headroom_findings(r, measured.get(r.gate["id"]))
        if found:
            print(f"::warning title={r.gate['id']}::headroom, grow before it reddens main: "
                  f"{'; '.join(found)} (budget {r.gate.get('budget_seconds')}s, "
                  f"timeout {r.timeout}s). Warning only, not failed")
    for r in warned:
        print(f"::warning title={r.gate['id']}::advisory gate failed: {r.gate['name']}")
    for r in failed:
        why = "self-test verdict wrong — gate is unfalsified" if r.status == "unfalsified" else "gate failed"
        print(f"::error title={r.gate['id']}::{why}: {r.gate['name']}")
    if only_not_evaluated(failed):
        ids = ", ".join(r.gate["id"] for r in failed)
        print(ONLY_NOT_EVALUATED_LINE)
        print(f"::notice title=gates NOT EVALUATED, no finding::{len(failed)} gate(s) could not "
              f"read their subject ({ids}); none reported a finding. Usually the installation "
              "API quota; the auto-retry re-runs this after the quota resets.")
        if summary_path:
            try:
                with open(summary_path, "a", encoding="utf-8") as fh:
                    fh.write(
                        "\n### Gates NOT EVALUATED, no finding\n\n"
                        f"Every failing gate in this shard ({ids}) is NOT EVALUATED: it could not "
                        "read its subject (usually an exhausted GitHub API quota). No gate "
                        "reported a finding. Re-run once the quota has reset; "
                        "`auto-retry-cancelled.yml` does that automatically for attempt 1.\n"
                    )
            except OSError as exc:
                sys.stderr.write(f"::warning::run-gates: could not write the job summary: {exc}\n")
    return 1 if failed else 0


def json_records(results) -> list[dict]:
    """One record per gate, for ADR-0255's Tier 1 snapshot.

    Deliberately NOT the same shape as the text report: a machine reader needs a stable,
    typed field per property (`subjects` as an int or null, never embedded in prose it would
    have to re-parse), which is the whole reason this exists instead of a collector re-reading
    the printed log — CLAUDE.md documents at length why parsing a job's own log back out is
    fragile (the log contains the step's own `run:` script text; several real false positives
    and negatives came from exactly that). This is the structured alternative: one artifact,
    typed, no parsing risk.
    """
    out = []
    for r in results:
        g = r.gate
        out.append({
            "id": g["id"],
            "group": g.get("group"),
            "mode": g.get("mode", "enforced"),
            "status": r.status,
            # Why a non-ok gate is not ok (FAILURE_KINDS), None when ok/skipped. Read by
            # merge-train.py settle: a carrier red only for "budget"/"not_evaluated" is
            # inconclusive, not a culprit (#13400, ADR-0343).
            "failure_kind": r.failure_kind,
            "seconds": round(r.seconds, 3),
            # Purely additive: `seconds` keeps meaning "total time this gate cost" (self-test +
            # run:, unchanged), so nothing already reading it — the admin-ui collector, the
            # ClickHouse schema, the Grafana dashboard — has its meaning silently redefined.
            # A consumer that wants "how much was the check itself, minus falsification
            # overhead" computes seconds - selftest_seconds; 0.0 when there is no selftest.
            "selftest_seconds": round(r.selftest_seconds, 3),
            "subjects": last_subject_count(r.output),
            "selftest_declared": bool(g.get("selftest")),
            # A gate whose selftest is declared but came back "unfalsified" did not reach its
            # own run: at all (see execute()) — status alone already encodes this, repeated
            # here as an explicit boolean so a consumer never has to know that convention.
            "selftest_passed": (
                None if not g.get("selftest") or r.selftest_skipped
                else r.status != "unfalsified"
            ),
            # None means "not re-proved on this pull request because no declared input
            # changed", NOT "passed" and NOT "absent". A consumer counting falsifications must
            # keep the three apart or the estate's coverage reads higher than it is.
            "selftest_skipped": r.selftest_skipped,
            "budget_seconds": g.get("budget_seconds"),
            # CPU time of the gate's process tree, and whether wall alone overran the budget
            # (a load artifact, warned not failed). Additive fields.
            "cpu_seconds": round(r.cpu_seconds, 3),
            "wall_over_budget": r.wall_over_budget,
            "min_subjects": g.get("min_subjects"),
            # Additive. Repo files the traced self-test read but did not declare (baselined
            # ones included); null when this run did not trace it.
            "selftest_undeclared_reads": r.selftest_undeclared_reads,
        })
    return out


def select(gates, args):
    sel = gates
    if args.group:
        sel = [g for g in sel if g.get("group") in args.group]
        known = {g.get("group") for g in gates}
        for want in args.group:
            if want not in known:
                sys.stderr.write(
                    f"::error::no gate declares group `{want}` — the shard would run "
                    f"nothing and report success. Known groups: {sorted(known)}\n"
                )
                sys.exit(2)
    if args.only:
        sel = [g for g in sel if g["id"] in args.only]
        got = {g["id"] for g in sel}
        for want in args.only:
            if want not in got:
                sys.stderr.write(f"::error::no gate with id `{want}`\n")
                sys.exit(2)
    return sel


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", default=".")
    ap.add_argument("--manifest", default=MANIFEST)
    ap.add_argument("--group", action="append", help="run only this shard (repeatable)")
    ap.add_argument("--only", action="append", help="run only this gate id (repeatable)")
    ap.add_argument("--all", action="store_true", help="run every gate")
    ap.add_argument("--list", action="store_true", help="print the manifest and exit")
    ap.add_argument("--jobs", type=int, default=0, help="concurrency (default: cpu count)")
    ap.add_argument("--dispatch-measured-first", action="store_true",
                    help="experimental task submission order; does not change the report")
    ap.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT,
                    help="per-gate seconds (a gate's own `timeout_seconds` overrides it)")
    ap.add_argument("--json", metavar="PATH", help="write a structured per-gate JSON summary "
                     "(ADR-0255) alongside the normal text report; does not change the exit "
                     "code or the text output")
    ap.add_argument("--self-test", action="store_true", help="falsify the runner itself")
    args = ap.parse_args(argv)
    unbuffer()

    if args.self_test:
        return self_test()

    root = pathlib.Path(args.root).resolve()
    gates = load(root, args.manifest)

    # Cross-count the manifest's reach by a SECOND method before running anything (#6068).
    # A YAML parse that silently lost entries yields a smaller, entirely green run, and no
    # figure derived from that same parse can disagree with it.
    by_text = gate_count_by_text(root, args.manifest)
    if by_text != len(gates):
        sys.stderr.write(
            f"::error::run-gates: gate count disagrees by method — YAML parse says "
            f"{len(gates)}, a text scan of {args.manifest} says {by_text}. One of them is "
            f"losing gates (a duplicate mapping key keeps only the last), so the run would "
            f"cover less than the manifest declares. Refusing to run.\n"
        )
        return 2

    if args.list:
        w = max(len(g["id"]) for g in gates)
        for g in gates:
            st = "selftest" if g.get("selftest") else "--------"
            print(f"{g.get('group','?'):12s} {g['id']:{w}s}  {g['mode']:8s} {g['when']:12s} {st}")
        print(f"\n{len(gates)} gates, {len(set(g.get('group') for g in gates))} groups, "
              f"{sum(1 for g in gates if g.get('selftest'))} with a self-test")
        return 0

    if not (args.group or args.only or args.all):
        ap.error("pick one of --group / --only / --all / --list")

    sel = select(gates, args)
    if not sel:
        sys.stderr.write("::error::selection matched no gates — refusing to report success\n")
        return 2

    jobs = args.jobs or min(8, (os.cpu_count() or 2))
    submissions = dispatch_order(sel, load_measurements(root), jobs) if args.dispatch_measured_first else sel
    if submissions is not sel:
        print("[run-gates] measured-first submission: " +
              ", ".join(gate["id"] for gate in submissions[:jobs]))

    mult, mult_warn = parse_budget_multiplier(os.environ.get(BUDGET_MULTIPLIER_ENV))
    if mult_warn:
        print(mult_warn)
    exempt_seen = apply_budget_multiplier(sel, mult, args.timeout)
    mult_line = (f"[run-gates] effective {BUDGET_MULTIPLIER_ENV}={mult:g} (ADR-0389); "
                 f"{len(exempt_seen)} of {len(sel)} selected gates exempt (security/money-path/policy)")
    print(mult_line)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        try:
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as fh:
                fh.write(f"\n{mult_line.replace('[run-gates] ', '')}\n")
        except OSError as exc:
            sys.stderr.write(f"::warning::run-gates: could not write the job summary: {exc}\n")

    is_pr = os.environ.get("GITHUB_EVENT_NAME", "pull_request") == "pull_request"
    print(f"[run-gates] {len(sel)} gates, {jobs} concurrent, event="
          f"{os.environ.get('GITHUB_EVENT_NAME', '(local)')}")

    # Resolved ONCE for the whole invocation: 40-odd gates in a shard would otherwise each
    # shell out to git for the identical answer. `None` off a pull request (and whenever the
    # set cannot be established) means every self-test runs — see selftest_is_needed().
    changed = changed_paths(root, os.environ.get("PR_DIFF_BASE", "")) if is_pr else None
    if changed is not None:
        print(f"[run-gates] pull request changed {len(changed)} paths; self-tests whose declared "
              f"inputs are untouched will be skipped")

    index = git_index_path(root)
    # One YAML parse cache for the whole invocation. The gates are separate processes over one
    # corpus — the 20 single-script python gates in the `gitops` shard cost 231s apart and 8.7s
    # with the parse shared, same verdicts — so gatelib.py writes each parsed document here,
    # keyed by content sha, and every later gate reads it back instead of re-decoding. Scoped
    # to this directory and removed below: nothing survives into the next run, so a gate can
    # never read a parse from a tree that has since changed.
    cache = tempfile.mkdtemp(prefix="gate-parse-cache-", dir=os.environ.get("RUNNER_TEMP") or None)
    os.environ[PARSE_CACHE_ENV] = cache
    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=jobs) as ex:
            futs = {ex.submit(execute, g, root, is_pr, args.timeout, index, changed): g["id"] for g in submissions}
            done = {}
            # Emit a line PER GATE as it finishes, rather than nothing until the end
            # (#6068). Combined with unbuffer() this is what makes a run that is killed
            # part-way leave evidence of how far it got, instead of an empty file.
            for f in concurrent.futures.as_completed(futs):
                r = f.result()
                done[futs[f]] = r
                print(f"[run-gates] {len(done):3d}/{len(sel)} {ICON[r.status]:12s} "
                      f"{r.gate['id']} ({r.seconds:.1f}s)")
    finally:
        os.environ.pop(PARSE_CACHE_ENV, None)
        shutil.rmtree(cache, ignore_errors=True)

    # Everything that was submitted must come back. A missing id here would silently
    # shrink `results` (and with it every count printed below) rather than fail.
    missing = [g["id"] for g in sel if g["id"] not in done]
    if missing or len(done) != len(sel):
        sys.stderr.write(
            f"::error::run-gates: {len(sel)} gates were submitted but {len(done)} came "
            f"back{' (missing: ' + ', '.join(missing) + ')' if missing else ''}. The run "
            f"is incomplete, so its verdict is not evidence. Refusing to report it.\n"
        )
        return 2
    results = [done[g["id"]] for g in sel]
    if args.json:
        # Written BEFORE report()'s exit code is returned, so a shard that goes on to fail
        # still leaves its JSON behind for the artifact-upload step — an observability
        # snapshot that only appears on a green run would be useless for the one case anyone
        # actually wants to look at it.
        try:
            pathlib.Path(args.json).write_text(json.dumps(json_records(results), indent=2))
        except OSError as exc:
            sys.stderr.write(f"::warning::run-gates: could not write --json {args.json}: {exc}\n")
    return report(results, jobs, os.environ.get("GITHUB_STEP_SUMMARY"))


# ---------------------------------------------------------------------------
# The runner's own falsification. Every branch that is supposed to fail the shard is fed
# an input that must trigger it — and every branch that is supposed to PASS is fed one too,
# because a runner that fails everything would satisfy the negative cases alone.
# ---------------------------------------------------------------------------
SELF_TEST_MANIFEST = """
gates:
  - id: passing
    name: "a gate that passes"
    group: t
    run: "true"
  - id: failing
    name: "an enforced gate that fails"
    group: t
    run: "echo boom; exit 1"
  - id: advisory-failing
    name: "an advisory gate that fails"
    group: t
    mode: advisory
    run: "echo meh; exit 1"
  - id: harness-ok
    name: "a gate whose --self-test harness passes (the default convention)"
    group: t
    selftest: "true"
    run: "true"
  - id: harness-broken
    name: "a gate whose --self-test harness fails"
    group: t
    selftest: "exit 1"
    run: "true"
  - id: known-positive-rejected
    name: "a gate that correctly rejects its known-positive"
    group: t
    selftest: "exit 1"
    selftest_expect: fail
    run: "true"
  - id: known-positive-accepted
    name: "a gate that wrongly accepts its known-positive"
    group: t
    selftest: "true"
    selftest_expect: fail
    run: "true"
  - id: pr-only
    name: "a pull_request-only gate"
    group: t
    when: pull_request
    run: "exit 1"
  - id: floor-met
    name: "a gate that clears its subject floor"
    group: t
    min_subjects: 3
    run: "echo SUBJECTS=3"
  - id: floor-missed
    name: "a gate whose corpus vanished"
    group: t
    min_subjects: 3
    run: "echo checked nothing; echo SUBJECTS=0"
  - id: floor-unresolved
    name: "a gate whose corpus could not be READ is not held to its floor"
    group: t
    min_subjects: 3
    run: "echo 'SUBJECTS=UNRESOLVED  # rate limited'"
  - id: floor-unreported
    name: "a gate that declares a floor and never prints a count"
    group: t
    min_subjects: 1
    run: "echo all good"
  - id: floor-last-wins
    name: "the LAST count decides, so a self-test fixture cannot stand in for the real run"
    group: t
    min_subjects: 5
    run: "echo 'SUBJECTS=1  # a self-test fixture'; echo SUBJECTS=9"
  - id: over-budget
    name: "a gate whose CPU (and wall) time exceed its budget: real work, FAILS"
    group: t
    budget_seconds: 0.2
    timeout_seconds: 60  # not the 2 s self-test --timeout: a starved runner stretches wall time, never CPU time
    run: "python3 -c 'import time; t=time.process_time(); any(time.process_time()-t>0.6 for _ in iter(int, 1))'"
  - id: wall-over-budget
    name: "a gate long in wall time but idle on CPU (a loaded runner): reported, PASSES"
    group: t
    budget_seconds: 0.2
    timeout_seconds: 60  # not the 2 s self-test --timeout: a starved runner stretches wall time, never CPU time
    run: "sleep 0.6"
  - id: not-evaluated
    name: "a gate that could not read its subject (#13400): red, never PASS, never a budget overrun"
    group: t
    budget_seconds: 0.2
    timeout_seconds: 60  # not the 2 s self-test --timeout: a starved runner stretches wall time, never CPU time
    run: "sleep 0.5; echo 'GATE_VERDICT=NOT_EVALUATED  # API timed out'; exit 1"
  - id: not-evaluated-exit-zero
    name: "the NOT EVALUATED line never turns a zero exit into anything but its own verdict"
    group: t
    run: "echo 'GATE_VERDICT=NOT_EVALUATED  # stale fixture line'; true"
  - id: over-budget-and-finding
    name: "a gate that found something AND was slow is a finding, not a budget overrun"
    group: t
    budget_seconds: 0.2
    timeout_seconds: 60  # not the 2 s self-test --timeout: a starved runner stretches wall time, never CPU time
    run: "python3 -c 'import time; t=time.process_time(); any(time.process_time()-t>0.6 for _ in iter(int, 1))'; exit 1"
  - id: within-budget
    name: "a gate inside its budget"
    group: t
    budget_seconds: 30
    run: "true"
  - id: timeout-override-raises
    name: "a per-gate timeout_seconds ABOVE the runner timeout is honoured: 3 s of work passes under --timeout 2"
    group: t
    timeout_seconds: 6
    run: "sleep 3"
  - id: timeout-override-kills
    name: "a per-gate timeout_seconds BELOW the runner timeout kills at the override, not the default"
    group: t
    timeout_seconds: 1
    run: "sleep 30"
  - id: killed-selftest-expect-fail
    name: "a self-test KILLED by the timeout is never a satisfied must-FAIL"
    group: t
    timeout_seconds: 1
    selftest_expect: fail
    selftest: "sleep 30"
    run: "true"
  - id: slow
    name: "a gate that exceeds its timeout"
    group: t
    # Writes to BOTH streams before hanging: a bare `sleep` produces no output, so the
    # timeout path's stream handling was never exercised and a TypeError there went
    # unnoticed until a real gate timed out on a loaded machine.
    run: "echo on-stdout; echo on-stderr >&2; sleep 30"
"""

BUSY_LOOP = "python3 -c 'import time; t=time.process_time(); any(time.process_time()-t>0.6 for _ in iter(int, 1))'"

EXPECTED = {
    "passing": "ok",
    "floor-met": "ok",
    "floor-missed": "failed",
    "floor-unresolved": "ok",
    "floor-unreported": "failed",
    "floor-last-wins": "ok",
    "over-budget": "failed",
    "wall-over-budget": "ok",
    "not-evaluated": "failed",
    "not-evaluated-exit-zero": "ok",
    "over-budget-and-finding": "failed",
    "within-budget": "ok",
    "failing": "failed",
    "advisory-failing": "warned",
    "harness-ok": "ok",
    "harness-broken": "unfalsified",
    "known-positive-rejected": "ok",
    "known-positive-accepted": "unfalsified",
    "pr-only": "skipped",
    "slow": "failed",
    "killed-selftest-expect-fail": "unfalsified",
    "timeout-override-raises": "ok",
    "timeout-override-kills": "failed",
}


def self_test():
    import contextlib
    import io

    def capture_fixture_output(call, *, expect_exit=False):
        """Keep expected fixture commands out of the enclosing GitHub Actions log."""
        sink = io.StringIO()
        with contextlib.redirect_stdout(sink), contextlib.redirect_stderr(sink):
            try:
                result = call()
            except SystemExit as exc:
                if not expect_exit:
                    raise
                result = exc
        return result, sink.getvalue()

    def annotation_ids(output, command):
        return set(re.findall(rf"^::{command} title=([^:]+)::", output, re.M))

    tmp = pathlib.Path(tempfile.mkdtemp(prefix="run-gates-selftest-"))
    try:
        (tmp / ".github" / "gates").mkdir(parents=True)
        (tmp / ".github" / "gates" / "gates.yaml").write_text(SELF_TEST_MANIFEST)
        gates = load(tmp)
        os.environ["GITHUB_EVENT_NAME"] = "push"  # so the pull_request-only gate skips
        os.environ["CI"] = "true"  # budgets are enforced on the runner only
        results = [execute(g, tmp, is_pr=False, timeout=2) for g in gates]
        bad = []
        dispatch_fixture = [
            {"id": "unknown", "budget_seconds": None},
            {"id": "budget", "budget_seconds": 30},
            {"id": "measured", "budget_seconds": 15},
        ]
        prior = {"measured": 25}
        if [g["id"] for g in dispatch_order(dispatch_fixture, prior, 2)] != ["measured", "budget", "unknown"]:
            bad.append("dispatch order did not prioritize measured/budget gates or accept a null budget")
        if dispatch_order(dispatch_fixture, prior, 1) != dispatch_fixture:
            bad.append("single-worker dispatch order changed")

        for r in results:
            want = EXPECTED[r.id]
            mark = "ok " if r.status == want else "BAD"
            print(f"  {mark} {r.id:18s} want={want:12s} got={r.status}")
            if r.status != want:
                bad.append(f"{r.id}: want {want}, got {r.status}")
            # A timeout must SURFACE what the gate printed before it hung — that output is
            # usually the only clue to why. Asserting the status alone passes against a
            # timeout path that raises instead of reporting.
            if r.id == "over-budget" and "against a budget of" not in r.output:
                bad.append("over-budget: failed, but not for the budget reason")
            if r.id == "over-budget" and r.cpu_seconds < 0.4:
                bad.append(f"over-budget: CPU not measured ({r.cpu_seconds:.2f}s for a 0.6s busy loop)")
            if r.id == "wall-over-budget" and not (r.wall_over_budget and r.cpu_seconds < 0.2
                                                    and json_records([r])[0]["wall_over_budget"]):
                bad.append("wall-over-budget: wall-only overrun not reported as such")
            # failure_kind is the machine-readable WHY that merge-train settle reads (#13400).
            want_kind = {"over-budget": "budget", "not-evaluated": "not_evaluated",
                         "over-budget-and-finding": "content", "failing": "content", "slow": "timeout", "killed-selftest-expect-fail": "timeout",
                         "harness-broken": "unfalsified", "passing": None, "not-evaluated-exit-zero": None}
            if r.id in want_kind and r.failure_kind != want_kind[r.id]:
                bad.append(f"{r.id}: failure_kind want {want_kind[r.id]}, got {r.failure_kind}")
            if r.id in want_kind and json_records([r])[0].get("failure_kind") != want_kind[r.id]:
                bad.append(f"{r.id}: --json record does not carry failure_kind {want_kind[r.id]}")
            if r.id == "not-evaluated" and "against a budget of" in r.output:
                bad.append("not-evaluated: also reported as a budget overrun")
            if r.id == "floor-missed" and "below its declared floor" not in r.output:
                bad.append("floor-missed: failed, but not for the floor reason")
            # The third state, both halves: an UNRESOLVED corpus must pass DESPITE the floor,
            # and must say out loud that the floor was not applied — a silent pass here is
            # indistinguishable from a gate that really checked 3 subjects.
            if r.id == "floor-unresolved" and "min_subjects (3) not applied" not in r.output:
                bad.append("floor-unresolved: passed without saying the floor was skipped")
            # ADR-0255's json_records() must round-trip through json.dumps (a Result carrying
            # something non-serialisable would crash the whole run at the very end, after
            # every gate had already finished) and preserve the SUBJECTS= count this record
            # exists to make machine-readable in the first place.
            if r.id == "floor-met":
                rec = json_records([r])[0]
                try:
                    json.dumps(rec)
                except TypeError as exc:
                    bad.append(f"floor-met: json_records() is not JSON-serialisable: {exc}")
                if rec["subjects"] != 3:
                    bad.append(f"floor-met: json_records() subjects want 3, got {rec['subjects']}")
                if rec["selftest_declared"] is not False:
                    bad.append("floor-met: selftest_declared should be False (no selftest: set)")
            if r.id == "harness-ok":
                rec = json_records([r])[0]
                if rec["selftest_declared"] is not True or rec["selftest_passed"] is not True:
                    bad.append(f"harness-ok: want selftest_declared=True/selftest_passed=True, "
                               f"got {rec['selftest_declared']}/{rec['selftest_passed']}")
                # A declared, PASSING selftest still costs real wall time (it ran "true", not
                # nothing) — selftest_seconds must be measured, not left at the zero-value
                # default that would make it indistinguishable from "no selftest at all".
                if rec["selftest_seconds"] <= 0:
                    bad.append(f"harness-ok: selftest_seconds should be > 0 (a selftest ran), "
                               f"got {rec['selftest_seconds']}")
                if rec["seconds"] < rec["selftest_seconds"]:
                    bad.append("harness-ok: total seconds must be >= selftest_seconds "
                               "(selftest runs before run:, never after)")
            if r.id == "harness-broken":
                rec = json_records([r])[0]
                if rec["selftest_passed"] is not False:
                    bad.append(f"harness-broken: want selftest_passed=False, "
                               f"got {rec['selftest_passed']}")
                if rec["selftest_seconds"] <= 0:
                    bad.append("harness-broken: selftest_seconds should be > 0 even when the "
                               "self-test FAILS — the harness still ran and cost real time")
            if r.id == "floor-met":
                # Cross-check the negative: a gate with NO selftest: must report exactly 0.0,
                # never a stale/leaked value from a previous gate's timer in the same process.
                rec0 = json_records([r])[0]
                if rec0["selftest_seconds"] != 0.0:
                    bad.append(f"floor-met: no selftest declared, selftest_seconds should be "
                               f"0.0, got {rec0['selftest_seconds']}")
            if r.id == "floor-unreported" and "printed no" not in r.output:
                bad.append("floor-unreported: failed, but not for the missing-count reason")
            if r.id == "timeout-override-raises" and r.timeout != 6:
                bad.append(f"timeout-override-raises: ran under {r.timeout}s, want the override 6")
            if r.id == "timeout-override-kills":
                if r.timeout != 1 or "TIMEOUT after 1s" not in r.output:
                    bad.append("timeout-override-kills: not killed at the 1 s override")
                if r.seconds >= 1.9:
                    bad.append(f"timeout-override-kills: took {r.seconds:.1f}s, the default 2 s "
                               f"applied instead of the override")
            if r.id == "slow":
                for stream in ("on-stdout", "on-stderr"):
                    if stream not in r.output:
                        bad.append(f"slow: timeout output dropped {stream}")
                if "TIMEOUT after" not in r.output:
                    bad.append("slow: timeout not reported in the output")
                # The hard bound must actually KILL the tree: a timeout that waits for the hung
                # gate to finish on its own is no bound at all (the fixture sleeps 30s).
                if r.seconds > 10:
                    bad.append(f"slow: hung gate not killed at the timeout (took {r.seconds:.1f}s)")

        # The report() contract too: a failed gate must make the runner exit non-zero, and
        # an advisory-only failure must NOT. Checking the statuses alone would miss a
        # report() that classified correctly and then returned 0 regardless.
        rc_all, report_output = capture_fixture_output(lambda: report(results, 1))
        if type(rc_all) is not int or rc_all != 1:
            bad.append(f"report() returned {rc_all!r}, want 1 for an enforced failure")
        expected_errors = {
            r.id for r in results if r.status in ("failed", "unfalsified")
        }
        expected_warnings = {r.id for r in results if r.status == "warned" or r.wall_over_budget}
        if annotation_ids(report_output, "error") != expected_errors:
            bad.append("report() did not emit the expected fixture error annotations")
        if annotation_ids(report_output, "warning") != expected_warnings:
            bad.append("report() did not emit the expected fixture warning annotations")
        # NOT EVALUATED ONLY (quota burst) must be told apart from a finding, in both directions.
        ne_only = [r for r in results if r.id in ("passing", "not-evaluated")]
        summary_file = tmp / "summary.md"
        rc_ne, ne_output = capture_fixture_output(lambda: report(ne_only, 1, str(summary_file)))
        if rc_ne != 1:
            bad.append(f"report() returned {rc_ne!r} for a NOT EVALUATED shard, want 1 (never a pass)")
        if ONLY_NOT_EVALUATED_LINE not in ne_output.splitlines():
            bad.append("report() did not mark a NOT-EVALUATED-only shard as such")
        if not summary_file.exists() or "NOT EVALUATED, no finding" not in summary_file.read_text():
            bad.append("report() did not write the NOT-EVALUATED-only job summary")
        if ONLY_NOT_EVALUATED_LINE in report_output.splitlines():
            bad.append("report() marked a shard with a real finding as NOT-EVALUATED-only")
        rc_advisory, advisory_output = capture_fixture_output(
            lambda: report([r for r in results if r.id in ("passing", "advisory-failing")], 1)
        )
        if rc_advisory != 0:
            bad.append("report() returned non-zero for an advisory-only failure")
        if annotation_ids(advisory_output, "error") or annotation_ids(advisory_output, "warning") != {
            "advisory-failing"
        }:
            bad.append("report() advisory-only fixture emitted unexpected annotations")

        # Budget above the effective hard timeout is unenforceable and must abort at load; the
        # same budget with a raised timeout_seconds, or under the default, must load quietly.
        for body, want_abort in (
            ("budget_seconds: 500", True),
            ("budget_seconds: 421", True),
            ("budget_seconds: 500\n    timeout_seconds: 400", True),
            ("budget_seconds: 500\n    timeout_seconds: 600", False),
            ("budget_seconds: 420", False),
            ("timeout_seconds: 1800", False),
            ("timeout_seconds: 1801", True),
            ("timeout_seconds: 0", True),
            ('timeout_seconds: "9"', True),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n    run: \"true\"\n"
            )
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            if isinstance(result, SystemExit) != want_abort:
                bad.append(f"load() {'accepted' if want_abort else 'rejected'}: ({body!r})")
            if want_abort and "::error::" not in fixture_output:
                bad.append(f"load() gave no diagnostic for ({body!r})")
            if not want_abort and fixture_output:
                bad.append(f"load() emitted output for valid ({body!r})")

        # ADR-0389 budget multiplier: parsing, scaling, clamping and the allow-list.
        for raw, want_m, want_warn in (
            (None, 1.0, False), ("", 1.0, False), ("2", 2.0, False), ("1.0", 1.0, False),
            ("4.0", 4.0, False), ("4.5", 1.0, True), ("0.5", 1.0, True), ("0.99", 1.0, True),
            ("-1", 1.0, True), ("abc", 1.0, True), ("nan", 1.0, True), ("inf", 1.0, True),
        ):
            got_m, got_w = parse_budget_multiplier(raw)
            if got_m != want_m or bool(got_w) != want_warn:
                bad.append(f"parse_budget_multiplier({raw!r}): want ({want_m}, warn={want_warn}), "
                           f"got ({got_m}, {got_w!r})")
        scaled = [{"id": "plain", "group": "lint", "budget_seconds": 30},
                  {"id": "plain-tmo", "group": "lint", "budget_seconds": 100, "timeout_seconds": 600},
                  {"id": "big", "group": "kotlin", "budget_seconds": 400, "timeout_seconds": 1800},
                  {"id": "sec", "group": "security", "budget_seconds": 30},
                  {"id": "gitops-plain", "group": "gitops", "budget_seconds": 30},
                  {"id": "x-money-path-y", "group": "lint", "budget_seconds": 30},
                  {"id": "new-group-gate", "group": "brand-new", "budget_seconds": 30}]
        ex = apply_budget_multiplier(scaled, 2.0, 420)
        # 840 = the preserved scaled per-gate ceiling; "big" keeps its declared 1800 (never lowered)
        want = {"plain": (60, 840), "plain-tmo": (200, 840), "big": (800, 1800),
                "sec": (30, None), "gitops-plain": (30, None), "x-money-path-y": (30, None),
                "new-group-gate": (30, None)}
        for g in scaled:
            if (g["budget_seconds"], g.get("timeout_seconds")) != want[g["id"]]:
                bad.append(f"apply_budget_multiplier: {g['id']} -> budget {g['budget_seconds']}, "
                           f"timeout {g.get('timeout_seconds')}; want {want[g['id']]}")
        if sorted(ex) != sorted(["sec", "gitops-plain", "x-money-path-y", "new-group-gate"]):
            bad.append(f"apply_budget_multiplier exempt set wrong: {sorted(ex)}")
        # must-FAIL if the allow-list is widened: these REAL gates must never be scaled.
        must_stay_exempt = (
            "deploy-hold-image-pins", "ruleset-bypass-actors", "ruleset-context-parity",
            "release-evidence-coverage", "agent-merge-authorization-selftest",
            "agent-review-proof-falsifiable", "agent-review-scope-falsifiable", "no-handrolled-cosign",
            "workflow-supply-chain", "fleet-attestation-classifier", "test-provenance-cache",
            "approval-store-redis-host", "honeytoken-wiring", "card-capability-matrix-drift",
            "mtls-bearer-only", "mtls-keeps-http-port", "tls-certificate-reload",
            "credential-expiry-watch-coverage", "credential-deadline-ratchet", "incoming-dlq-wiring",
            "outbox-conformance-it-present", "outbox-sent-retention", "outbox-claim-sql-ratchet",
            "outbox-dispatch-enabled-guard", "outbox-has-writer", "outbox-v2-cutover-quiesced",
            "provenance", "security-checklist-money-path", "authz-enforce-money-path",
            "matrix-write-grants", "kafka-acl-coverage", "value-movement-admission-coverage",
            "delegation-capability-enforcement", "asvs-l3-mechanical-subset", "openssf-gold-evidence",
            "merge-train-declaration", "gates-not-deregistered", "agent-pr-guard",
            "ci-artifact-lock-integrity", "workflow-gh-token-declared", "gate-subject-floor",
            "synthetic-taint-rest-client-boundaries",
        )
        real = pathlib.Path(__file__).resolve().parents[2]
        if (real / MANIFEST).exists():
            with open(real / MANIFEST, encoding="utf-8") as fh:
                real_gates = {g["id"]: g for g in (yaml.safe_load(fh) or {}).get("gates") or []}
            for gid in must_stay_exempt:
                if gid not in real_gates:
                    bad.append(f"must-stay-exempt gate `{gid}` is not in {MANIFEST} (renamed? update the pin)")
                    continue
                probe = [dict(real_gates[gid], budget_seconds=10)]
                apply_budget_multiplier(probe, 4.0, 420)
                if probe[0]["budget_seconds"] != 10 or "timeout_seconds" in probe[0] and \
                        probe[0]["timeout_seconds"] != real_gates[gid].get("timeout_seconds"):
                    bad.append(f"gate `{gid}` was SCALED by the budget multiplier; it must stay exempt")
        ci_yml = real / ".github" / "workflows" / "ci.yml"
        for label, job, want in (
            ("plain", {"timeout-minutes": 25}, None),
            ("plain wrong", {"timeout-minutes": 20}, "disagrees"),
            ("per-slug exact", {"timeout-minutes": "${{ matrix.slug == 'x' && 57 || 25 }}",
                                "steps": [{"id": "current-evidence", "if": "matrix.slug == 'x'",
                                           "timeout-minutes": 32}]}, None),
            ("per-slug extra on a shard that does not fetch",
             {"timeout-minutes": "${{ matrix.slug == 'gitops-api' && 57 || 25 }}",
              "steps": [{"id": "current-evidence", "if": "matrix.slug == 'x'", "timeout-minutes": 32}]},
             "disagrees"),
            ("per-slug extra exceeds fetch cap", {"timeout-minutes": "${{ matrix.slug == 'x' && 60 || 25 }}",
                                                  "steps": [{"id": "current-evidence", "if": "matrix.slug == 'x'",
                                                             "timeout-minutes": 32}]},
             "disagrees"),
            ("per-slug base wrong", {"timeout-minutes": "${{ matrix.slug == 'x' && 57 || 20 }}",
                                     "steps": [{"id": "current-evidence", "if": "matrix.slug == 'x'",
                                                "timeout-minutes": 32}]}, "disagrees"),
            ("per-slug without capped fetch", {"timeout-minutes": "${{ matrix.slug == 'x' && 57 || 25 }}",
                                               "steps": []}, "disagrees"),
        ):
            got = gates_job_timeout_error(job)
            if (want is None) != (got is None):
                bad.append(f"gates job timeout check `{label}`: got {got!r}")
        if ci_yml.exists():
            with open(ci_yml, encoding="utf-8") as fh:
                err = gates_job_timeout_error((yaml.safe_load(fh) or {}).get("jobs", {}).get("gates", {}))
            if err:
                bad.append(err)

        # Headroom warning: 85% warns, 50% does not, p95 alone triggers, failures are not repeated.
        def fake(seconds, budget=100, timeout=420, status="ok"):
            fr = Result({"id": "h", "name": "h", "group": "t", "budget_seconds": budget})
            fr.status, fr.seconds, fr.timeout = status, seconds, timeout
            return fr
        for label, fr, p95, want in (
            ("85% of budget", fake(85), None, True),
            ("50% of budget", fake(50), None, False),
            ("85% of timeout, budget 400", fake(357, budget=400), None, True),
            ("p95 85% of budget, run fast", fake(10), 85, True),
            ("p95 50% of budget", fake(10), 50, False),
            ("failed gate", fake(99, status="failed"), None, False),
        ):
            got = bool(headroom_findings(fr, p95))
            if got != want:
                bad.append(f"headroom_findings({label}): want warn={want}, got {got}")
        _, hr_out = capture_fixture_output(lambda: report([fake(85)], 1, measured={}))
        if "::warning title=h::headroom" not in hr_out or "85% of budget 100s" not in hr_out:
            bad.append("report() did not emit the headroom warning naming gate and numbers")
        _, hr_out = capture_fixture_output(lambda: report([fake(50)], 1, measured={}))
        if "headroom" in hr_out:
            bad.append("report() warned about headroom at 50% of budget")

        # An empty manifest must abort, not pass.
        (tmp / ".github" / "gates" / "gates.yaml").write_text("gates: []\n")
        result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
        if not isinstance(result, SystemExit):
            bad.append("load() accepted an empty manifest instead of exiting")
        elif result.code != 2:
            bad.append(f"empty manifest exited {result.code}, want 2")
        if "::error::" not in fixture_output or "declares no gates" not in fixture_output:
            bad.append("empty manifest did not emit the expected refusal diagnostic")

        # An empty (or comment-only) run: must abort. `bash -c ""` exits 0, so without this the
        # gate reports PASS having run nothing — and the negative case matters just as much:
        # a run: that merely CONTAINS comments alongside a command is the normal shape here.
        for body, want_abort in (
            ('run: ""', True),
            ('run: "   "', True),
            ('run: "# only a comment"', True),
            ('run: "# a comment\\ntrue"', False),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n"
            )
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            exited = isinstance(result, SystemExit)
            if exited != want_abort:
                if want_abort:
                    bad.append(f"load() accepted a no-op run: ({body})")
                else:
                    bad.append(f"load() rejected a run: that does have a command ({body})")
            if want_abort and "::error::" not in fixture_output:
                bad.append(f"load() did not emit the expected no-op refusal: ({body})")
            if not want_abort and fixture_output:
                bad.append(f"load() emitted unexpected output for valid run: ({body})")

        # Off the runner, the same over-budget gate must PASS — the whole point of gating the
        # rule on CI is that a laptop's timings are not a measurement.
        os.environ["CI"] = "false"
        (tmp / ".github" / "gates" / "gates.yaml").write_text(
            "gates:\n  - id: x\n    name: x\n    group: t\n    budget_seconds: 0.2\n"
            f'    run: "{BUSY_LOOP}"\n'
        )
        g = load(tmp)[0]
        r = execute(g, tmp, is_pr=False, timeout=5)
        if r.status != "ok":
            bad.append(f"off-CI over-budget gate: want ok, got {r.status}")
        if "does not fail" not in r.output:
            bad.append("off-CI over-budget gate: did not say why it was not failed")
        os.environ["CI"] = "true"

        # A budget must be a positive number.
        for body, want_abort in (
            ("budget_seconds: 0", True),
            ("budget_seconds: -3", True),
            ('budget_seconds: "30"', True),
            ("budget_seconds: 30", False),
            ("budget_seconds: 0.5", False),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n"
                f'    run: "true"\n'
            )
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            exited = isinstance(result, SystemExit)
            if exited != want_abort:
                if want_abort:
                    bad.append(f"load() accepted an unusable budget_seconds ({body})")
                else:
                    bad.append(f"load() rejected a valid budget_seconds ({body})")
            if want_abort and "::error::" not in fixture_output:
                bad.append(f"load() did not emit a budget refusal diagnostic ({body})")
            if not want_abort and fixture_output:
                bad.append(f"load() emitted output for valid budget_seconds ({body})")

        # A floor must be a positive integer. `0` is the shape that matters: it reads like a
        # declaration and asserts nothing at all.
        for body, want_abort in (
            ("min_subjects: 0", True),
            ("min_subjects: -1", True),
            ('min_subjects: "5"', True),
            ("min_subjects: true", True),
            ("min_subjects: 1", False),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n"
                f"    run: \"echo SUBJECTS=1\"\n"
            )
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            exited = isinstance(result, SystemExit)
            if exited != want_abort:
                if want_abort:
                    bad.append(f"load() accepted an unusable min_subjects ({body})")
                else:
                    bad.append(f"load() rejected a valid min_subjects ({body})")
            if want_abort and "::error::" not in fixture_output:
                bad.append(f"load() did not emit a subject-floor refusal diagnostic ({body})")
            if not want_abort and fixture_output:
                bad.append(f"load() emitted output for valid min_subjects ({body})")

        # The parse-cache contract is a STRING shared with gatelib.py, in two files that do not
        # import each other. A rename on one side would silently turn the cross-gate cache off
        # — everything still green, just slower, which is the kind of regression nothing here
        # would ever notice.
        try:
            sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
            import gatelib

            if gatelib.CACHE_DIR_ENV != PARSE_CACHE_ENV:
                bad.append(
                    f"parse-cache env var disagrees: run-gates has {PARSE_CACHE_ENV!r}, "
                    f"gatelib has {gatelib.CACHE_DIR_ENV!r}"
                )
        except ImportError as exc:
            bad.append(f"gatelib.py is not importable from the scripts directory: {exc}")

        # The ${{ }} guard: red on a real command, and — the half that actually needed
        # deciding — GREEN on a comment that merely mentions the syntax.
        for body, want_abort in (
            ('run: "echo ${{ github.sha }}"', True),
            ('run: "# never write ${{ github.sha }} here\\necho ok"', False),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n"
            )
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            exited = isinstance(result, SystemExit)
            if exited != want_abort:
                if want_abort:
                    bad.append("load() accepted a ${{ }} expression in a command")
                else:
                    bad.append("load() rejected a ${{ }} mentioned only in a comment")
            if want_abort and "workflow expression" not in fixture_output:
                bad.append("load() did not emit the expected workflow-expression diagnostic")
            if not want_abort and fixture_output:
                bad.append("load() emitted output for a comment-only workflow expression")

        # needs_base. Every combination that must abort, and the three that must not —
        # a load() that rejected everything would satisfy the negative cases on its own.
        # The `required` + `when: always` row is the one that matters: that gate shape ran
        # green on every PR and failed every push to main, so only a push found it.
        for decl, body, when, want_abort in (
            ('', 'run: "echo $PR_DIFF_BASE"', '', True),               # reads it, undeclared
            ('needs_base: required', 'run: "true"', 'when: pull_request', True),  # declared, never read
            ('needs_base: optional', 'run: "echo $PR_DIFF_BASE"', '', True),      # bare read is required
            ('needs_base: required', 'run: "echo ${PR_DIFF_BASE:-}"',
             'when: pull_request', True),                              # defaulted read is optional
            ('needs_base: required', 'run: "echo $PR_DIFF_BASE"', '', True),      # required + when:always
            ('needs_base: sometimes', 'run: "echo $PR_DIFF_BASE"',
             'when: pull_request', True),                              # not a valid value
            ('needs_base: required', 'run: "echo $PR_DIFF_BASE"',
             'when: pull_request', False),                             # the valid required shape
            ('needs_base: optional', 'run: "echo ${PR_DIFF_BASE:-}"', '', False),  # the valid optional shape
            ('', 'run: "true"', '', False),                            # neither
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {decl}\n    {when}\n    {body}\n"
            )
            label = f"{decl or 'undeclared'} / {when or 'when:always'} / {body}"
            result, fixture_output = capture_fixture_output(lambda: load(tmp), expect_exit=True)
            exited = isinstance(result, SystemExit)
            if exited != want_abort:
                if want_abort:
                    bad.append(f"load() accepted an invalid needs_base shape: {label}")
                else:
                    bad.append(f"load() rejected a VALID needs_base shape: {label}")
            if want_abort and "::error::" not in fixture_output:
                bad.append(f"load() did not emit the expected needs_base diagnostic: {label}")
            if not want_abort and fixture_output:
                bad.append(f"load() emitted output for valid needs_base shape: {label}")

        # And at run time: `required` with an empty base is refused, `optional` runs anyway.
        #
        # Assert the MESSAGE, not just the status. Gates run under `bash -euo pipefail`, so a
        # bare `$PR_DIFF_BASE` on an unset variable already dies with "unbound variable" —
        # status alone cannot tell the guard from `-u`, and this assertion passed against a
        # deliberately disabled guard until it checked the text. The guard still earns its
        # place: "refusing to run vacuously" says what went wrong, `unbound variable` does not.
        for decl, body, when, want, want_text in (
            ('needs_base: required', 'run: "echo $PR_DIFF_BASE"', 'when: pull_request',
             "failed", "refusing to run vacuously"),
            ('needs_base: optional', 'run: "echo ${PR_DIFF_BASE:-}"', '', "ok", None),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {decl}\n    {when}\n    {body}\n"
            )
            os.environ.pop("PR_DIFF_BASE", None)
            g = load(tmp)[0]
            # `required` gates are pull_request-only by construction, so drive it as a PR.
            r = execute(g, tmp, is_pr=True, timeout=5)
            if r.status != want:
                bad.append(f"empty PR_DIFF_BASE + {decl}: want {want}, got {r.status}")
            if want_text and want_text not in r.output:
                bad.append(
                    f"empty PR_DIFF_BASE + {decl}: failed for the wrong reason — expected "
                    f"the guard's message, got: {r.output.strip()[:120]}"
                )

        # The same guard for the other runner-only variables. Asserting the MESSAGE is the whole
        # point here too: `bash -euo pipefail` already fails on a bare unset variable, so a status
        # check alone passes against no guard at all. Known-positive (bare read, variable unset),
        # known-negative in BOTH directions — the variable present, and the `${NAME:-}` form that
        # supplies its own default and must run even when unset.
        for body, env, want, want_text in (
            ('run: "echo $GITHUB_REPOSITORY"', None, "failed", "GITHUB_REPOSITORY is empty"),
            ('run: "echo $GITHUB_REPOSITORY"', "o/r", "ok", None),
            ('run: "echo ${GITHUB_REPOSITORY:-}"', None, "ok", None),
            ('run: "echo $PR_NUMBER $GITHUB_REPOSITORY"', None, "failed",
             "GITHUB_REPOSITORY, PR_NUMBER are empty"),
        ):
            (tmp / ".github" / "gates" / "gates.yaml").write_text(
                f"gates:\n  - id: x\n    name: x\n    group: t\n    {body}\n"
            )
            os.environ.pop("GITHUB_REPOSITORY", None)
            os.environ.pop("PR_NUMBER", None)
            if env:
                os.environ["GITHUB_REPOSITORY"] = env
            g = load(tmp)[0]
            r = execute(g, tmp, is_pr=True, timeout=5)
            os.environ.pop("GITHUB_REPOSITORY", None)
            if r.status != want:
                bad.append(f"CI-only env {body} (env={env}): want {want}, got {r.status}")
            if want_text and want_text not in r.output:
                bad.append(
                    f"CI-only env {body}: failed for the wrong reason — expected the guard's "
                    f"message naming the variable, got: {r.output.strip()[:120]}"
                )

        # --json end to end: a real file gets written and round-trips through json.load, and
        # an unwritable path warns instead of taking the whole run down (main()'s own
        # try/except, exercised here rather than only unit-testing json_records() in
        # isolation — the file-write path is where a real deploy would actually break).
        #
        # The manifest on disk was overwritten by every needs_base/${{ }} case run above —
        # restore SELF_TEST_MANIFEST before driving main() through it, or this exercises
        # whatever single-gate fixture happened to be written last.
        (tmp / ".github" / "gates" / "gates.yaml").write_text(SELF_TEST_MANIFEST)
        # --timeout 3, not the 420s default: group "t" includes the "slow" fixture, which
        # sleeps 30s specifically to exercise the timeout path — without capping it here,
        # every future run of THIS self-test would silently cost 30 extra seconds.
        out_path = tmp / "gate-results.json"
        argv_json = ["--root", str(tmp), "--group", "t", "--json", str(out_path), "--timeout", "3"]
        rc, main_output = capture_fixture_output(lambda: main(argv_json))
        if type(rc) is not int or rc != 1:
            bad.append(f"--json run returned {rc!r}, want 1 for the failing fixture manifest")
        if annotation_ids(main_output, "error") != expected_errors:
            bad.append("--json fixture run did not emit the expected fixture error annotations")
        if annotation_ids(main_output, "warning") != expected_warnings:
            bad.append("--json fixture run did not emit the expected fixture warning annotations")
        if not out_path.is_file():
            bad.append("--json: no file was written")
        else:
            try:
                records = json.loads(out_path.read_text())
                if not any(r["id"] == "passing" and r["status"] == "ok" for r in records):
                    bad.append("--json: the written file does not contain the expected record")
            except json.JSONDecodeError as exc:
                bad.append(f"--json: written file is not valid JSON: {exc}")

        rc2, unwritable_output = capture_fixture_output(
            lambda: main(["--root", str(tmp), "--group", "t", "--timeout", "3",
                          "--json", str(tmp / "no" / "such" / "dir" / "x.json")])
        )
        if "could not write --json" not in unwritable_output:
            bad.append("--json to an unwritable path did not warn")
        if type(rc2) is not int or rc2 != 1:
            bad.append(f"--json to an unwritable path returned {rc2!r}, want 1 for fixture failures")
        if annotation_ids(unwritable_output, "error") != expected_errors:
            bad.append("unwritable --json fixture did not emit the expected fixture errors")
        if annotation_ids(unwritable_output, "warning") != expected_warnings:
            bad.append("unwritable --json fixture did not emit the expected fixture warnings")

        # ------------------------------------------------------------------
        # #6068: the runner must not be able to report success having run nothing,
        # and must not be able to report ANYTHING silently.
        # ------------------------------------------------------------------

        # 1. Zero gates ran -> non-zero, and it must SAY that nothing ran. Status-only
        #    assertions would pass against a report() that returned 2 for a different
        #    reason, which is how a guard ends up green for the wrong cause.
        sink0 = io.StringIO()
        with contextlib.redirect_stderr(sink0):
            rc_empty = report([], 1)
        if rc_empty == 0:
            bad.append("report([]) returned 0 — a run that evaluated nothing read as a pass")
        if "ZERO gates ran" not in sink0.getvalue():
            bad.append("report([]) failed without naming the fact that nothing ran")

        # 2. The cross-count. Both directions: a manifest whose two counting methods
        #    disagree must abort, and the REAL manifest must agree — a check that always
        #    reported a mismatch would satisfy the negative case on its own.
        (tmp / ".github" / "gates" / "gates.yaml").write_text(SELF_TEST_MANIFEST)
        if gate_count_by_text(tmp) != len(load(tmp)):
            bad.append("gate_count_by_text disagrees with the YAML parse on a VALID manifest")
        repo_root = pathlib.Path(__file__).resolve().parent.parent.parent
        if (repo_root / MANIFEST).is_file():
            n_text, n_yaml = gate_count_by_text(repo_root), len(load(repo_root))
            if n_text != n_yaml:
                bad.append(f"the repo's own {MANIFEST}: text scan {n_text} != YAML {n_yaml}")
        # duplicate `id:` keys inside one entry: PyYAML keeps the last, the text scan sees
        # the entries — the shape the cross-count exists to catch.
        (tmp / ".github" / "gates" / "gates.yaml").write_text(
            'gates:\n  - id: a\n    name: a\n    group: t\n    run: "true"\n'
        )
        if gate_count_by_text(tmp) != 1:
            bad.append(f"text scan miscounted a 1-gate manifest: {gate_count_by_text(tmp)}")

        # 3. NO TTY -> still non-empty output, same verdict as an ordinary run. Driven as a
        #    real SUBPROCESS with pipes for stdout/stderr: an in-process call cannot observe
        #    buffering at all, which is the whole defect (#6068). stdin is closed too, so
        #    nothing about the invocation looks interactive.
        (tmp / ".github" / "gates" / "gates.yaml").write_text(SELF_TEST_MANIFEST)
        for label, argv_tty in (
            ("failing shard", ["--group", "t", "--timeout", "3"]),
            ("passing shard", ["--only", "passing"]),
        ):
            proc = subprocess.run(
                [sys.executable, str(pathlib.Path(__file__).resolve()),
                 "--root", str(tmp)] + argv_tty,
                capture_output=True, text=True, timeout=120, stdin=subprocess.DEVNULL,
                env={**os.environ, "GITHUB_EVENT_NAME": "push"},
            )
            if not proc.stdout.strip():
                bad.append(f"no-TTY {label}: EMPTY stdout — the #6068 shape, exit "
                           f"{proc.returncode}")
            if "--- verdicts" not in proc.stdout:
                bad.append(f"no-TTY {label}: no per-gate verdict roster in the output")
            want_rc = (label == "passing shard")
            if (proc.returncode == 0) != want_rc:
                bad.append(f"no-TTY {label}: exit {proc.returncode}, want "
                           f"{'0' if want_rc else 'non-zero'}")

        # 4. STREAMING, not just eventual. The three checks above all wait for the process
        #    to exit, and exit flushes — so every one of them passes against the block-
        #    buffered build that produced #6068. This is the assertion that can actually
        #    fail: with stdout redirected to a FILE (never a TTY), output must be readable
        #    while the run is still in flight. Measured on origin/main before the fix:
        #    0 bytes for the whole 81s of `--all`, everything appearing at exit.
        (tmp / ".github" / "gates" / "gates.yaml").write_text(
            'gates:\n  - id: slow-a\n    name: slow-a\n    group: t\n    run: "true"\n'
            '  - id: slow-b\n    name: slow-b\n    group: t\n    run: "sleep 6"\n'
        )
        stream_out = tmp / "streamed.log"
        with open(stream_out, "wb") as fh:
            proc = subprocess.Popen(
                [sys.executable, str(pathlib.Path(__file__).resolve()),
                 "--root", str(tmp), "--group", "t", "--timeout", "30"],
                stdout=fh, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                env={**os.environ, "GITHUB_EVENT_NAME": "push"},
            )
            seen = 0
            deadline = time.monotonic() + 4.0
            while time.monotonic() < deadline and proc.poll() is None:
                seen = stream_out.stat().st_size
                if seen:
                    break
                time.sleep(0.1)
            alive_when_seen = proc.poll() is None
            proc.wait(timeout=60)
        if not seen:
            bad.append(
                "stdout to a non-TTY file stayed EMPTY while the run was in flight — this "
                "is #6068 exactly: a killed or sampled run is indistinguishable from a "
                "silent pass. unbuffer() is not taking effect."
            )
        elif not alive_when_seen:
            bad.append("output only appeared after the process had already exited")

        # 9. SELFTEST INPUT SCOPING. Skipping a falsification is the one optimisation in
        #    this runner that can hollow it out, so every branch is driven here — including
        #    the two that must NOT skip, because a feature that skips everything would satisfy
        #    a test that only checked the skip.
        SKIP_CASES = [
            # (gate dict fragment, changed set, want_needed, label)
            ({"selftest": "true"}, {"any/file"}, True,
             "no selftest_inputs declared -> unchanged behaviour, always runs"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]}, {"a/b.py"}, True,
             "a declared input changed -> runs"),
            ({"selftest": "true", "selftest_inputs": ["a"]}, {"a/deep/c.py"}, True,
             "a declared DIRECTORY prefix contains the change -> runs"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]}, {"z/other.py"}, False,
             "nothing declared changed -> skipped"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]},
             {".github/gates/gates.yaml"}, True,
             "the manifest changed -> every self-test runs"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]},
             {".github/scripts/run-gates.py"}, True,
             "the runner changed -> every self-test runs"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]},
             {".github/scripts/gatelib.py"}, True,
             "gatelib changed -> every self-test runs"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]}, None, True,
             "changed set UNKNOWN -> runs (None is not an empty set)"),
            ({"selftest": "true", "selftest_inputs": ["a/b.py"]}, set(), False,
             "a pull request that changed nothing -> skipped"),
            ({"selftest": "true", "selftest_inputs": ["ab"]}, {"abc/d.py"}, False,
             "prefix must be a PATH boundary: `ab` must not match `abc/`"),
            ({"run": "true"}, {"a/b.py"}, False,
             "no selftest at all -> nothing to run"),
        ]
        for frag, changed_set, want, label in SKIP_CASES:
            got, _why = selftest_is_needed(dict(frag), changed_set)
            if got != want:
                bad.append(f"selftest scoping [{label}]: want needed={want}, got {got}")

        # And end to end through execute(), because the predicate agreeing is not the same as
        # the runner acting on it: a skipped self-test must still RUN THE GATE, must say in its
        # own output that the falsification did not happen, and must not report `selftest_passed`.
        scoped = {
            "id": "scoped", "name": "scoped", "group": "t", "when": "always",
            "mode": "enforced", "selftest": "exit 1", "selftest_expect": "pass",
            "selftest_inputs": ["a/b.py"], "run": "echo ran-anyway",
        }
        r = execute(dict(scoped), tmp, True, 60, None, {"z/unrelated.py"})
        if r.status != "ok":
            bad.append(f"scoped skip: a broken self-test with untouched inputs should not "
                       f"block the gate on a PR, got {r.status}")
        if "ran-anyway" not in r.output:
            bad.append("scoped skip: the GATE itself did not run")
        if "self-test SKIPPED" not in r.output:
            bad.append("scoped skip: output does not say the falsification was skipped")
        if not r.selftest_skipped:
            bad.append("scoped skip: selftest_skipped flag not set")
        if json_records([r])[0]["selftest_passed"] is not None:
            bad.append("scoped skip: selftest_passed must be null, never true, when skipped")
        if r.selftest_seconds != 0.0:
            bad.append("scoped skip: charged self-test time for a self-test that did not run")

        # The SAME gate, same broken self-test, with the changed set unknown — i.e. every push
        # to main. It must go UNFALSIFIED. This is the case that makes the whole design safe,
        # so it is asserted rather than assumed.
        r = execute(dict(scoped), tmp, False, 60, None, None)
        if r.status != "unfalsified":
            bad.append(f"off a pull request a broken self-test must be UNFALSIFIED, got {r.status}")

        # A declared input that does not exist would skip forever, silently. load() must refuse.
        (tmp / "real-input.py").write_text("# a path that really exists\n")
        man = tmp / ".github" / "gates" / "gates.yaml"
        for body, want_refused in (
            ('selftest_inputs: ["does/not/exist.py"]', True),
            ('selftest_inputs: [".github/gates/gates.yaml"]', True),   # already universal
            ('selftest_inputs: []', True),
            ('selftest_inputs: "a-string"', True),
            ('selftest_inputs: ["real-input.py"]', False),             # the valid shape
            # ...and the valid shape must still be refused without a selftest to scope.
            ('selftest_inputs: ["real-input.py"]\n    NO_SELFTEST: 1', True),
        ):
            decl = body.replace("\n    NO_SELFTEST: 1", "")
            has_selftest = "NO_SELFTEST" not in body
            man.write_text(
                "gates:\n  - id: x\n    name: x\n    group: t\n"
                + ('    selftest: "true"\n    selftest_expect: pass\n' if has_selftest else "")
                + f"    {decl}\n" + '    run: "true"\n'
            )
            rc = subprocess.run(
                [sys.executable, str(pathlib.Path(__file__).resolve()), "--list"],
                capture_output=True, text=True, cwd=str(tmp),
            ).returncode
            if want_refused and rc == 0:
                bad.append(f"load() accepted an unusable selftest_inputs ({body!r})")
            if not want_refused and rc != 0:
                bad.append(f"load() rejected a valid selftest_inputs ({body!r})")
        man.write_text(SELF_TEST_MANIFEST)   # restore for anything after this block

        # selftest_trace: false opts a gate out of tracing (Gradle under strace outran the shard
        # timeout); without it the same gate must still be traced, or the opt-out is the default.
        saved_mode = os.environ.get(sit.TRACE_ENV)
        saved_usable = sit.strace_usable
        try:
            os.environ[sit.TRACE_ENV] = "require"
            sit.strace_usable = lambda: (True, "")
            g = {"id": "t", "selftest_inputs": ["x"]}
            traced, _ = _selftest_trace_file(g, True)
            optout, note = _selftest_trace_file({**g, "selftest_trace": False}, True)
            if not traced:
                bad.append("a gate without selftest_trace: false was not traced on a PR")
            else:
                os.unlink(traced)
            if optout or "NOT traced" not in note:
                bad.append("selftest_trace: false was traced, or skipped without saying so")
            if _trace_refused({**g, "selftest_trace": False}, optout):
                bad.append("require mode fails a gate that opted out with selftest_trace: false")
            if not _trace_refused(g, None):
                bad.append("require mode no longer fails a gate whose self-test could not be traced")
            # #16895: a push to main traces too, and an undeclared read there FAILS the gate.
            # Before the fix both held only on a pull request, so main stayed green over drift.
            pushed, _ = _selftest_trace_file(g, False)
            if not pushed:
                bad.append("a self-test was not traced on a push event (main hides drift)")
            else:
                os.unlink(pushed)
        finally:
            sit.strace_usable = saved_usable
            if saved_mode is None:
                os.environ.pop(sit.TRACE_ENV, None)
            else:
                os.environ[sit.TRACE_ENV] = saved_mode

        # #16895, kept OUTSIDE the block above so it runs whatever that block found: an
        # undeclared self-test read must FAIL the gate on a push to main as on a pull request.
        saved_mode = os.environ.get(sit.TRACE_ENV)
        saved_usable = sit.strace_usable
        try:
            os.environ[sit.TRACE_ENV] = "require"
            sit.strace_usable = lambda: (True, "")
            saved_argv, saved_analyse = sit.strace_argv, sit.analyse
            try:
                sit.strace_argv = lambda _f: []
                sit.analyse = lambda *_a, **_k: (["undeclared/read.txt"], [], [])
                (tmp / "declared").mkdir(exist_ok=True)
                (tmp / ".github" / "gates" / "gates.yaml").write_text(
                    "gates:\n  - id: u\n    name: u\n    group: t\n    run: \"true\"\n"
                    "    selftest: \"true\"\n    selftest_expect: pass\n"
                    "    selftest_inputs: [declared/]\n"
                )
                gu = load(tmp)[0]
                for pr in (True, False):
                    ru = execute(gu, tmp, is_pr=pr, timeout=5)
                    if ru.status != "failed" or "undeclared/read.txt" not in ru.output:
                        bad.append(f"undeclared self-test read did not fail the gate "
                                   f"(is_pr={pr}): got {ru.status}")
                man.write_text(SELF_TEST_MANIFEST)
            finally:
                sit.strace_argv, sit.analyse = saved_argv, saved_analyse
        finally:
            sit.strace_usable = saved_usable
            if saved_mode is None:
                os.environ.pop(sit.TRACE_ENV, None)
            else:
                os.environ[sit.TRACE_ENV] = saved_mode

        if bad:
            print("\n::error::run-gates self-test FAILED:")
            for b in bad:
                print(f"  - {b}")
            return 1
        print("\nrun-gates self-test: all branches reachable and correctly classified.")
        return 0
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
