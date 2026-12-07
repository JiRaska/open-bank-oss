#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Gate: security-libs-rollout-lag  (rules.yaml: security_libs_rollout_lag)
#
# WHAT THIS CATCHES
#   A money-path service whose DEPLOYED GitOps image pin provably predates a registered
#   SECURITY fix to a shared runtime library it links. The fix is correct and on main, every
#   service rebuilt from main picks it up automatically through `project(":openbank-libs-*")`
#   — but a service that has NOT been rebuilt since the fix is still running the vulnerable
#   bytes in its pod, and nothing says so. That was live on 2026-12-01: fc348c7585 (#17755,
#   openbank-libs-runtime MalformedAcceptHeaderSanitizer) sanitised a pre-auth 500 at the
#   Vert.x layer fleet-wide, yet openbank-transaction-service was pinned at sandbox-9e765663
#   (release #12989, 2026-10-16, pre-fix) and still returned 500 to a malformed Accept header.
#
# WHY RECONCILE DOES NOT MAKE THIS GATE REDUNDANT
#   auto-deploy.yml's reconcile (every 3h) DOES detect libs-induced staleness — its equivalence
#   check (pact-version-tree-equivalent.sh) walks the compile inputs of every shared lib since
#   #11597, so a lag reached only through a shared library is visible to it. But reconcile is a
#   best-effort RUNTIME self-heal with no PR-visible signal and no escalation: it excludes
#   deploy-held services (RECONCILE_HOLDS — a held service cannot consume a slot), caps 12/tick,
#   rotates, and silently re-defers a service the can-i-deploy gate keeps blocking. So a
#   money-path pod can run a known security-fixed library's OLD bytes indefinitely with nothing
#   making that condition legible. This gate makes it a bounded, provable, attributable fact.
#
# DECIDABILITY — the whole gate is a pure function of the git tree, no network, no clock in the
# core. The GitOps pin tag `sandbox-<shortsha>` ENCODES the build source commit, so pin -> commit
# is `git rev-parse`, never an ECR/registry lookup. The verdict for a (service, fix) pair is:
#
#     LAG   iff   the service LINKS the fix's library
#             AND the fix commit is an ancestor of origin/main
#             AND the fix landed more than sla_hours ago             (reconcile's grace window)
#             AND the pin commit resolves to a real commit
#             AND the pin commit is a strict ancestor of the fix commit
#
#   A LAG on a service under a deploy_hold is EXPECTED, not a failure: the hold is the dated,
#   owner-reviewed accounting for why the service is not being redeployed (e.g.
#   openbank-transaction-service, holds #13231 + #13888 — a V22 maintenance rollout and a
#   Temporal versioned-worker migration gate its redeploy). It is reported so the owner folds
#   the security fix into the hold's release conditions, but it does not fire the gate. A LAG on
#   a NOT-held service is the actionable finding: reconcile should have closed it and did not.
#
# FALSE-POSITIVE GUARDS (a gate that cries wolf on correct code is worth less than nothing):
#   * dependency-scoped — only a service whose build.gradle.kts links the fix's lib via
#     project(":<lib>") is considered for that lib. A service that does not link it is skipped.
#   * SLA grace — a pin younger than the fix-minus-sla_hours window is in reconcile's normal
#     rotation and is NOT flagged (configurable; `now` is injected in --self-test, never read
#     from the wall clock there, so the self-test cannot break at a date boundary).
#   * unresolvable pin — a placeholder pin (sandbox-pending / sandbox-init) or a short sha that
#     names no commit yields UNKNOWN, never a failure: a lag that cannot be proven is not claimed.
#   * stale registration fails CLOSED — a security_fixes[] entry whose commit does not exist, or
#     does not touch any lib it declares, fails the gate, so the FACT list can only be wrong by
#     omission (a missing fix), which is noticed when the next advisory is filed.
#
# SCOPE is DERIVED (money_path_services), never hand-kept — the repo's rule against a gate whose
# coverage set is a short hand list. The security_fixes[] list is a list of external FACTS, which
# doctrine permits precisely because the gate fails on a stale entry.
#
# ADVISORY by design: a fleet DEPLOY-STATE condition is not something a PR author caused or can
# fix in their PR, so enforcing it would block the whole queue for a condition unrelated to the
# change under review. It prints ::warning and exits 0 unless passed --enforce.
#
# Run:  python3 .github/scripts/check-security-libs-rollout-lag.py [--root .] [--enforce]
#       python3 .github/scripts/check-security-libs-rollout-lag.py --self-test

from __future__ import annotations

import argparse
import datetime as _dt
import pathlib
import re
import subprocess
import sys

try:
    import yaml
except ImportError:
    sys.stderr.write("PyYAML required: pip install pyyaml\n")
    sys.exit(2)

RULES = "openbank-libs/governance/rules.yaml"
GITOPS_ROOT = "openbank-infra/gitops/components"
DEFAULT_SLA_HOURS = 48

PIN_RE = re.compile(r"(openbank-[a-z0-9-]+):sandbox-([A-Za-z0-9._-]+)")
PLACEHOLDER_TAGS = {"pending", "init", "placeholder"}


# ───────────────────────── core (pure, injectable) ──────────────────────────
# A single (service, fix) verdict. `state` is one of:
#   OK       — pin is at-or-after the fix (or dep/SLA/placeholder means no claim)
#   LAG      — pin provably predates the fix, service NOT under a deploy hold  (FAILURE)
#   HELD     — pin provably predates the fix, service under a deploy hold      (reported)
#   UNKNOWN  — pin could not be resolved to a commit                          (reported)
#   SKIP     — service does not link the lib, or fix inside the SLA window     (silent)
class Finding:
    __slots__ = ("service", "lib", "fix_commit", "issue", "state", "detail")

    def __init__(self, service, lib, fix_commit, issue, state, detail):
        self.service = service
        self.lib = lib
        self.fix_commit = fix_commit
        self.issue = issue
        self.state = state
        self.detail = detail


def evaluate(
    *,
    money_path,          # list[str]
    security_fixes,      # list[dict]: commit, libs, issue
    pins,                # dict[svc] -> tag (short sha or placeholder), missing if no pin
    holds,               # set[str] of deploy-held services
    now,                 # aware datetime (UTC)
    sla_hours,           # int
    is_ancestor,         # (a, b) -> bool: is commit a an ancestor-or-equal of commit b
    on_head,             # (commit) -> bool: is commit an ancestor-or-equal of HEAD
    resolve_pin,         # (svc, tag) -> full commit sha or None
    commit_time,         # (commit) -> aware datetime, or None
    links_lib,           # (svc, lib) -> bool
):
    """Return a list[Finding], one per (money-path service, applicable fix) pair examined."""
    findings: list[Finding] = []
    money = set(money_path)
    for fix in security_fixes:
        fix_commit = fix["commit"]
        issue = fix.get("issue", "")
        fix_libs = fix.get("libs") or []
        if not on_head(fix_commit):
            # A registered fix that is not on main is a stale/invalid entry: fail closed.
            findings.append(Finding("<registration>", ",".join(fix_libs), fix_commit, issue,
                                    "LAG", "registered security fix commit is not on main (stale entry)"))
            continue
        ftime = commit_time(fix_commit)
        within_sla = False
        if ftime is not None and sla_hours > 0:
            within_sla = (now - ftime) < _dt.timedelta(hours=sla_hours)
        for svc in sorted(money):
            for lib in fix_libs:
                if not links_lib(svc, lib):
                    continue  # SKIP silently: service does not consume this lib
                tag = pins.get(svc)
                if tag is None:
                    findings.append(Finding(svc, lib, fix_commit, issue, "UNKNOWN",
                                            "no sandbox-<sha> GitOps pin found for service"))
                    continue
                if tag.split("@", 1)[0] in PLACEHOLDER_TAGS:
                    findings.append(Finding(svc, lib, fix_commit, issue, "UNKNOWN",
                                            f"placeholder pin sandbox-{tag}"))
                    continue
                pin_commit = resolve_pin(svc, tag)
                if pin_commit is None:
                    findings.append(Finding(svc, lib, fix_commit, issue, "UNKNOWN",
                                            f"pin sandbox-{tag} resolves to no commit"))
                    continue
                if is_ancestor(fix_commit, pin_commit):
                    findings.append(Finding(svc, lib, fix_commit, issue, "OK",
                                            f"pin {pin_commit[:9]} is at-or-after the fix"))
                    continue
                if not is_ancestor(pin_commit, fix_commit):
                    findings.append(Finding(svc, lib, fix_commit, issue, "UNKNOWN",
                                            f"pin {pin_commit[:9]} and fix have diverged"))
                    continue
                if within_sla:
                    findings.append(Finding(svc, lib, fix_commit, issue, "SKIP",
                                            "within reconcile SLA window"))
                    continue
                if svc in holds:
                    findings.append(Finding(svc, lib, fix_commit, issue, "HELD",
                                            f"pin {pin_commit[:9]} predates the fix; deploy_hold accounts for it"))
                else:
                    findings.append(Finding(svc, lib, fix_commit, issue, "LAG",
                                            f"pin {pin_commit[:9]} predates security fix {fix_commit[:9]}"))
    return findings


# ───────────────────────────── real-run plumbing ────────────────────────────
def _git(root, *args):
    return subprocess.run(["git", "-C", str(root), *args],
                          capture_output=True, text=True)


def _make_git_helpers(root):
    main = _git(root, "rev-parse", "--verify", "origin/main").stdout.strip()

    def is_ancestor(a, b):
        # a is ancestor-or-equal of b
        if a == b:
            return True
        result = _git(root, "merge-base", "--is-ancestor", a, b)
        if result.returncode not in (0, 1):
            raise SystemExit(f"::error::cannot compare Git ancestry: {result.stderr.strip()}")
        return result.returncode == 0

    def on_head(commit):
        r = _git(root, "rev-parse", "-q", "--verify", f"{commit}^{{commit}}")
        if r.returncode != 0:
            return False
        return is_ancestor(commit, main)

    def resolve_pin(_svc, tag):
        short = tag.split("@", 1)[0]
        r = _git(root, "rev-parse", "-q", "--verify", f"{short}^{{commit}}")
        return r.stdout.strip() if r.returncode == 0 else None

    def commit_time(commit):
        r = _git(root, "show", "-s", "--format=%cI", commit)
        if r.returncode != 0 or not r.stdout.strip():
            return None
        return _dt.datetime.fromisoformat(r.stdout.strip())

    return is_ancestor, on_head, resolve_pin, commit_time


def _collect_pins(root):
    """svc -> tag (first sandbox-<tag> pin found). Mirrors reconcile's image grep."""
    pins: dict[str, str] = {}
    gitops = root / GITOPS_ROOT
    for path in sorted(gitops.rglob("*.yaml")):
        try:
            text = path.read_text()
        except OSError:
            continue
        for line in text.splitlines():
            s = line.strip()
            if not s.startswith("image:"):
                continue
            for svc, tag in PIN_RE.findall(s):
                pins.setdefault(svc, tag)
    return pins


def _links_lib_factory(root):
    cache: dict[str, set[str]] = {}

    def links(svc, lib):
        if svc not in cache:
            bg = root / svc / "build.gradle.kts"
            deps: set[str] = set()
            if bg.is_file():
                for m in re.finditer(r'project\(":(openbank-libs-[a-z0-9-]+)"\)', bg.read_text()):
                    deps.add(m.group(1))
            cache[svc] = deps
        return lib in cache[svc]

    return links


def run(root: pathlib.Path, enforce: bool) -> int:
    rules_path = root / RULES
    if not rules_path.is_file():
        print(f"::error::{RULES} not found", file=sys.stderr)
        return 2
    doc = yaml.safe_load(rules_path.read_text()) or {}
    # The rule lives under change_requirements (the gate-registration registry); tolerate a
    # top-level placement too so the checker does not depend on where the entry is nested.
    cfg = ((doc.get("change_requirements") or {}).get("security_libs_rollout_lag")
           or doc.get("security_libs_rollout_lag") or {})
    money_path = doc.get("money_path_services") or []
    holds = set((doc.get("deploy_holds") or {}).get("services", {}).keys())
    security_fixes = cfg.get("security_fixes") or []
    sla_hours = int(cfg.get("sla_hours", DEFAULT_SLA_HOURS))

    if security_fixes:
        shallow = _git(root, "rev-parse", "--is-shallow-repository")
        main = _git(root, "rev-parse", "--verify", "origin/main")
        if shallow.returncode or shallow.stdout.strip() != "false" or main.returncode:
            print("SUBJECTS=0")
            print("::error::Rollout lag needs complete Git ancestry and origin/main. No pins were checked.")
            return 2
        for fix in security_fixes:
            commit = fix["commit"]
            for lib in fix["libs"]:
                files = _git(root, "diff-tree", "--root", "--first-parent", "-m", "-r",
                             "--no-commit-id", "--name-only", commit, "--", lib)
                if files.returncode or not files.stdout.strip():
                    print("SUBJECTS=0")
                    print(f"::error::Registered security fix {commit} does not prove a change to {lib}.")
                    return 2

    is_ancestor, on_head, resolve_pin, commit_time = _make_git_helpers(root)
    pins = _collect_pins(root)
    links_lib = _links_lib_factory(root)

    findings = evaluate(
        money_path=money_path,
        security_fixes=security_fixes,
        pins=pins,
        holds=holds,
        now=_dt.datetime.now(_dt.timezone.utc),
        sla_hours=sla_hours,
        is_ancestor=is_ancestor,
        on_head=on_head,
        resolve_pin=resolve_pin,
        commit_time=commit_time,
        links_lib=links_lib,
    )

    invalid = [finding for finding in findings if finding.service == "<registration>"]
    if invalid:
        print("SUBJECTS=0")
        for finding in invalid:
            print(f"::error::{finding.fix_commit}: {finding.detail}")
        return 2

    # SUBJECTS = money-path services actually examined against at least one applicable fix.
    examined = sorted({f.service for f in findings if f.state != "UNKNOWN"})
    print(f"SUBJECTS={len(examined)}  # money-path services checked against registered shared-lib security fixes")

    lags = [f for f in findings if f.state == "LAG"]
    held = [f for f in findings if f.state == "HELD"]
    unknown = [f for f in findings if f.state == "UNKNOWN"]

    for f in held:
        print(f"::notice::[held] {f.service} ({f.lib}) lags security fix {f.fix_commit[:9]} {f.issue} — {f.detail}")
    for f in unknown:
        print(f"::notice::[unresolved] {f.service} ({f.lib}) vs {f.fix_commit[:9]} {f.issue} — {f.detail}")

    if not lags:
        print(f"OK: no non-held money-path service lags a registered shared-library security fix "
              f"({len(examined)} examined, {len(held)} held, {len(unknown)} unresolved).")
        return 0

    for f in lags:
        lead = "::error::" if enforce else "::warning::"
        print(f"{lead}[rollout-lag] {f.service} ({f.lib}) deployed pin predates security fix "
              f"{f.fix_commit[:9]} {f.issue} — {f.detail}")
    print(f"{'FAIL' if enforce else 'ADVISORY'}: {len(lags)} money-path service(s) running a shared "
          f"library older than a registered security fix.")
    return 1 if enforce else 0


# ─────────────────────────────── self-test ──────────────────────────────────
def _self_test() -> int:
    """Falsify the gate with a hand-built ancestry — no git, no wall clock.

    Topology (→ = parent-of):  BASE → FIX → TIP
      * old pin = BASE  (predates FIX)
      * new pin = TIP   (contains FIX)
    Three money-path services:
      * svc-lagging  pinned at BASE, links the lib, NOT held     -> must LAG
      * svc-current  pinned at TIP,  links the lib               -> must be OK
      * svc-held     pinned at BASE, links the lib, HELD         -> must be HELD, never LAG
    Plus: svc-nodep pinned at BASE but does NOT link the lib     -> must be silent (SKIP).
    """
    anc = {  # child -> set of ancestors-or-equal (including self)
        "BASE": {"BASE"},
        "FIX": {"BASE", "FIX"},
        "TIP": {"BASE", "FIX", "TIP"},
        "SIDE": {"BASE", "SIDE"},
    }
    now = _dt.datetime(2026, 12, 2, tzinfo=_dt.timezone.utc)
    ctime = {  # FIX landed well before `now`, outside any sane SLA window
        "FIX": _dt.datetime(2026, 11, 1, tzinfo=_dt.timezone.utc),
    }
    pins = {
        "svc-lagging": "BASE",
        "svc-current": "TIP",
        "svc-held": "BASE",
        "svc-nodep": "BASE",
        "svc-placeholder": "pending",
        "svc-diverged": "SIDE",
    }
    linking = set(pins) - {"svc-nodep"}

    def is_ancestor(a, b):
        return a in anc.get(b, set())

    def on_head(c):
        return c in anc["TIP"]

    def resolve_pin(_svc, tag):
        return tag if tag in anc else None  # placeholder "pending" -> None

    def commit_time(c):
        return ctime.get(c)

    def links_lib(svc, _lib):
        return svc in linking

    def run_case(sla_hours):
        return evaluate(
            money_path=list(pins.keys()),
            security_fixes=[{"commit": "FIX", "issue": "#17755", "libs": ["openbank-libs-runtime"]}],
            pins=pins, holds={"svc-held"}, now=now, sla_hours=sla_hours,
            is_ancestor=is_ancestor, on_head=on_head, resolve_pin=resolve_pin,
            commit_time=commit_time, links_lib=links_lib,
        )

    def state_of(findings, svc):
        return [f.state for f in findings if f.service == svc]

    ok = True
    f = run_case(sla_hours=48)
    checks = [
        ("svc-lagging flagged LAG", state_of(f, "svc-lagging") == ["LAG"]),
        ("svc-current is OK", state_of(f, "svc-current") == ["OK"]),
        ("svc-held reported HELD not LAG", state_of(f, "svc-held") == ["HELD"]),
        ("svc-nodep silent (no finding)", state_of(f, "svc-nodep") == []),
        ("svc-placeholder UNKNOWN", state_of(f, "svc-placeholder") == ["UNKNOWN"]),
        ("diverged pin is UNKNOWN", state_of(f, "svc-diverged") == ["UNKNOWN"]),
    ]
    # A huge SLA window must SUPPRESS the lagging finding (prove the grace guard is live).
    f_sla = run_case(sla_hours=24 * 365 * 10)
    checks.append(("SLA window suppresses the lag", state_of(f_sla, "svc-lagging") == ["SKIP"]))
    # A fix not on HEAD must fail closed as a stale registration.
    f_stale = evaluate(
        money_path=["svc-current"],
        security_fixes=[{"commit": "GHOST", "issue": "#x", "libs": ["openbank-libs-runtime"]}],
        pins=pins, holds=set(), now=now, sla_hours=48,
        is_ancestor=is_ancestor, on_head=on_head, resolve_pin=resolve_pin,
        commit_time=commit_time, links_lib=links_lib,
    )
    checks.append(("off-main fix fails closed", any(x.state == "LAG" and x.service == "<registration>" for x in f_stale)))

    for name, passed in checks:
        print(f"  [{'PASS' if passed else 'FAIL'}] {name}")
        ok = ok and passed
    print("self-test: PASS" if ok else "self-test: FAIL")
    return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser(description="Flag money-path pins that predate a shared-lib security fix.")
    ap.add_argument("--root", default=".")
    ap.add_argument("--enforce", action="store_true", help="exit non-zero on a lag (default: advisory ::warning + exit 0)")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return _self_test()
    return run(pathlib.Path(args.root).resolve(), args.enforce)


if __name__ == "__main__":
    sys.exit(main())
