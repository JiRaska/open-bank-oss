#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Every service that holds personal data declares what it does when a party is erased (#15755).

WHY
    party-service published PARTY_ERASED and ten services with party data never subscribed. Nothing
    reported it: an unconsumed event raises no error, and the erasure returned 204.

WHAT IT CHECKS
    The scope is derived, never listed: a module is in scope when its governance.yaml says
    confidential or restricted, or when its migrations mention a party id. For each one,
    openbank-libs/governance/erasure-handling.yaml must hold an entry, and the entry must be true:
      publishes      party-service only.
      consumes       the named class has @Incoming, the module handles PARTY_ERASED, and its
                     application.yaml reads openbank.party.events. With `reports: true`, every table
                     with a party id is also named in the module's PartyDataErasure, so a new table
                     cannot be left out of the erasure and its report without a decision.
      retained       `basis` cites an ADR, and the module does not consume the event.
      no-party-data  `reason` is given, and no migration mentions a party id.
      not-handled    `reason` is given, the module is in KNOWN_GAPS, and it does not consume the event.
    Services with `reports: true` must equal openbank.party.erasure.expected-services in party-service,
    or a service could stop answering without anyone noticing, or be reported missing for ever. The
    modules that act without answering, are retained or are not handled must equal its other lists, which
    tell the reader of an erasure what the answers do not cover. Comments in Kotlin do not count as code.

WHAT IT DOES NOT CHECK
    That a consumer erases the right columns. The service's own real-database test does that.

USAGE
    check-erasure-handling.py [--self-test]
"""
from __future__ import annotations

import re
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gatelib  # noqa: E402

REPO = Path(__file__).resolve().parents[2]
REGISTRY = "openbank-libs/governance/erasure-handling.yaml"
PUBLISHER = "openbank-party-service"
OUTCOMES = "openbank.party.erasure-outcomes"
PARTY_COLUMN = re.compile(r"\b(?:\w+_)?party_(?:id|ref)\b", re.IGNORECASE)
LISTS = {
    "expected-services": lambda e: bool(e.get("reports")),
    "act-without-answering": lambda e: e.get("handling") == "consumes" and not e.get("reports"),
    "kept-by-decision": lambda e: e.get("handling") == "retained",
    "not-handled": lambda e: e.get("handling") == "not-handled",
}
_NAME = r"(?:\w+\.)?\"?(\w+)\"?"
TABLE_STATEMENT = re.compile(
    rf"\b(?:create\s+table\s+(?:if\s+not\s+exists\s+)?|alter\s+table\s+(?:if\s+exists\s+)?(?:only\s+)?){_NAME}([^;]*)",
    re.IGNORECASE,
)
DROPPED_TABLE = re.compile(rf"\bdrop\s+table\s+(?:if\s+exists\s+)?{_NAME}", re.IGNORECASE)
# Written by ErasedParties in openbank-libs-runtime: the ids that must not come back.
MARKER_TABLE = "erased_parties"
HANDLINGS = {"publishes", "consumes", "retained", "no-party-data", "not-handled"}

# Shrink only. A new service does not join this set: it declares a real handling.
KNOWN_GAPS = {
    "openbank-anacredit-service",
    "openbank-analytics-sink",
    "openbank-ap2-service",
    "openbank-balance-service",
    "openbank-card-processing-service",
    "openbank-clearing-service",
    "openbank-context-service",
    "openbank-customer-edge",
    "openbank-dispute-service",
    "openbank-document-service",
    "openbank-domestic-payment",
    "openbank-factoring-service",
    "openbank-finrep-service",
    "openbank-fraud-service",
    "openbank-fx-service",
    "openbank-incentive-service",
    "openbank-interest-service",
    "openbank-kyb-service",
    "openbank-legal-process-service",
    "openbank-lending-service",
    "openbank-loyalty-service",
    "openbank-mcp-service",
    "openbank-operational-resilience-service",
    "openbank-pension-fund-service",
    "openbank-pension-service",
    "openbank-product-catalog",
    "openbank-psd2-service",
    "openbank-referral-service",
    "openbank-risk-engine",
    "openbank-sanctions-service",
    "openbank-sca-service",
    "openbank-sdd-service",
    "openbank-sepa-instant",
    "openbank-sepa-payment",
    "openbank-settlement-service",
    "openbank-standing-order-service",
    "openbank-statement-service",
    "openbank-swift-service",
    "openbank-tax-reporting-service",
    "openbank-treasury-service",
    "openbank-vop-service",
    "openbank-wealth-service",
}


def text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="replace") if path.is_file() else ""


TOKEN = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|/\*[\s\S]*?\*/|//[^\n]*')


def code(path: Path) -> str:
    """The Kotlin source without comments. A string stays, also one that contains `//`."""
    source = text(path)
    if "@Incoming" not in source and "PARTY_ERASED" not in source and "PartyErasureHandler" not in source and "PartyDataErasure" not in source:
        return ""
    return TOKEN.sub(lambda m: m.group() if m.group().startswith('"') else " ", source)


def kotlin(module: Path) -> dict[str, str]:
    """Class file name to its code, for the files that can matter here."""
    return {f.stem: c for f in sorted((module / "src/main").rglob("*.kt")) if (c := code(f))}


def migrations(module: Path) -> str:
    files = sorted((module / "src/main/resources/db").rglob("*.sql"))
    return "\n".join(line.split("--", 1)[0] for sql in files for line in text(sql).splitlines())


def has_party_column(module: Path) -> bool:
    return PARTY_COLUMN.search(migrations(module)) is not None


def tables_outside_erasure(module: Path, sources: dict[str, str]) -> list[str]:
    """Tables with a party id that no string in a PartyDataErasure of the module names."""
    sql = migrations(module)
    found = {
        match.group(1).lower()
        for match in TABLE_STATEMENT.finditer(sql)
        if PARTY_COLUMN.search(match.group(2))
    }
    dropped = {name.lower() for name in DROPPED_TABLE.findall(sql)}
    erasures = [source for source in sources.values() if re.search(r":\s*PartyDataErasure\b", source)]
    named = " ".join(literal for source in erasures for literal in re.findall(r'"([^"\n]*)"', source))
    return sorted(t for t in found - dropped - {MARKER_TABLE} if not re.search(rf"\b{re.escape(t)}\b", named))


def in_scope(repo: Path) -> dict[str, bool]:
    """Module name to whether its schema mentions a party id."""
    found: dict[str, bool] = {}
    for governance in sorted(repo.glob("openbank-*/governance.yaml")):
        module = governance.parent
        personal = re.search(r"^\s*dataClassification:\s*[\"']?(confidential|restricted)\b", text(governance), re.M)
        column = has_party_column(module)
        if personal or column:
            found[module.name] = column
    return found


def consumes(module: Path, sources: dict[str, str]) -> bool:
    handles = any(re.search(r"PARTY_ERASED|PartyErasureHandler\(", c) and "@Incoming" in c for c in sources.values())
    reads = re.search(r"^\s*topic:\s*[\"']?openbank\.party\.events[\"']?\s*$", text(module / "src/main/resources/application.yaml"), re.M)
    return handles and reads is not None


def shown(repo: Path) -> dict[str, set[str]]:
    """The lists under openbank.party.erasure, each a YAML list or a comma-separated string."""
    node = gatelib.load_yaml(repo / PUBLISHER / "src/main/resources/application.yaml") or {}
    for key in ("openbank", "party", "erasure"):
        node = node.get(key) or {}
    lists = {}
    for key in LISTS:
        value = node.get(key) or []
        lists[key] = {s.strip() for s in (value.split(",") if isinstance(value, str) else value) if s.strip()}
    return lists


def check_entry(module: Path, entry: dict, column: bool, gaps: set[str]) -> list[str]:
    handling, name, errors = entry.get("handling"), module.name, []
    sources = kotlin(module)
    consuming = consumes(module, sources)
    if handling not in HANDLINGS:
        return [f"{name}: unknown handling {handling!r}"]
    if handling == "publishes" and name != PUBLISHER:
        errors.append(f"{name}: only {PUBLISHER} publishes PARTY_ERASED")
    if handling == "consumes":
        consumer = entry.get("consumer")
        if "@Incoming" not in sources.get(consumer, ""):
            errors.append(f"{name}: consumer {consumer!r} is not a class with @Incoming in src/main")
        if not consuming:
            errors.append(f"{name}: declared as consuming, but it does not handle PARTY_ERASED from openbank.party.events")
        if entry.get("reports") and OUTCOMES not in text(module / "src/main/resources/application.yaml"):
            errors.append(f"{name}: reports: true, but application.yaml has no channel to {OUTCOMES}")
        if entry.get("reports"):
            errors += [
                f"{name}: table {table} has a party id, but no PartyDataErasure of the module names it"
                for table in tables_outside_erasure(module, sources)
            ]
    if handling in {"retained", "no-party-data", "not-handled"} and consuming:
        errors.append(f"{name}: declared {handling}, but it consumes PARTY_ERASED")
    if handling == "retained" and not re.search(r"\bADR-\d{4}\b", str(entry.get("basis", ""))):
        errors.append(f"{name}: retained needs a basis that cites the ADR which decided it")
    if handling in {"no-party-data", "not-handled"} and not str(entry.get("reason", "")).strip():
        errors.append(f"{name}: {handling} needs a reason")
    if handling == "no-party-data" and column:
        errors.append(f"{name}: declared no-party-data, but a migration mentions a party id")
    if handling == "not-handled" and name not in gaps:
        errors.append(f"{name}: not-handled is closed for new services; implement a consumer (#15755)")
    if handling != "not-handled" and name in gaps:
        errors.append(f"{name}: is handled now; remove it from KNOWN_GAPS so that the gap cannot come back")
    if entry.get("reports") and handling not in {"publishes", "consumes"}:
        errors.append(f"{name}: a service that does not consume the event cannot report")
    return errors


def check(repo: Path, gaps: set[str]) -> tuple[int, list[str]]:
    scope = in_scope(repo)
    entries = (gatelib.load_yaml(repo / REGISTRY) or {}).get("services") or {}
    errors = [f"{name}: holds personal data and declares no erasure handling in {REGISTRY}" for name in scope if name not in entries]
    for name, entry in entries.items():
        # A module out of scope may still record that somebody looked and found nothing.
        if name in scope or ((entry or {}).get("handling") == "no-party-data" and (repo / name / "governance.yaml").is_file()):
            errors += check_entry(repo / name, entry or {}, scope.get(name, False), gaps)
        else:
            errors.append(f"{name}: declared, but it is not a module in scope; remove the entry")
    for key, listed in shown(repo).items():
        declared = {name for name, entry in entries.items() if LISTS[key](entry or {})}
        if declared != listed:
            errors.append(
                f"the registry differs from {key} in {PUBLISHER}: "
                f"only in the registry {sorted(declared - listed)}, only in party-service {sorted(listed - declared)}"
            )
    return len(scope), errors


def self_test() -> int:
    incoming = '@Incoming("party-events-in")\nfun consume() { "PARTY_ERASED" }'
    channel = "topic: openbank.party.events\n"

    def run(change=None, gaps=frozenset({"openbank-gap"})) -> list[str]:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            files = {
                f"{PUBLISHER}/governance.yaml": "dataClassification: restricted\n",
                f"{PUBLISHER}/src/main/resources/application.yaml": (
                    f"openbank:\n  party:\n    erasure:\n      expected-services: {PUBLISHER},openbank-a\n"
                    "      kept-by-decision: [openbank-kept]\n      not-handled: [openbank-gap]\n"
                ),
                "openbank-a/governance.yaml": "dataClassification: confidential\n",
                "openbank-a/src/main/kotlin/AConsumer.kt": incoming,
                "openbank-a/src/main/resources/application.yaml": channel + f"topic: {OUTCOMES}\n",
                "openbank-a/src/main/kotlin/AErasure.kt": 'class AErasure : PartyDataErasure { val t = "kept" }',
                "openbank-a/src/main/resources/db/migration/V1.sql": (
                    "CREATE TABLE kept (party_id uuid); CREATE TABLE erased_parties (party_id uuid);\n"
                    "CREATE TABLE plain (id uuid); CREATE TABLE gone (party_id uuid); DROP TABLE gone;"
                ),
                "openbank-gap/governance.yaml": "dataClassification: internal\n",
                "openbank-gap/src/main/resources/db/migration/V1.sql": "CREATE TABLE t (owner_party_id uuid);",
                "openbank-kept/governance.yaml": "dataClassification: restricted\n",
                "openbank-none/governance.yaml": "dataClassification: confidential\n",
                "openbank-out/governance.yaml": "dataClassification: internal\n",
                "openbank-out/src/main/resources/db/migration/V1.sql": "-- never a party_id here\nSELECT 1;",
                REGISTRY: (
                    f"services:\n  {PUBLISHER}: {{handling: publishes, reports: true}}\n"
                    "  openbank-a: {handling: consumes, consumer: AConsumer, reports: true}\n"
                    "  openbank-gap: {handling: not-handled, reason: known}\n"
                    "  openbank-kept: {handling: retained, basis: ADR-0118}\n"
                    "  openbank-none: {handling: no-party-data, reason: stateless}\n"
                ),
            }
            for path, (old, new) in (change or {}).items():
                assert old in files.get(path, ""), (path, old)
                files[path] = files.get(path, "").replace(old, new) if old else new
            for path, body in files.items():
                target = repo / path
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(body, encoding="utf-8")
            gatelib.clear()
            return check(repo, set(gaps))[1]

    cases = [
        ("a consistent tree passes", {}, None),
        ("a new service with personal data", {"openbank-new/governance.yaml": ("", "dataClassification: restricted\n")}, "openbank-new: holds personal data"),
        ("an internal service that gains a party column", {"openbank-out/src/main/resources/db/migration/V1.sql": ("SELECT 1;", "ALTER TABLE t ADD party_id uuid;")}, "openbank-out: holds personal data"),
        ("a new table the erasure does not name", {"openbank-a/src/main/resources/db/migration/V2.sql": ("", "create table if not exists fresh (\n  id uuid,\n  owner_party_id uuid\n);")}, "table fresh has a party id"),
        ("a party column added to a table the erasure does not name", {"openbank-a/src/main/resources/db/migration/V2.sql": ("", "ALTER TABLE plain ADD COLUMN party_id uuid;")}, "table plain has a party id"),
        ("an erasure that names the table only in a comment", {"openbank-a/src/main/kotlin/AErasure.kt": ('val t = "kept"', "/* kept */")}, "table kept has a party id"),
        ("a consumer whose channel is gone", {"openbank-a/src/main/resources/application.yaml": (channel, "")}, "does not handle PARTY_ERASED"),
        ("a consumer whose @Incoming is commented out", {"openbank-a/src/main/kotlin/AConsumer.kt": ("@Incoming", "// @Incoming")}, "'AConsumer' is not a class with @Incoming"),
        ("a consumer inside a block comment", {"openbank-a/src/main/kotlin/AConsumer.kt": (incoming, f"/* {incoming} */")}, "does not handle PARTY_ERASED"),
        ("an address in a string is not a comment", {"openbank-a/src/main/kotlin/AConsumer.kt": ("@Incoming", 'val u = "http://a"; @Incoming')}, None),
        ("a gap that party-service does not name", {f"{PUBLISHER}/src/main/resources/application.yaml": ("not-handled: [openbank-gap]", "not-handled: []")}, "differs from not-handled in openbank-party-service: only in the registry ['openbank-gap']"),
        ("a silent consumer that party-service does not name", {REGISTRY: ("AConsumer, reports: true", "AConsumer, reports: false")}, "differs from act-without-answering"),
        ("a consumer class that was renamed", {REGISTRY: ("consumer: AConsumer", "consumer: Gone")}, "'Gone' is not a class"),
        ("a reporter without an outcome channel", {"openbank-a/src/main/resources/application.yaml": (OUTCOMES, "x")}, "no channel to"),
        ("a reporter party-service does not expect", {f"{PUBLISHER}/src/main/resources/application.yaml": (",openbank-a", "")}, "only in the registry ['openbank-a']"),
        ("an expected service that does not report", {REGISTRY: ("AConsumer, reports: true", "AConsumer, reports: false")}, "only in party-service ['openbank-a']"),
        ("retained without a decision", {REGISTRY: ("basis: ADR-0118", "basis: seems right")}, "cites the ADR"),
        ("no-party-data with a party column", {"openbank-none/src/main/resources/db/migration/V1.sql": ("", "party_ref text")}, "mentions a party id"),
        ("a new gap", {REGISTRY: ("handling: no-party-data", "handling: not-handled")}, "closed for new services"),
        ("a gap that now consumes", {"openbank-gap/src/main/kotlin/C.kt": ("", incoming), "openbank-gap/src/main/resources/application.yaml": ("", channel)}, "but it consumes PARTY_ERASED"),
        ("an entry for a module that is gone", {REGISTRY: ("services:\n", "services:\n  openbank-old: {handling: retained, basis: ADR-0118}\n")}, "openbank-old: declared, but"),
    ]
    failed = 0
    for label, change, expected in cases:
        errors = run(change)
        good = not errors if expected is None else any(expected in e for e in errors)
        failed += not good
        print(f"{'ok  ' if good else 'FAIL'} {label}" + ("" if good else f": {errors}"))
    stale = run(gaps={"openbank-gap", "openbank-a"})
    good = any("remove it from KNOWN_GAPS" in e for e in stale)
    failed += not good
    print(f"{'ok  ' if good else 'FAIL'} a closed gap still in the baseline")
    return 1 if failed else 0


def main() -> int:
    if "--self-test" in sys.argv[1:]:
        return self_test()
    count, errors = check(REPO, KNOWN_GAPS)
    gatelib.subjects(count, "modules that hold personal data")
    for error in errors:
        print(f"::error file={REGISTRY}::{error}")
    if not errors:
        print(f"clean: {count} modules declare what they do on PARTY_ERASED; {len(KNOWN_GAPS)} known gaps")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
