#!/usr/bin/env python3
"""db-migration gate (rules.yaml: change_requirements.db_change, ADR-0144 graduation).

Discharges the two things `db_change.require` asks of a PR that touches a Flyway migration:

  1. "new Flyway migration (forward)" — an ALREADY-COMMITTED migration must not be edited.
     Flyway checksums the whole file, comments included, so any edit to a migration that has
     been applied to a live DB fails startup with `checksum mismatch`. Forward-only, always:
     add V<n+1>, never touch V<n>.

  2. "rollback note in PR" — an ADDED migration must say how to undo itself.

An added integer-versioned Flyway migration must also exceed its service's maximum at
the tested base commit. Otherwise Flyway's default out-of-order protection prevents it
from applying after a higher version already present on main (#13026).

Where the rollback note lives
-----------------------------
In the migration file, as a `-- Rollback:` comment. `blocked_on` in rules.yaml assumed a
PR-BODY-parsing check, but the established practice is in-file (96 of 214 migrations at the
time of writing, and every recent one), and the file IS part of the PR — so an in-file note
satisfies "rollback note in PR" and is strictly better: it lives next to the migration
forever, where the person actually rolling it back is looking, rather than in a PR body they
would have to go find.

The note may be single-line (`-- Rollback: DROP TABLE foo;`) or span following comment lines:

    -- Rollback:
    --   DROP INDEX IF EXISTS uq_documents_idempotency_key;
    --   ALTER TABLE documents DROP COLUMN IF EXISTS idempotency_key;

Both are accepted. A bare `-- Rollback:` with nothing after it is NOT — a note that says
nothing is worse than no note, because it looks like the box is ticked.

Usage:
    check-db-migration.py --base <sha> [--enforce]

    default    advisory — findings are ::warning annotations, exit 0
    --enforce  findings are ::error annotations, exit 1
"""
from __future__ import annotations

import argparse
import hashlib
import pathlib
import re
import subprocess
import sys

MIGRATION_RE = re.compile(r"/src/main/resources/db/migration/.+\.sql$")
INTEGER_VERSION_RE = re.compile(r"V([0-9]+)__.+\.sql")
MIGRATION_ROOT = "/src/main/resources/db/migration/"

# ClickHouse warehouse migrations (#6253). They are applied ONCE — by the init ConfigMap on an empty
# data dir, or by an operator — and nothing re-applies them (#7645), so an edit to one that already
# ran never reaches the live warehouse: repo and warehouse diverge with no error anywhere. That is
# rule 1's premise exactly, so rule 1 (never edit a committed migration) applies here too. Measured
# on main: V2 and V6 were each edited in a later PR (#2125, #4577) after first merging.
# Rule 2 (rollback note) deliberately does NOT: 0 of 17 ClickHouse migrations carry one, so requiring
# it would be a new convention for that directory, which is a separate decision, not a scope fix.
CLICKHOUSE_MIGRATION_RE = re.compile(r"/src/main/resources/clickhouse/V\d+__[^/]+\.sql$")

# `-- Rollback` / `--Rollback:` / `-- ROLLBACK -` … the marker, however it is punctuated.
ROLLBACK_MARKER_RE = re.compile(r"^\s*--\s*rollback\b[:\s-]*(?P<inline>.*)$", re.IGNORECASE)
COMMENT_LINE_RE = re.compile(r"^\s*--\s?(?P<body>.*)$")


# A migration that ran before its source reached Git. Adding the note would change its Flyway checksum and
# stop the service, so the exact content is pinned here: any other text still needs a note. The rollback
# is in the service docs (04-data.en.md).
APPLIED_BEFORE_GIT = {
    "openbank-factoring-service/src/main/resources/db/migration/V1__init_factoring.sql":
        "a4a41253e54d55c45423b3876c1bef7ec46f257aaa4fdb7386f3c03efbd07fb9",
}


def applied_before_git(path: str, text: str) -> bool:
    return APPLIED_BEFORE_GIT.get(path) == hashlib.sha256(text.encode()).hexdigest()


def git(*args: str) -> str:
    return subprocess.run(
        ["git", *args], check=True, capture_output=True, text=True
    ).stdout


def version_of(path: str) -> "int | None":
    m = re.search(r"/V(\d+)__", path)
    return int(m.group(1)) if m else None


def resolves_a_duplicate_version(base: str, old_path: str, new_path: str) -> bool:
    """True when a rename exists ONLY to undo a duplicate version inside one service.

    The rule this narrows is right about the ordinary case and wrong about this one. Its premise
    is "Flyway checksums an APPLIED migration, so renaming it breaks startup" — but a migration
    whose version collides with another in the same directory can never have been applied:
    Flyway refuses to resolve the set (`Found more than one migration with version N`) and the
    service does not boot. There is no checksum to invalidate, so renumbering is the only fix
    and it is safe. Measured on notification-service 2026-09-06 (two V14s merged 13 days apart).

    Deliberately narrow, so it cannot become a way to edit history in general: the OLD name's
    version must still be claimed by a DIFFERENT migration in the same directory at `base`, the
    new version must be free there, and the file's CONTENT must be untouched by the rename.
    The caller also requires the destination to exceed the service's base maximum: fixing a
    duplicate must not introduce an out-of-order migration below another applied version.
    """
    old_v, new_v = version_of(old_path), version_of(new_path)
    if old_v is None or new_v is None or old_v == new_v:
        return False
    old_dir, new_dir = old_path.rsplit("/", 1)[0], new_path.rsplit("/", 1)[0]
    if old_dir != new_dir:
        return False
    try:
        siblings = git("ls-tree", "--name-only", f"{base}:{old_dir}").splitlines()
    except Exception:
        return False
    others = [n for n in siblings if n != old_path.rsplit("/", 1)[1]]
    collides = any(version_of(f"{old_dir}/{n}") == old_v for n in others)
    free = all(version_of(f"{old_dir}/{n}") != new_v for n in others)
    if not (collides and free):
        return False
    # Content must be identical — a rename that also edits the SQL is an edit, whatever it
    # renames. `git diff` between the two blobs is empty for a pure rename.
    return git("diff", f"{base}:{old_path}", f"HEAD:{new_path}").strip() == ""


def changed_migrations(base: str) -> tuple[list[str], list[str]]:
    """Return (added, modified) migration paths in the diff against `base`."""
    added, modified = [], []
    # --diff-filter distinguishes the two requirements: A -> needs a note, M -> forbidden.
    out = git("diff", "--name-status", "--diff-filter=AMR", base, "HEAD")
    for line in out.splitlines():
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        status, path = parts[0], parts[-1]
        if not MIGRATION_RE.search(path):
            continue
        # A rename (R) of a migration is an edit of its identity — Flyway keys on the version
        # in the filename, so renaming V3 to V4 is not "adding V4", it is rewriting history.
        # The one exception is a rename that UNDOES a duplicate version; see
        # resolves_a_duplicate_version for why the checksum premise does not hold there.
        if status.startswith("R") and len(parts) >= 3 and resolves_a_duplicate_version(
            base, parts[1], parts[-1],
        ) and not added_version_findings(base, [path]):
            print(f"check-db-migration: {path} renumbers a DUPLICATE version — permitted, "
                  f"because a colliding migration cannot have been applied and so has no "
                  f"checksum to invalidate.")
            continue
        if status.startswith("A"):
            added.append(path)
        else:
            modified.append(path)
    return added, modified


def changed_clickhouse_migrations(base: str) -> list[str]:
    """ClickHouse migrations EDITED (modified or renamed) in the diff against `base`.

    Added ones are not returned: a new V<n+1> is the correct shape, and rule 2's rollback note is
    not applied to this directory (see CLICKHOUSE_MIGRATION_RE).
    """
    edited = []
    out = git("diff", "--name-status", "--diff-filter=MR", base, "HEAD")
    for line in out.splitlines():
        parts = line.split("\t")
        if len(parts) >= 2 and CLICKHOUSE_MIGRATION_RE.search(parts[-1]):
            edited.append(parts[-1])
    return edited


def added_version_findings(base: str, added: list[str]) -> list[tuple[str, str]]:
    """Compare new integer versions with one immutable base inventory per service.

    Nested migration directories belong to the same service. Repeatable/non-versioned
    SQL retains its existing rollback-note requirement; unsupported V-prefixed names
    cannot establish an integer maximum and are findings instead of being ignored.
    """
    findings: list[tuple[str, str]] = []
    candidates: dict[str, list[tuple[str, int]]] = {}
    for path in added:
        name = path.rsplit("/", 1)[-1]
        if not name.startswith("V"):
            continue
        match = INTEGER_VERSION_RE.fullmatch(name)
        if not match:
            findings.append((path, "unsupported integer Flyway version in added migration."))
            continue
        root = path.split(MIGRATION_ROOT, 1)[0] + MIGRATION_ROOT
        candidates.setdefault(root, []).append((path, int(match.group(1))))

    for root, new_versions in candidates.items():
        base_versions: list[int] = []
        unknown = False
        for path in git("ls-tree", "-r", "-z", "--name-only", base, "--", root).split("\0"):
            if not MIGRATION_RE.search(path):
                continue
            name = path.rsplit("/", 1)[-1]
            if not name.startswith("V"):
                continue
            match = INTEGER_VERSION_RE.fullmatch(name)
            if not match:
                unknown = True
                findings.append((path, "unsupported integer Flyway version at the tested base; "
                                  "cannot establish this service's maximum."))
            else:
                base_versions.append(int(match.group(1)))
        maximum = max(base_versions, default=None)
        seen: set[int] = set()
        for path, version in new_versions:
            if version in seen:
                findings.append((path, f"duplicate added Flyway version {version} in this service."))
            seen.add(version)
            if not unknown and maximum is not None and version <= maximum:
                findings.append((path, f"New Flyway version {version} must exceed this service's "
                                  f"maximum {maximum} at the tested base commit."))
    return findings


def has_rollback_note(text: str) -> bool:
    """True iff the file carries a `-- Rollback` note with actual content.

    Content may be on the marker line, or on the comment lines that follow it (the multi-line
    form). Blank comment lines between the marker and the content are tolerated; a non-comment
    line ends the note.
    """
    lines = text.splitlines()
    for i, line in enumerate(lines):
        m = ROLLBACK_MARKER_RE.match(line)
        if not m:
            continue
        if m.group("inline").strip():
            return True
        # Multi-line: scan the following comment lines for the first non-empty body.
        for follow in lines[i + 1 :]:
            c = COMMENT_LINE_RE.match(follow)
            if not c:
                break  # a non-comment line ends the note block
            if c.group("body").strip():
                return True
    return False


def self_test() -> int:
    """Falsify the rollback-note reader and the migration path matcher.

    A Flyway migration is applied ONCE and then checksummed, so after it reaches a live
    database it can never be edited — the rollback plan has to exist before the merge or it
    never exists at all. What a missing note costs is not visible in CI: everything is green,
    the migration applies, and the gap appears only during an incident, at the moment nobody
    has time to design a reversal.

    The reader tolerates a multi-line note, which is where it can go wrong in the direction
    that passes: accept a marker with NO content and every `-- rollback` line, however empty,
    satisfies the rule.
    """
    fails: list[str] = []

    def case(label, text, want):
        got = has_rollback_note(text)
        if got != want:
            fails.append(f"{label}: expected {want}, got {got}")

    # Inline content — the common form.
    case("an inline rollback note counts", "-- rollback: DROP TABLE x;\nCREATE TABLE x();\n", True)
    case("case does not matter", "-- ROLLBACK: DROP TABLE x;\n", True)
    case("a dash separator is tolerated", "-- rollback - DROP TABLE x;\n", True)

    # Multi-line: the marker on one line, the plan on the next comment lines.
    case("a following comment line counts",
         "-- rollback:\n-- DROP TABLE x;\nCREATE TABLE x();\n", True)
    case("a blank comment line between marker and content is tolerated",
         "-- rollback:\n--\n-- DROP TABLE x;\n", True)

    # THE DEFECT this must catch: a marker with nothing behind it. Accepting it turns the rule
    # into "type the word rollback", which is the failure that looks exactly like compliance.
    case("a bare marker with no content does NOT count", "-- rollback:\nCREATE TABLE x();\n", False)
    case("a marker followed only by SQL does not count",
         "-- rollback:\nDROP TABLE x;\n", False)
    case("a marker followed by an empty comment only does not count",
         "-- rollback:\n--\n--   \nCREATE TABLE x();\n", False)
    case("no marker at all", "CREATE TABLE x();\n", False)
    # A non-comment line ENDS the note block: content further down the file is not the note.
    case("content after a non-comment line does not count",
         "-- rollback:\nCREATE TABLE x();\n-- DROP TABLE x;\n", False)

    # --- which files are migrations at all ------------------------------------------------
    for path, want in (
        ("openbank-x/src/main/resources/db/migration/V1__init.sql", True),
        ("openbank-x/src/main/resources/db/migration/nested/V2__more.sql", True),
        # Not migrations: a test fixture, another resources subtree, and a non-.sql file. A
        # matcher that is too eager demands rollback notes of files that never run.
        ("openbank-x/src/test/resources/db/migration/V1__init.sql", False),
        ("openbank-x/src/main/resources/db/seed/V1__init.sql", False),
        ("openbank-x/src/main/resources/db/migration/README.md", False),
    ):
        got = bool(MIGRATION_RE.search(path))
        if got != want:
            fails.append(f"MIGRATION_RE({path!r}) = {got}, expected {want}")

    # --- which files are ClickHouse migrations (#6253) ------------------------------------
    for path, want in (
        ("openbank-analytics-sink/src/main/resources/clickhouse/V2__onboarding_funnel.sql", True),
        # Not ClickHouse migrations: a Flyway one (rule 1 covers it via MIGRATION_RE), a test copy,
        # and a non-versioned file in the same directory.
        ("openbank-x/src/main/resources/db/migration/V1__init.sql", False),
        ("openbank-analytics-sink/src/test/resources/clickhouse/V2__onboarding_funnel.sql", False),
        ("openbank-analytics-sink/src/main/resources/clickhouse/README.sql", False),
    ):
        got = bool(CLICKHOUSE_MIGRATION_RE.search(path))
        if got != want:
            fails.append(f"CLICKHOUSE_MIGRATION_RE({path!r}) = {got}, expected {want}")

    known = next(iter(APPLIED_BEFORE_GIT))
    if applied_before_git(known, "CREATE TABLE x();\n") or applied_before_git("other/V1__x.sql", "CREATE TABLE x();\n"):
        fails.append("an unpinned migration text was excused from the rollback note")
    pinned = (pathlib.Path(__file__).resolve().parents[2] / known).read_text(encoding="utf-8")
    if not applied_before_git(known, pinned):
        fails.append("the pinned migration text no longer matches its hash")
    if applied_before_git("openbank-x/src/main/resources/db/migration/V1__init.sql", pinned):
        fails.append("the pinned text was excused under another path")
    if fails:
        for f in fails:
            sys.stderr.write(f"::error::self-test: {f}\n")
        sys.stderr.write(f"self-test FAILED ({len(fails)} case(s))\n")
        return 1
    print("self-test ok: db-migration rollback note is falsifiable (23 cases)")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--base", required=False, help="git sha of the PR base")
    ap.add_argument("--enforce", action="store_true")
    args = ap.parse_args()

    if args.self_test:
        return self_test()
    if not args.base:
        ap.error("--base is required")

    level = "error" if args.enforce else "warning"
    try:
        base = git("rev-parse", "--verify", "--end-of-options", f"{args.base}^{{commit}}").strip()
    except subprocess.CalledProcessError:
        ap.error("--base must resolve to an available commit; migration comparison is unavailable")
    added, modified = changed_migrations(base)
    ch_edited = changed_clickhouse_migrations(base)

    if not added and not modified and not ch_edited:
        print("check-db-migration: no Flyway or ClickHouse migration touched — nothing to check.")
        return 0

    findings = 0

    for path, message in added_version_findings(base, added):
        findings += 1
        print(f"::{level} file={path}::{message}")

    for path in modified:
        findings += 1
        print(
            f"::{level} file={path}::This migration is already committed and must not be edited "
            "(rules.yaml: db_change requires a forward migration). Flyway checksums the whole "
            "file — comments included — so once it has been applied to any live DB, an edit "
            "fails startup with `checksum mismatch`. Add a new V<n+1> migration instead."
        )

    for path in ch_edited:
        findings += 1
        print(
            f"::{level} file={path}::This ClickHouse migration is already committed and must not be "
            "edited. ClickHouse migrations are applied once (init ConfigMap on an empty data dir, or "
            "by hand) and nothing re-applies them (#7645), so an edit to one that already ran never "
            "reaches the live warehouse — the repo and the warehouse silently diverge. Add a new "
            "V<n+1> migration instead."
        )

    for path in added:
        try:
            text = git("show", f"HEAD:{path}")
        except subprocess.CalledProcessError:
            # Added then deleted within the same range — nothing to check.
            continue
        if not has_rollback_note(text) and not applied_before_git(path, text):
            findings += 1
            print(
                f"::{level} file={path}::New Flyway migration without a rollback note "
                "(rules.yaml: db_change requires one). Add a `-- Rollback:` comment saying how "
                "to undo this migration — single-line (`-- Rollback: DROP TABLE foo;`) or "
                "spanning the following comment lines. If it is genuinely irreversible, say so "
                "and say what the recovery is instead (e.g. restore from backup)."
            )

    checked = len(added) + len(modified) + len(ch_edited)
    if findings == 0:
        print(
            f"check-db-migration: {checked} migration change(s) checked — "
            "all forward-only, all with a rollback note."
        )
        return 0

    print(
        f"check-db-migration: {checked} migration change(s) checked, {findings} finding(s) above."
    )
    if args.enforce:
        return 1
    print(
        "::notice::check-db-migration is ADVISORY until rules.yaml's db_change "
        "target_enforce_date; it will become a hard gate."
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
