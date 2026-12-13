#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A Flyway migration added to main LATER must carry a HIGHER version than every one before it.

Why this exists
----------------
security-scanner-service was in CrashLoopBackOff for 4+ hours (issue #5628):
`V4__drop_security_outbox.sql`'s own PR (#4940) merged AFTER `V5__create_ict_incidents.sql`'s PR
(#4939) had already deployed and applied V5 to the live database. Flyway's default
`validateOnMigrate` refuses to boot once a lower-numbered migration than the highest already
applied shows up on the classpath — "Detected resolved migration not applied to database: 4" —
and there is no error at merge time, no error in either PR's own CI (each ran green against ITS
OWN base, per this repo's documented "PR green is about the base, not main" trap), only a crashed
pod hours later.

The set {2, 3, 4, 5} is not, by itself, a defect: sorted version numbers with no gaps look
completely fine as a static invariant, which is why no existing gate catches this shape. The
actual defect is ORDER — file V4 reached `main` chronologically AFTER file V5. Two competing PRs
racing for the next version number is exactly the class of collision this repo already guards for
API-contract versions and the release manifest; Flyway versions had no equivalent guard.

WHAT IT CHECKS
--------------
For each `openbank-*/src/main/resources/db/migration/V<N>__*.sql`, find the commit that FIRST
added that file to `origin/main`'s history (`git log --diff-filter=A`). Sort each service's
migrations by that commit's position in main's history (earliest first). The version numbers in
that order must be strictly increasing — a migration that reached main later must never carry a
version number lower than one that reached main earlier.

This is a DETECT-FAST gate, not a prevention: it runs on push to main (ci.yml's `push: [main]`
trigger), so two PRs racing for the same next-version slot can both still merge green against
their own stale bases — nothing pre-merge can see a sibling PR's future content. What this buys is
the alarm firing within minutes of the SECOND merge landing, on main itself, instead of being
found by a crashed pod hours or days later. The fix differs by WHEN it is caught: renumbering is
only safe while the offending file is still open in its own PR, not yet on main (once it reaches
main, check-db-migration.py's own db-migration-gate blocks renaming it — see
KNOWN_VIOLATIONS below for the alternative: `QUARKUS_FLYWAY_OUT_OF_ORDER=true`).

WHAT IT DELIBERATELY DOES NOT CHECK
------------------------------------
Whether a migration has actually been applied to any real database (no cluster access from CI) —
this is a git-history proxy for that fact, not a replacement for it. A repository history
rewrite (squash-merge changes each commit's SHA but preserves file-introduction ORDER via
`git log`'s default topological traversal, which is what this reads) does not defeat the check;
an actual `git rebase`/history-edit that reorders commits could, which is the same blind spot
every other order-sensitive gate in this repo already has.

PRE-MERGE MODE (--base, gate flyway-version-above-base)
----------------------------------------------------
The paragraph above was true when it was written and stopped being the whole truth with the
merge train: a carrier runs full PR CI on a tree built on the CURRENT main, and ci.yml resolves
PR_DIFF_BASE to the merge-base as it is now. So a PR/carrier CAN see what main already holds, and
the #5628 shape becomes decidable before the merge: every migration file the diff ADDS against
that base must carry a version strictly greater than the highest version that service already
has on the base tree, and the added ones must be strictly increasing in INTRODUCTION order — the
order of the commits that first added them (`git log --reverse base..HEAD`), which in a carrier is
member order, i.e. the order the squash merges will land on main. A version set like {51, 52}
introduced as V52 then V51 fails, because main would receive V52 first. A lower or equal number fails, naming the file and the base max to renumber above. Exempt: repeatable
`R__` migrations (no version), renames of a file already on the base (not a new migration; the
db-migration-gate owns that), a path listed in KNOWN_VIOLATIONS, and a service that legitimately
enables out-of-order (`quarkus.flyway.out-of-order: true` in its application.yaml, or
QUARKUS_FLYWAY_OUT_OF_ORDER="true" on its gitops container). Versions are compared numerically
per Flyway's own rule (`_` separates parts, so V1_2 is 1.2; trailing zero parts are equal).

The two modes are complementary, not redundant: this one prevents on PRs and carriers; the
history mode still catches whatever reaches main by any other route.

Usage:  check-flyway-version-commit-order.py [--enforce] [--selftest]
        check-flyway-version-commit-order.py --base "$PR_DIFF_BASE" [--enforce]
Advisory by default (prints ::warning, exits 0) per the repo convention; --enforce fails the build.
"""

from __future__ import annotations

import argparse
import os
import pathlib
import re
import subprocess
import sys
import tempfile

import gatelib

REPO = pathlib.Path(__file__).resolve().parents[2]
VERSION_RE = re.compile(r"^V(\d+)__.*\.sql$")

# Known violations that predate this gate, each already fixed with `out-of-order: true` (renaming
# is not an option once a migration has reached main — check-db-migration.py's db-migration-gate
# deliberately treats a rename of an already-committed migration as "editing its identity" and
# blocks it, since it cannot know from git alone whether that file was ever applied to a live
# database). Checked BOTH ways, same idiom as check-kafka-acl-coverage.py's KNOWN_GAPS: an entry
# that stops reproducing is itself reported, so this list can only shrink.
KNOWN_VIOLATIONS: dict[str, str] = {
    "openbank-risk-engine/src/main/resources/db/migration/V7__risk_limit_outbox.sql":
        "#11549 and #11722 merged hours apart (2026-10-01/02) with V7/V8 picked in parallel; "
        "no database had applied either (sandbox pod: schema at 6), so every environment "
        "applies V7 before V8 and no out-of-order flag is needed. Renaming instead would edit "
        "a committed migration, which db-migration-gate forbids.",
    "openbank-security-scanner/src/main/resources/db/migration/V4__drop_security_outbox.sql":
        "issue #5628 / PR #5630 — QUARKUS_FLYWAY_OUT_OF_ORDER=true set in gitops.",
    "openbank-campaign-service/src/main/resources/db/migration/V13__campaign_decision_graph.sql":
        "V15 (Stories) deployed before the additive graph migrations V13/V14; "
        "QUARKUS_FLYWAY_OUT_OF_ORDER=true set in components/campaign/campaign-service.yaml, "
        "with its own note to remove once all environments have recorded V13/V14.",
    "openbank-treasury-service/src/main/resources/db/migration/V10__nostro_statement_opening_date.sql":
        "#11113 landed V10 after #11121 had put V11 on main (2026-09-29). Measured before "
        "baselining: the sandbox openbank_treasury flyway_schema_history ends at V9, so NO "
        "database has applied V11 without V10 and the next deploy applies V10 then V11 in order. "
        "No out-of-order flag is needed; renaming is blocked by db-migration-gate.",
    "openbank-lending-service/src/main/resources/db/migration/V26__provisioning_cycle_attempts.sql":
        "#12315 landed V26 on main (2026-10-16) after #12769 had put V27 there (2026-10-15); "
        "renaming is blocked by db-migration-gate. QUARKUS_FLYWAY_OUT_OF_ORDER=true set in "
        "components/lending/lending-service.yaml (campaign pattern), with its own note to remove "
        "once every environment has recorded V26.",
}


def migration_files(root: pathlib.Path) -> list[tuple[pathlib.Path, int]]:
    out = []
    for svc_dir in sorted(root.glob("openbank-*")):
        mig_dir = svc_dir / "src" / "main" / "resources" / "db" / "migration"
        if not mig_dir.is_dir():
            continue
        for f in sorted(mig_dir.glob("V*.sql")):
            m = VERSION_RE.match(f.name)
            if m:
                out.append((f, int(m.group(1))))
    return out


def duplicate_versions(files_by_service: dict[str, list[tuple[pathlib.Path, int]]]) -> list[str]:
    """Two migrations sharing one version inside one service — always fatal, never baselined.

    This is a DIFFERENT defect from the out-of-order shape the rest of this gate measures, and
    the remedy is different too. `QUARKUS_FLYWAY_OUT_OF_ORDER=true` permits applying a LOWER
    version after a higher one has been applied; it does nothing about two files CLAIMING the
    same version, because Flyway keys its schema history by version and refuses to resolve the
    set at all — `FlywayException: Found more than one migration with version N`. The service
    then does not boot, so there is no partial state and no baseline that could make it
    acceptable. The only fix is to renumber, and renumbering is safe exactly because the
    collision prevented application: no checksum exists in any schema history to invalidate.

    Measured 2026-09-06: notification-service carried V14__synthetic_outbox_taint.sql (#6731)
    and V14__notification_deduplication_key.sql (#8334) — merged 13 days apart, from branches
    that never saw each other. Git reports no conflict for two differently-named files, so
    nothing before this said a word.
    """
    out = []
    for service, files in sorted(files_by_service.items()):
        by_version: dict[int, list[str]] = {}
        for path, version in files:
            by_version.setdefault(version, []).append(path.name)
        for version, names in sorted(by_version.items()):
            if len(names) > 1:
                out.append(
                    f"::error::{service}: {len(names)} migrations claim version {version} "
                    f"({', '.join(sorted(names))}). Flyway keys its schema history by version and "
                    f"refuses the whole set — 'Found more than one migration with version "
                    f"{version}' — so the service does not boot. Renumber the one that reached "
                    f"main LAST to the next free version; QUARKUS_FLYWAY_OUT_OF_ORDER does not "
                    f"help here and no KNOWN_VIOLATIONS entry can excuse it.",
                )
    return out


def first_commit_order(paths: list[pathlib.Path]) -> tuple[dict[pathlib.Path, int], str]:
    """{path: position in origin/main's history, lower = earlier} for the commit that first
    ADDED each path (git log --diff-filter=A, oldest add if a path was ever removed+re-added).

    One `git log --name-status` pass over the whole migration-file pathspec, not one subprocess
    per file (350 of them, ~55s) -- a single rev-list plus a single name-status scan does the
    same job in a couple of seconds.
    """
    order: dict[pathlib.Path, int] = {}
    # Resolve the mainline through several candidates, because CI does not have the one a
    # developer's checkout does. `actions/checkout` fetches with a narrow refspec, so
    # `refs/remotes/origin/main` frequently does NOT exist on a PR run even at fetch-depth: 0 --
    # `git fetch origin main` there updates FETCH_HEAD and nothing else. The first version of this
    # function caught the resulting CalledProcessError and returned an EMPTY map, which made the
    # whole gate a silent no-op: no order, therefore no pairs to compare, therefore no violations,
    # therefore green. It was only visible because the KNOWN_VIOLATIONS both-ways check then
    # reported every baseline entry as stale -- the ratchet catching the checker, which is the
    # single reason that idiom is worth its cost.
    # HEAD is never a candidate: on a PR run it is the merge commit, so `rev-list HEAD`
    # includes the branch's own commits and the gate stops measuring "order on main" and
    # starts measuring "order including this PR" -- a different question, answered
    # confidently.
    #
    # The mainline is FETCHED and its DEPTH is checked. Both matter, and the second one is
    # what the first two attempts at this function missed.
    #
    # The gates shard checks out at fetch-depth: 1 (ci.yml says so in its own comment). On a
    # shallow repo `git log --diff-filter=A` reports every file as ADDED at the shallow
    # boundary commit, because that grafted root is where history appears to begin. So all 355
    # migrations resolved to ONE position, the per-service sort fell through to its version
    # tiebreak, every service looked monotonic, and the gate reported zero violations while
    # printing a healthy "355 migrations ordered". Measured: CI resolved
    # `FETCH_HEAD@15dd7273d (3 commits)` and found nothing, where a full local history finds
    # two — campaign V15 at rev-list position 4094 against V13 at 4167, security-scanner V5 at
    # 4382 against V4 at 4476.
    #
    # A mainline shorter than the corpus it must order cannot order it. That is checkable, so
    # it is checked, rather than trusted.
    if subprocess.run(["git", "rev-parse", "--is-shallow-repository"], cwd=REPO,
                      capture_output=True, text=True, check=False).stdout.strip() == "true":
        # Deepen in place rather than requiring fetch-depth: 0 on the shard — 60 other gates
        # do not need full history and should not pay for it.
        for args in (["--unshallow"], ["--depth=2147483647"]):
            if subprocess.run(["git", "fetch", "--quiet", *args, "origin", "main"], cwd=REPO,
                              capture_output=True, text=True, check=False).returncode == 0:
                break
    else:
        subprocess.run(["git", "fetch", "--quiet", "origin", "main"],
                       cwd=REPO, capture_output=True, text=True, check=False)

    # Every candidate is evaluated and the LONGEST wins, never the first that answers: a
    # truncated FETCH_HEAD is a plausible-looking answer that silently changes the question.
    revs: list[str] = []
    mainline = "unresolved"
    provenance = "unresolved"
    for ref in ("FETCH_HEAD", "origin/main", "main"):
        try:
            candidate = subprocess.run(
                ["git", "rev-list", "--reverse", ref],
                cwd=REPO, capture_output=True, text=True, check=True,
            ).stdout.splitlines()
        except subprocess.CalledProcessError:
            continue
        if len(candidate) > len(revs):
            revs, mainline = candidate, ref
    position = {sha: i for i, sha in enumerate(revs)}
    if revs:
        provenance = f"{mainline}@{revs[-1][:9]} ({len(revs)} commits)"

    # The depth guard. A history with fewer commits than there are migrations cannot have
    # introduced them one at a time, so it is truncated whatever it claims to be.
    if not paths:
        return order, provenance
    if len(revs) < len(paths):
        return {}, f"{provenance} — TOO SHALLOW for {len(paths)} migrations"

    wanted = {str(p.relative_to(REPO)) for p in paths}
    try:
        # Deliberately NOT --follow: its similarity-based rename detection produced a false
        # match for document-service's V2 (attributed to an unrelated infra commit whose diff
        # happened to look similar), placing it chronologically before V1 and firing a false
        # violation despite flyway_schema_history confirming both applied in the correct
        # 1-then-2 order. A plain add-commit lookup is exact for the case this gate cares about
        # (two files landing as siblings in one PR resolve to the identical commit, which the
        # stable sort in find_violations then orders by filename -- V1 before V2).
        # Traverse the same commit the positions came from. A concurrent fetch can change
        # FETCH_HEAD or origin/main after rev-list. On a PR run
        # actions/checkout puts HEAD on the merge commit, so a HEAD traversal walks both parents
        # and can attribute a file's "add" to a commit that is not on the mainline at all --
        # while the positions are mainline-only. The two disagreed silently: CI found the order
        # monotonic and reported zero violations where a local run found two, and again only the
        # KNOWN_VIOLATIONS both-ways check made it visible (every baseline entry read as stale).
        # Same failure family as the empty-map bug above: the gate ran, and measured the wrong
        # history.
        log = subprocess.run(
            [
                "git", "log", "--name-status", "--diff-filter=A", "--format=commit %H",
                revs[-1], "--", "**/db/migration/V*.sql",
            ],
            cwd=REPO, capture_output=True, text=True, check=True,
        ).stdout.splitlines()
    except subprocess.CalledProcessError as error:
        return order, f"{provenance} — migration history scan exited {error.returncode}"

    # Newest-first traversal: the LAST (oldest) commit that added a given path wins, so a later
    # match for the same path must not overwrite an earlier one already recorded.
    current_sha = None
    seen: dict[str, str] = {}
    for line in log:
        if line.startswith("commit "):
            current_sha = line.removeprefix("commit ")
            continue
        if not line.startswith("A\t") or current_sha is None:
            continue
        rel = line[2:]
        if rel in wanted:
            seen[rel] = current_sha  # overwritten by each older match as traversal continues

    for path in paths:
        rel = str(path.relative_to(REPO))
        sha = seen.get(rel)
        if sha in position:
            order[path] = position[sha]
    return order, provenance


def find_violations(
    files_by_service: dict[str, list[tuple[pathlib.Path, int]]],
    order: dict[pathlib.Path, int],
) -> tuple[list[str], set[str]]:
    findings = []
    used_baseline: set[str] = set()
    for service, files in files_by_service.items():
        with_order = [(order[p], v, p) for p, v in files if p in order]
        with_order.sort()  # by commit position: earliest-added first
        prev_version = None
        prev_path = None
        for _, version, path in with_order:
            if prev_version is not None and version <= prev_version:
                key = str(path.relative_to(REPO))
                if key in KNOWN_VIOLATIONS:
                    used_baseline.add(key)
                else:
                    findings.append(
                        f"::error file={path.relative_to(REPO)}::{service}: {path.name} "
                        f"(version {version}) reached main AFTER {prev_path.name} (version "
                        f"{prev_version}) but carries a lower-or-equal version number. Flyway "
                        f"will refuse to apply it once {prev_path.name} or later is already "
                        f"deployed — 'Detected resolved migration not applied to database: "
                        f"{version}' — and crash the service on every boot (issue #5628). If "
                        f"this migration is STILL OPEN in a PR (not yet merged to main), "
                        f"renumber it to the next free version instead. If it has ALREADY "
                        f"reached main, renumbering is blocked by check-db-migration.py's "
                        f"db-migration-gate (renaming an already-committed migration is treated "
                        f"as editing it) — set QUARKUS_FLYWAY_OUT_OF_ORDER=true in that "
                        f"service's gitops Deployment env instead (see "
                        f"components/campaign/campaign-service.yaml for the pattern), then add "
                        f"an entry to this script's KNOWN_VIOLATIONS.",
                    )
            prev_version = version
            prev_path = path
    return findings, used_baseline


# ---------------------------------------------------------------------------------------------
# Pre-merge mode
# ---------------------------------------------------------------------------------------------
MIGRATION_DIR = "src/main/resources/db/migration"
FULL_VERSION_RE = re.compile(r"^V(\d+(?:[._]\d+)*)__.+\.sql$")


def parse_version(name: str) -> tuple[int, ...] | None:
    """Flyway version of a versioned migration file name, numerically comparable; None for a
    repeatable (R__), an undo (U) or anything that is not a versioned migration."""
    m = FULL_VERSION_RE.match(name)
    if not m:
        return None
    parts = [int(x) for x in re.split(r"[._]", m.group(1))]
    while len(parts) > 1 and parts[-1] == 0:  # Flyway: 1.0 == 1
        parts.pop()
    return tuple(parts)


def fmt_version(v: tuple[int, ...]) -> str:
    return ".".join(str(x) for x in v)


def _git(root: pathlib.Path, *args: str) -> str:
    return subprocess.run(["git", *args], cwd=root, capture_output=True, text=True,
                          check=True).stdout


def added_migrations(root: pathlib.Path, base: str) -> dict[str, list[str]]:
    """{service: [repo-relative paths]} of versioned migrations ADDED by base..HEAD, in
    INTRODUCTION ORDER — the order of the commits that first added them, oldest first (within one
    commit, by version). A rename of a file already on the base reports as R, not A, and is
    deliberately not returned.

    The order is the point. In a merge-train carrier each member is its own commit and lands on
    main as its own squash merge in that order, so "V52 then V51" across two members is the #5628
    shape on main even though the SET {51, 52} looks fine; sorting by version would hide it.
    """
    pathspec = f"openbank-*/{MIGRATION_DIR}/*"
    net_added: set[str] = set()
    diff = _git(root, "diff", "--name-status", "-M", "--diff-filter=AR", base, "HEAD", "--",
                pathspec)
    for line in diff.splitlines():
        fields = line.split("\t")
        if fields and fields[0].startswith("A"):
            net_added.add(fields[-1])
    # Introduction order: first commit (oldest first) that added each net-added path.
    position: dict[str, int] = {}
    log = _git(root, "log", "--reverse", "--diff-filter=A", "--name-only", "--format=format:commit",
               f"{base}..HEAD", "--", pathspec)
    commit_idx = -1
    for line in log.splitlines():
        if line == "commit":
            commit_idx += 1
        elif line and line in net_added and line not in position:
            position[line] = commit_idx
    out: dict[str, list[str]] = {}
    ordered = sorted(net_added, key=lambda r: (
        position.get(r, commit_idx + 1),
        parse_version(pathlib.PurePosixPath(r).name) or (),
        r,
    ))
    for rel in ordered:
        if parse_version(pathlib.PurePosixPath(rel).name) is None:
            continue  # R__ repeatables and anything unversioned
        out.setdefault(rel.split("/", 1)[0], []).append(rel)
    return out


def base_max_versions(root: pathlib.Path, base: str) -> dict[str, tuple[tuple[int, ...], str]]:
    """{service: (highest version, file name)} over the BASE tree's versioned migrations."""
    out: dict[str, tuple[tuple[int, ...], str]] = {}
    listing = _git(root, "ls-tree", "-r", "--name-only", base, "--", ".")
    for rel in listing.splitlines():
        parts = rel.split("/")
        if len(parts) < 2 or not parts[0].startswith("openbank-"):
            continue
        if "/".join(parts[1:-1]) != MIGRATION_DIR:
            continue
        v = parse_version(parts[-1])
        if v is None:
            continue
        if parts[0] not in out or v > out[parts[0]][0]:
            out[parts[0]] = (v, parts[-1])
    return out


def _truthy(v: object) -> bool:
    return v is True or (isinstance(v, str) and v.strip().lower() == "true")


def out_of_order_services(root: pathlib.Path) -> dict[str, str]:
    """{service: where} for every service that enables Flyway out-of-order, read from the HEAD
    tree (a PR that turns it on in the same change is legitimately covered by it)."""
    found: dict[str, str] = {}
    for app in sorted(root.glob("openbank-*/src/main/resources/application.yaml")):
        try:
            data = gatelib.load_yaml(app) or {}
        except Exception:  # noqa: BLE001 — a malformed yaml is another gate's finding
            continue
        if not isinstance(data, dict):
            continue
        fly = (data.get("quarkus") or {}).get("flyway") if isinstance(data.get("quarkus"), dict) else None
        if (isinstance(fly, dict) and _truthy(fly.get("out-of-order"))) or \
                _truthy(data.get("quarkus.flyway.out-of-order")):
            found[app.relative_to(root).parts[0]] = str(app.relative_to(root))
    gitops = root / "openbank-infra" / "gitops"
    for f in sorted(gitops.rglob("*.yaml")) if gitops.is_dir() else []:
        try:
            text = f.read_text(errors="replace")
        except OSError:
            continue
        if "QUARKUS_FLYWAY_OUT_OF_ORDER" not in text:
            continue
        try:
            docs = gatelib.loads_all(text)
        except Exception:  # noqa: BLE001
            continue
        for doc in docs:
            spec = ((doc or {}).get("spec") or {}) if isinstance(doc, dict) else {}
            pod = ((spec.get("template") or {}).get("spec") or {}) if isinstance(spec, dict) else {}
            for c in (pod.get("containers") or []) if isinstance(pod, dict) else []:
                env = {e.get("name"): e.get("value") for e in (c.get("env") or [])
                       if isinstance(e, dict)}
                if not _truthy(env.get("QUARKUS_FLYWAY_OUT_OF_ORDER")):
                    continue
                repo = str(c.get("image", "")).split("@")[0].rsplit("/", 1)[-1].split(":")[0]
                if repo.startswith("openbank-"):
                    found.setdefault(repo, str(f.relative_to(root)))
    return found


def pre_merge_findings(
    added: dict[str, list[str]],
    base_max: dict[str, tuple[tuple[int, ...], str]],
    out_of_order: dict[str, str],
) -> tuple[list[str], set[str], list[str]]:
    """(errors, baselined KNOWN_VIOLATIONS keys hit, notices)."""
    findings: list[str] = []
    used: set[str] = set()
    notices: list[str] = []
    for service, paths in sorted(added.items()):
        if service in out_of_order:
            notices.append(f"::notice::{service}: {len(paths)} added migration(s) not order-checked "
                           f"— Flyway out-of-order is enabled ({out_of_order[service]}).")
            continue
        floor = base_max.get(service)
        # `paths` arrives in INTRODUCTION order (added_migrations); never re-sort it by version,
        # or the strictly-increasing check below collapses to a duplicate check.
        parsed = ((parse_version(pathlib.PurePosixPath(p).name), p) for p in paths)
        versioned = [(v, p) for v, p in parsed if v is not None]
        prev: tuple[tuple[int, ...], str] | None = None  # highest version introduced so far
        for v, rel in versioned:
            name = pathlib.PurePosixPath(rel).name
            if rel in KNOWN_VIOLATIONS:
                used.add(rel)
                if prev is None or v > prev[0]:
                    prev = (v, name)
                continue
            if floor is not None and v <= floor[0]:
                findings.append(
                    f"::error file={rel}::{service}: {name} (version {fmt_version(v)}) is not "
                    f"above the highest migration the base already holds, {floor[1]} (version "
                    f"{fmt_version(floor[0])}). Landing it would put a lower-or-equal version "
                    f"after a higher one has merged, and Flyway's validateOnMigrate then refuses "
                    f"to boot ('Detected resolved migration not applied to database', #5628). "
                    f"Renumber it above main's max: V{floor[0][0] + 1}__... (re-read main's "
                    f"max after every rebase).")
            elif prev is not None and v <= prev[0]:
                findings.append(
                    f"::error file={rel}::{service}: {name} (version {fmt_version(v)}) is added "
                    f"AFTER {prev[1]} (version {fmt_version(prev[0])}) in this change's commit "
                    f"order but is not higher. In a merge-train carrier each member lands as its "
                    f"own squash merge in this order, so main would apply them out of order "
                    f"(#5628). Added migrations must be strictly increasing in introduction "
                    f"order; renumber {name} above main's max and above every migration added "
                    f"before it.")
            if prev is None or v > prev[0]:
                prev = (v, name)
    return findings, used, notices


def run_pre_merge(root: pathlib.Path, base: str, enforce: bool) -> int:
    if not base:
        if os.environ.get("GITHUB_EVENT_NAME", "") == "push":
            print("flyway-version-above-base: push to main — nothing left to block.")
            gatelib.subjects(len(migration_files(root)), "migrations on main")
            return 0
        print("::error::PR_DIFF_BASE is empty but this gate requires it — refusing to run "
              "vacuously.")
        return 2
    try:
        base_sha = _git(root, "rev-parse", "--verify", f"{base}^{{commit}}").strip()
        added = added_migrations(root, base_sha)
        base_max = base_max_versions(root, base_sha)
    except subprocess.CalledProcessError as e:
        print(f"::error::could not read base {base!r}: {e.stderr.strip()} — refusing to report "
              f"clean about a diff it could not compute.")
        return 2
    if not base_max:
        print(f"::error::the base tree {base_sha[:9]} holds no versioned migrations at all — "
              f"that is a wrong base, not a clean result.")
        gatelib.subjects(0, "services with migrations on base")
        return 2
    ooo = out_of_order_services(root)
    findings, _used, notices = pre_merge_findings(added, base_max, ooo)
    for line in notices:
        print(line)
    for line in findings:
        print(line if enforce else line.replace("::error", "::warning", 1))
    n_added = sum(len(v) for v in added.values())
    gatelib.subjects(len(base_max), "services' base max version resolved")
    print(f"flyway-version-above-base: base {base_sha[:9]}, {n_added} added versioned "
          f"migration(s) in {len(added)} service(s), out-of-order services: "
          f"{', '.join(sorted(ooo)) or 'none'} — "
          f"{'clean.' if not findings else f'{len(findings)} finding(s) above.'}")
    return 1 if findings and enforce else 0


def selftest_mainline_snapshot() -> int:
    from unittest.mock import patch

    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)
        run = subprocess.run

        def git(*args: str) -> str:
            return run(["git", *args], cwd=root, capture_output=True, text=True, check=True).stdout.strip()

        git("init", "-q", "--initial-branch=main")
        git("config", "user.name", "Flyway gate fixture")
        git("config", "user.email", "fixture@example.invalid")
        git("config", "commit.gpgsign", "false")
        git("commit", "-q", "--allow-empty", "-m", "base")
        base = git("rev-parse", "HEAD")
        migration = root / "openbank-example/src/main/resources/db/migration/V1__init.sql"
        migration.parent.mkdir(parents=True)
        migration.write_text("-- fixture\n")
        git("add", str(migration))
        git("commit", "-q", "-m", "add migration")
        tip = git("rev-parse", "HEAD")
        git("remote", "add", "origin", ".")

        def move_fetch_head(command, **kwargs):
            if command[:2] == ["git", "log"]:
                (root / ".git" / "FETCH_HEAD").write_text(base + "\n")
            return run(command, **kwargs)

        with patch.object(sys.modules[__name__], "REPO", root), patch.object(
            subprocess, "run", side_effect=move_fetch_head
        ):
            order, provenance = first_commit_order([migration])

    if order != {migration: 1} or not provenance.startswith(f"FETCH_HEAD@{tip[:9]}"):
        print(f"selftest FAIL (mainline snapshot): expected the migration from {tip[:9]}, got {order} ({provenance})")
        return 1
    print("selftest OK (mainline snapshot): changing FETCH_HEAD after rev-list preserves migration order.")
    return 0


def selftest_pre_merge() -> int:
    """Real git repo, real diff: every verdict is reached through added_migrations /
    base_max_versions / out_of_order_services, not by handing the comparator a fixture."""
    known = next(iter(KNOWN_VIOLATIONS))
    known_svc = known.split("/", 1)[0]
    with tempfile.TemporaryDirectory() as td:
        root = pathlib.Path(td)
        env = gatelib.hermetic_git_env(dict(os.environ))

        def git(*a: str) -> None:
            subprocess.run(["git", *a], cwd=root, check=True, capture_output=True, env=env)

        def write(rel: str, body: str = "select 1;\n") -> None:
            p = root / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(body)

        def mig(svc: str, name: str) -> str:
            return f"{svc}/{MIGRATION_DIR}/{name}"

        git("init", "-q", "-b", "main")
        git("config", "user.email", "t@example.invalid")
        git("config", "user.name", "t")
        git("config", "commit.gpgsign", "false")
        svcs = ["openbank-lower", "openbank-equal", "openbank-higher", "openbank-ooo",
                "openbank-ooo-gitops", "openbank-rep", "openbank-ren", "openbank-multi",
                "openbank-dotted", "openbank-dupe", "openbank-order", known_svc]
        for svc in svcs:
            write(mig(svc, "V1__a.sql"), f"-- {svc} 1\n")
            write(mig(svc, "V50__b.sql"), f"-- {svc} 50 unique body {svc}\n" * 5)
        write("openbank-ooo/src/main/resources/application.yaml",
              "quarkus:\n  flyway:\n    out-of-order: true\n")
        write("openbank-infra/gitops/components/x/ooo.yaml",
              "apiVersion: apps/v1\nkind: Deployment\nmetadata: {name: ooo-gitops}\nspec:\n"
              "  template:\n    spec:\n      containers:\n      - name: app\n"
              "        image: reg.example/openbank-ooo-gitops:sandbox-abc\n        env:\n"
              "        - name: QUARKUS_FLYWAY_OUT_OF_ORDER\n          value: \"true\"\n")
        git("add", "-A")
        git("commit", "-q", "-m", "base")
        base = subprocess.run(["git", "rev-parse", "HEAD"], cwd=root, capture_output=True,
                              text=True, check=True, env=env).stdout.strip()
        write(mig("openbank-lower", "V49__late.sql"))
        write(mig("openbank-equal", "V50__clash.sql"), "-- different\n")
        write(mig("openbank-higher", "V51__ok.sql"))
        write(mig("openbank-ooo", "V2__late_but_allowed.sql"))
        write(mig("openbank-ooo-gitops", "V3__late_but_allowed.sql"))
        write(mig("openbank-rep", "R__view.sql"))
        git("mv", mig("openbank-ren", "V50__b.sql"), mig("openbank-ren", "V50__b_renamed.sql"))
        write(mig("openbank-multi", "V51__x.sql"))
        write(mig("openbank-multi", "V52__y.sql"))
        write(mig("openbank-dotted", "V50_1__z.sql"))
        write(mig("openbank-dotted", "V50_0__zz.sql"))  # 50.0 == 50 → must fail
        write(mig("openbank-dupe", "V51__p.sql"))
        write(mig("openbank-dupe", "V51_0__q.sql"))     # 51.0 == 51 → sibling clash
        write(known, "-- baselined\n")
        git("add", "-A")
        git("commit", "-q", "-m", "head")
        # Carrier member order: one commit adds V52, a LATER commit adds V51. The set is fine;
        # the order is the #5628 shape once the squash merges land on main.
        write(mig("openbank-order", "V52__first_member.sql"))
        git("add", "-A")
        git("commit", "-q", "-m", "member 1")
        write(mig("openbank-order", "V51__second_member.sql"))
        git("add", "-A")
        git("commit", "-q", "-m", "member 2")

        added = added_migrations(root, base)
        base_max = base_max_versions(root, base)
        ooo = out_of_order_services(root)
        findings, used, _ = pre_merge_findings(added, base_max, ooo)

    def flagged(fname: str) -> bool:
        return any(f"/{fname}::" in f for f in findings)  # the culprit is the file= target

    expect_flag = {"V49__late.sql": "lower than base max", "V50__clash.sql": "equal to base max",
                   "V50_0__zz.sql": "dotted version equal to base max",
                   "V51__p.sql": "second of two added migrations sharing version 51 (51.0 sorts first)",
                   "V51__second_member.sql": "V51 introduced in a commit AFTER V52's"}
    expect_pass = {"V51__ok.sql": "higher than base max",
                   "V2__late_but_allowed.sql": "out-of-order via application.yaml",
                   "V3__late_but_allowed.sql": "out-of-order via gitops env",
                   "V51__x.sql": "first of an increasing pair", "V52__y.sql": "second of the pair",
                   "V52__first_member.sql": "first-introduced member",
                   "V50_1__z.sql": "dotted version above base max"}
    bad = [f"NOT flagged: {n} ({why})" for n, why in expect_flag.items() if not flagged(n)]
    bad += [f"wrongly flagged: {n} ({why})" for n, why in expect_pass.items() if flagged(n)]
    if any("R__view.sql" in p for ps in added.values() for p in ps):
        bad.append("a repeatable R__ migration was treated as versioned")
    if "openbank-ren" in added:
        bad.append(f"a rename was treated as an added migration: {added['openbank-ren']}")
    if known not in used or flagged(pathlib.PurePosixPath(known).name):
        bad.append("a KNOWN_VIOLATIONS path was not recognised as baselined")
    if set(ooo) != {"openbank-ooo", "openbank-ooo-gitops"}:
        bad.append(f"out-of-order detection read {sorted(ooo)}")
    if len(findings) != len(expect_flag):
        bad.append(f"expected exactly {len(expect_flag)} findings, got {len(findings)}: {findings}")
    if any("renumber" not in f.lower() for f in findings):
        bad.append("a finding does not tell the author to renumber")
    if bad:
        print("selftest FAIL (pre-merge):\n  " + "\n  ".join(bad))
        return 1
    print("selftest OK (pre-merge): flags lower, equal, dotted-equal and sibling-equal added "
          "versions and a V51 introduced after V52; passes higher, dotted-higher, increasing pairs, out-of-order services "
          "(application.yaml and gitops), repeatables, renames and a KNOWN_VIOLATIONS path.")
    return 0


def selftest() -> int:
    p_early = REPO / "openbank-fake-service" / "V5__a.sql"
    p_late = REPO / "openbank-fake-service" / "V4__b.sql"
    violations, used = find_violations(
        {"svc": [(p_early, 5), (p_late, 4)]},
        {p_early: 0, p_late: 1},  # p_late reached main AFTER p_early (higher position)
    )
    if len(violations) != 1 or used:
        print(f"selftest FAIL: expected 1 unbaselined violation for the #5628 shape, "
              f"got {len(violations)} (baseline hits: {used})")
        return 1
    ok_violations, _ = find_violations(
        {"svc": [(p_early, 4), (p_late, 5)]},
        {p_early: 0, p_late: 1},  # correctly increasing version in commit order
    )
    if ok_violations:
        print(f"selftest FAIL: monotonically increasing versions wrongly flagged: {ok_violations}")
        return 1
    # A path matching a KNOWN_VIOLATIONS key must be counted as baselined, not raised again.
    baselined_path = REPO / next(iter(KNOWN_VIOLATIONS))
    p_before = REPO / "openbank-fake-service-2" / "V1__x.sql"
    baseline_violations, baseline_used = find_violations(
        {"svc": [(p_before, 99), (baselined_path, 1)]},
        {p_before: 0, baselined_path: 1},
    )
    if baseline_violations or not baseline_used:
        print(f"selftest FAIL: a KNOWN_VIOLATIONS entry was not recognised as baselined "
              f"(findings={baseline_violations}, used={baseline_used}).")
        return 1
    # Duplicate versions inside one service: fatal, and NOT excusable by KNOWN_VIOLATIONS. The
    # negative case matters as much — two services may each own a V1 without colliding.
    dup = duplicate_versions({"svc": [(REPO / "openbank-x" / "V14__a.sql", 14),
                                      (REPO / "openbank-x" / "V14__b.sql", 14)]})
    if len(dup) != 1:
        print(f"selftest FAIL: a duplicate version inside one service was not flagged: {dup}")
        return 1
    same_version_two_services = duplicate_versions({
        "svc-a": [(REPO / "openbank-a" / "V1__x.sql", 1)],
        "svc-b": [(REPO / "openbank-b" / "V1__y.sql", 1)],
    })
    if same_version_two_services:
        print(f"selftest FAIL: two services each owning V1 wrongly flagged: "
              f"{same_version_two_services}")
        return 1
    baselined_dup = duplicate_versions({
        "svc": [(REPO / next(iter(KNOWN_VIOLATIONS)), 13),
                (REPO / "openbank-x" / "V13__other.sql", 13)],
    })
    if not baselined_dup:
        print("selftest FAIL: a duplicate version was silenced by KNOWN_VIOLATIONS — it must "
              "not be, because Flyway refuses the set regardless of any gitops flag.")
        return 1
    print("selftest OK: flags the #5628 shape (later commit, lower version), spares "
          "monotonically increasing versions, recognises a baselined KNOWN_VIOLATIONS entry, "
          "and flags a duplicate version that no baseline may excuse.")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--base", default=None,
                    help="pre-merge mode: diff base (PR_DIFF_BASE); empty = refuse on a PR")
    ap.add_argument("--root", default=str(REPO),
                    help="pre-merge mode: repository whose HEAD is judged (default: this repo)")
    args = ap.parse_args()
    if args.selftest:
        return selftest() or selftest_mainline_snapshot() or selftest_pre_merge()
    if args.base is not None:
        return run_pre_merge(pathlib.Path(args.root).resolve(), args.base.strip(), args.enforce)

    all_files = migration_files(REPO)
    order, provenance = first_commit_order([p for p, _ in all_files])

    files_by_service: dict[str, list[tuple[pathlib.Path, int]]] = {}
    for path, version in all_files:
        service = path.relative_to(REPO).parts[0]
        files_by_service.setdefault(service, []).append((path, version))

    if all_files and not order:
        print(f"mainline resolved as: {provenance}")
        # Never report "clean" from a scan that resolved nothing. A gate that cannot see its
        # corpus must say so, not agree with it.
        print("::error::could not obtain a usable history for main, so no migration could be "
              "ordered. Check the resolved-mainline line above for the history depth or scan failure.")
        gatelib.subjects(0, "migrations ordered")
        return 1

    # Duplicate versions first: they are fatal on their own, decidable without history, and
    # not excusable by the baseline the ordering half uses.
    findings = duplicate_versions(files_by_service)
    order_findings, used_baseline = find_violations(files_by_service, order)
    findings += order_findings

    for key in sorted(set(KNOWN_VIOLATIONS) - used_baseline):
        findings.append(
            f"::error::stale KNOWN_VIOLATIONS entry {key} — that migration no longer reproduces "
            f"the out-of-order shape (renumbered, reordered, or removed). Remove it, so the list "
            f"can only shrink.",
        )

    total = sum(len(v) for v in files_by_service.values())
    for line in findings:
        print(line if args.enforce else line.replace("::error", "::warning", 1))
    # Count what was actually ORDERED, not what exists on disk: a scan that found every file
    # and could order none of them is the exact silent-no-op above, and the min_subjects floor
    # should catch it independently of the baseline check.
    gatelib.subjects(len(order), "migrations ordered against mainline history")
    verdict = "clean." if not findings else f"{len(findings)} finding(s) above."
    print(f"mainline resolved as: {provenance}")
    print(f"check-flyway-version-commit-order: {total} migration(s) across "
          f"{len(files_by_service)} service(s) checked, {len(KNOWN_VIOLATIONS)} known baseline "
          f"entr{'y' if len(KNOWN_VIOLATIONS) == 1 else 'ies'} — {verdict}")
    return 1 if findings and args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
