#!/usr/bin/env python3
"""Build one provenance-complete, secret-free Test Intelligence run envelope."""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import sys
import subprocess
from datetime import datetime, timedelta, timezone
from pathlib import Path
import xml.etree.ElementTree as ET
import tempfile
from urllib.parse import urlparse


SUITE_KINDS = {"unit", "integration", "contract", "e2e", "simulation"}
SUITE_STATES = {"passed", "failed", "skipped", "not-run"}
SPECIALIZED_KINDS = {"performance", "mutation", "synthetic", "trace", "visual"}
SPECIALIZED_STATES = SUITE_STATES | {"blocked", "unknown"}
V1_INFRASTRUCTURE = {"postgres", "redpanda", "valkey"}
V2_INFRASTRUCTURE = V1_INFRASTRUCTURE | {"keycloak"}


def infrastructure_for_version(version: int) -> set[str]:
    if type(version) is not int:
        raise ValueError("unsupported run envelope schemaVersion")
    if version == 1:
        return V1_INFRASTRUCTURE
    if version == 2:
        return V2_INFRASTRUCTURE
    raise ValueError("unsupported run envelope schemaVersion")
DIAGNOSTIC_KINDS = {"playwright-report"}
MAX_FUTURE_SKEW = timedelta(minutes=5)
JSON_SAFE_INTEGER_MAX = 2**53 - 1
# Shared resources write their readiness-aware lifecycle directly while the CI
# Docker event stream sees the same container at daemon start/stop time. Keep
# one observation when the two sources describe that same lifecycle, without
# collapsing genuinely separate container cycles.
RUNTIME_OBSERVATION_DUPLICATE_WINDOW = timedelta(seconds=5)


def parse_timestamp(value: object, field: str) -> datetime:
    """Require an absolute ISO-8601 timestamp before publishing evidence."""
    if not isinstance(value, str):
        raise ValueError(f"{field} must be an absolute ISO-8601 timestamp")
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError(f"{field} must be an absolute ISO-8601 timestamp") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ValueError(f"{field} must include a timezone")
    return parsed.astimezone(timezone.utc)


def trusted_run_url(url: str, run_id: str) -> bool:
    """Accept only a canonical GitHub Actions run URL for this envelope id."""
    if not url:
        return True  # local/offline envelopes have no outbound link
    parsed = urlparse(url)
    return (parsed.scheme == "https" and parsed.hostname == "github.com"
            and not parsed.params and not parsed.query and not parsed.fragment
            and re.fullmatch(rf"/[^/]+/[^/]+/actions/runs/{re.escape(str(run_id))}", parsed.path) is not None)


SHA_PATTERN = re.compile(r"[0-9a-f]{7,40}")


def matching_build_shas(requested: str, observed: str | None) -> bool:
    # The deployed image currently attests its abbreviated tag SHA. Accept either
    # prefix direction, as the browser probe does, without accepting unrelated SHAs.
    return observed is not None and (observed.startswith(requested) or requested.startswith(observed))


def build_attestation_from(vitals: dict | None) -> dict | None:
    """The rollout attestation the browser synthetic recorded, or None when none was requested.

    Returned only when the run was ASKED to prove a specific build (`requestedSha` present). A run
    with no requested SHA is ordinary CI/browser evidence and must not acquire an attestation it
    never made. `matched` is derived here from the two SHAs, never trusted from the sidecar: the
    script that wrote the sidecar is the thing being checked, and a boolean it asserts about
    itself is not evidence (#7451).
    """
    raw = (vitals or {}).get("buildAttestation")
    if not isinstance(raw, dict):
        return None
    requested = raw.get("requestedSha")
    observed = raw.get("observedSha")
    if not isinstance(requested, str) or not SHA_PATTERN.fullmatch(requested.lower()):
        return None
    requested = requested.lower()
    observed = observed.lower() if isinstance(observed, str) and SHA_PATTERN.fullmatch(observed.lower()) else None
    matched = matching_build_shas(requested, observed)
    return {"requestedSha": requested, "observedSha": observed, "matched": matched}


def valid_build_attestation(value) -> bool:
    return (isinstance(value, dict) and set(value) == {"requestedSha", "observedSha", "matched"}
            and isinstance(value["requestedSha"], str) and SHA_PATTERN.fullmatch(value["requestedSha"]) is not None
            and (value["observedSha"] is None
                 or (isinstance(value["observedSha"], str) and SHA_PATTERN.fullmatch(value["observedSha"]) is not None))
            and isinstance(value["matched"], bool)
            and value["matched"] == matching_build_shas(value["requestedSha"], value["observedSha"]))


RUN_FIELDS = {"id", "attempt", "commit", "branch", "workflow", "url", "observedAt"}
TEST_TASK_OUTCOMES = {"executed", "reused"}


def test_task_outcome(service: Path, commit: str) -> str | None:
    """Did THIS commit execute the Gradle `test` task, or were its outputs reused?

    The test task may be restored FROM-CACHE/UP-TO-DATE from a commit with identical sources
    (openbank.test-provenance), leaving JUnit XML and Kover data that this commit never
    produced. `openbank.test-provenance` writes `build/test-task-outcome/test.properties` only
    when the task body actually runs, stamped with GITHUB_SHA; a missing or foreign stamp means
    the results were reused. No test results at all claims nothing (None)."""
    if not (service / "build/test-results/test").is_dir():
        return None
    marker = service / "build/test-task-outcome/test.properties"
    try:
        stamped = dict(line.split("=", 1) for line in marker.read_text().splitlines() if "=" in line)
    except OSError:
        return "reused"
    return "executed" if stamped.get("executedCommit") == commit else "reused"


def validate_run(run: dict) -> datetime:
    if not RUN_FIELDS.issubset(run) or set(run) - (RUN_FIELDS | {"testTaskOutcome"}):
        raise ValueError("run provenance fields are incomplete")
    if "testTaskOutcome" in run and run["testTaskOutcome"] not in TEST_TASK_OUTCOMES:
        raise ValueError("run.testTaskOutcome is invalid")
    if (not run["id"] or run["attempt"] < 1 or len(run["commit"]) < 7 or not run["branch"]
            or not run["workflow"] or not trusted_run_url(str(run["url"]), str(run["id"]))):
        raise ValueError("run provenance values are invalid")
    run_observed_at = parse_timestamp(run["observedAt"], "run.observedAt")
    if run_observed_at - datetime.now(timezone.utc) > MAX_FUTURE_SKEW:
        raise ValueError("run.observedAt exceeds the allowed clock skew")
    return run_observed_at


def validate_envelope(envelope: dict) -> None:
    """Fail closed before CI publishes an envelope that violates the v1 contract."""
    required = {"schemaVersion", "run", "component", "suites", "coverage", "testInfrastructure"}
    if set(envelope) - (required | {"specializedEvidence", "testCases", "diagnostics", "testImpact"}) or not required.issubset(envelope):
        raise ValueError("run envelope has missing or unknown top-level fields")
    infrastructure_vocabulary = infrastructure_for_version(envelope["schemaVersion"])
    if not str(envelope["component"]).startswith("openbank-"):
        raise ValueError("run envelope schemaVersion/component is invalid")
    run = envelope["run"]
    run_observed_at = validate_run(run)
    for suite in envelope["suites"]:
        if suite["kind"] not in SUITE_KINDS or suite["state"] not in SUITE_STATES:
            raise ValueError("suite kind/state is invalid")
        counts = [suite[key] for key in ("discovered", "executed", "passed", "failed", "skipped", "errors", "durationMs")]
        if any(not isinstance(value, int) or value < 0 for value in counts):
            raise ValueError("suite counts must be non-negative integers")
        if suite["executed"] + suite["skipped"] != suite["discovered"]:
            raise ValueError("suite discovered count does not equal executed + skipped")
        if suite["passed"] + suite["failed"] + suite["errors"] != suite["executed"]:
            raise ValueError("suite executed count does not equal passed + failed + errors")
    coverage_value = envelope["coverage"]
    if coverage_value is not None:
        if set(coverage_value) != {"source", "lines", "branches"} or not coverage_value["source"]:
            raise ValueError("coverage observation fields are invalid")
        for counter in (coverage_value["lines"], coverage_value["branches"]):
            if set(counter) != {"covered", "missed", "percentage"}:
                raise ValueError("coverage counter fields are invalid")
            if any(not isinstance(counter[key], int) or counter[key] < 0 for key in ("covered", "missed")):
                raise ValueError("coverage counts must be non-negative integers")
            percentage = counter["percentage"]
            if percentage is not None and (not isinstance(percentage, (int, float)) or not 0 <= percentage <= 100):
                raise ValueError("coverage percentage must be null or between 0 and 100")
    infrastructure = envelope["testInfrastructure"]
    if set(infrastructure) != {"declared", "observed"} or not set(infrastructure["declared"]).issubset(infrastructure_vocabulary):
        raise ValueError("declared test infrastructure is invalid")
    for item in infrastructure["observed"]:
        required_runtime_fields = {"resource", "image", "lifecycle", "observedAt"}
        # `reprovisions` is optional and only ever present on a terminal `stopped`: it carries how
        # many times Quarkus physically reprovisioned that logical resource before it was stopped
        # (issue #7640). A record is one LOGICAL lifecycle, so without this field the reprovision
        # count would simply stop being observable rather than being reconciled.
        if set(item) - (required_runtime_fields | {"resourceScopeId", "reprovisions"}) or not required_runtime_fields.issubset(item):
            raise ValueError("runtime observation contains unsafe or incomplete fields")
        if item["resource"] not in infrastructure_vocabulary or item["lifecycle"] not in {"started", "stopped"} or not item["image"]:
            raise ValueError("runtime observation values are invalid")
        if "resourceScopeId" in item and not re.fullmatch(
            r"[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
            str(item["resourceScopeId"]),
        ):
            raise ValueError("runtime resource scope id is invalid")
        if "reprovisions" in item and (
            item["lifecycle"] != "stopped"
            or not isinstance(item["reprovisions"], int)
            or isinstance(item["reprovisions"], bool)
            or item["reprovisions"] < 1
        ):
            raise ValueError("runtime observation reprovision count is invalid")
        observed_at = parse_timestamp(item["observedAt"], "testInfrastructure.observed.observedAt")
        if observed_at - run_observed_at > MAX_FUTURE_SKEW:
            raise ValueError("runtime observation occurs after its run beyond the allowed clock skew")
    for item in envelope.get("specializedEvidence", []):
        if set(item) - {"kind", "state", "source", "detail", "variant", "buildAttestation", "thresholdResults", "channel"} or not {"kind", "state", "source"}.issubset(item):
            raise ValueError("specialized evidence fields are invalid")
        if item["kind"] not in SPECIALIZED_KINDS or item["state"] not in SPECIALIZED_STATES or not item["source"]:
            raise ValueError("specialized evidence values are invalid")
        if "variant" in item and (item["kind"] != "synthetic" or item["variant"] not in {"chromium", "firefox", "webkit"}):
            raise ValueError("synthetic evidence variant is invalid")
        if "buildAttestation" in item and (item["kind"] != "synthetic" or not valid_build_attestation(item["buildAttestation"])):
            raise ValueError("synthetic build attestation is invalid")
        if "channel" in item and (item["kind"] != "synthetic" or item["channel"] not in MCP_CHANNELS):
            raise ValueError("synthetic channel is invalid")
        if "thresholdResults" in item:
            results = item["thresholdResults"]
            if (item["kind"] not in {"performance", "synthetic"}
                    or not isinstance(results, dict) or set(results) != {"evaluated", "breached"}
                    or any(not isinstance(results[key], int) or isinstance(results[key], bool)
                           for key in ("evaluated", "breached"))
                    or results["evaluated"] < 1 or not 0 <= results["breached"] <= results["evaluated"]):
                raise ValueError("specialized threshold results are invalid")
    for item in envelope.get("testCases", []):
        required_case_fields = {"fingerprint", "kind", "classname", "name", "state", "durationMs"}
        retry_fields = {"retryFlaky", "failedAttemptCount", "failedAttemptDurationMs"}
        if set(item) - (required_case_fields | {"testDefinitionPath", "verifies"} | retry_fields) or not required_case_fields.issubset(item):
            raise ValueError("test case fields are invalid")
        if (not re.fullmatch(r"[0-9a-f]{24}", item["fingerprint"]) or item["kind"] not in SUITE_KINDS
                or item["state"] not in {"passed", "failed", "skipped"}
                or not item["classname"] or not item["name"] or item["durationMs"] < 0):
            raise ValueError("test case values are invalid")
        present_retry_fields = retry_fields.intersection(item)
        if present_retry_fields and present_retry_fields != retry_fields:
            raise ValueError("retry-flaky test case metadata must be complete")
        if present_retry_fields:
            failed_attempt_count = item["failedAttemptCount"]
            failed_attempt_duration = item["failedAttemptDurationMs"]
            if (item["retryFlaky"] is not True or item["state"] != "passed"
                    or not isinstance(failed_attempt_count, int) or isinstance(failed_attempt_count, bool)
                    or failed_attempt_count < 1 or failed_attempt_count > JSON_SAFE_INTEGER_MAX
                    or not isinstance(failed_attempt_duration, int) or isinstance(failed_attempt_duration, bool)
                    or failed_attempt_duration < 0 or failed_attempt_duration > JSON_SAFE_INTEGER_MAX
                    or failed_attempt_duration > item["durationMs"]):
                raise ValueError("retry-flaky test case metadata is invalid")
        verifies = item.get("verifies")
        if verifies is not None and (
                not isinstance(verifies, list) or not 1 <= len(verifies) <= MAX_VERIFIES
                or any(not isinstance(v, str) or not re.fullmatch(VERIFIES_ID, v) for v in verifies)):
            raise ValueError("test case verifies ids are invalid")
        path = item.get("testDefinitionPath")
        if (path is not None and (
                not re.fullmatch(r"src/test/(?:kotlin|java)/[A-Za-z0-9_./-]+\.(?:kt|java)", path)
                or any(segment in {".", ".."} for segment in path.split("/"))
        )):
            raise ValueError("test case definition path is invalid")
    impact = envelope.get("testImpact")
    if impact is not None and impact != {
        "schemaVersion": 1,
        "mode": "shadow",
        "mappingState": "unknown",
        "selectionState": "unavailable",
    }:
        raise ValueError("test impact evidence must remain the explicit v1 unknown/shadow state")
    for item in envelope.get("diagnostics", []):
        if set(item) != {"kind", "suiteKind", "name", "url", "retentionDays", "access", "mayContainSensitiveData"}:
            raise ValueError("diagnostic artifact fields are invalid")
        if (item["kind"] not in DIAGNOSTIC_KINDS or item["suiteKind"] != "e2e"
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", item["name"])
                or item["url"] != f'{envelope["run"]["url"]}#artifacts' or item["retentionDays"] != 7
                or item["access"] != "github-run-authenticated" or item["mayContainSensitiveData"] is not True):
            raise ValueError("diagnostic artifact values are invalid")


def browser_diagnostics(report_dir: str | None, run_id: str, attempt: int, run_url: str) -> list[dict]:
    """Describe a retained Playwright report without copying its potentially sensitive contents."""
    if not report_dir:
        return []
    report = Path(report_dir)
    if not report.is_dir() or not any(item.is_file() for item in report.rglob("*")) or not run_url.startswith("https://"):
        return []
    return [{
        "kind": "playwright-report",
        "suiteKind": "e2e",
        "name": f"playwright-report-{run_id}-a{attempt}",
        "url": f"{run_url}#artifacts",
        "retentionDays": 7,
        "access": "github-run-authenticated",
        "mayContainSensitiveData": True,
    }]


def classify(name: str, classname: str, task: str, component: str, service: Path | None = None) -> str:
    # A testcase name is assertion prose and often embeds domain fixture data (for
    # example ``LOAN_PACK_E2E``). It is not a stable declaration of test topology;
    # using it here can manufacture end-to-end evidence from a unit/integration test.
    # The JUnit suite classname and Gradle/Playwright task are the producer-owned
    # identity used for categorisation instead.
    identity = f"{classname} {task}"
    if re.search(r"integration|inttest", identity, re.I) or re.search(r"IT(?:$|[.$\s])", identity):
        return "integration"

    # The TASK is the producer's own declaration of which lane ran; the CLASSNAME is a
    # filename someone chose. When they disagree the task wins, because a Playwright spec
    # named `*-contract.spec.ts` is still an end-to-end run of the real screen, and counting
    # it as contract evidence moves it into a dimension whose controls it cannot satisfy.
    # Measured on a real Admin UI report (#8263): 2 cases from campaign-visual-contract.spec.ts
    # were reported as contract while their task said e2e.
    if re.search(r"\be2e\b|playwright", task, re.I):
        return "e2e"

    # Two ways `pact` legitimately appears, and one way it does not.
    #
    #   (?<![A-Za-z])pact   a separated token: `ledger-pact`, `pacts/`, `.pact.json`
    #   (?<=[a-z0-9])Pact   a CamelCase segment: `LedgerPactTest` — case-SENSITIVE, the
    #                       capital is what marks the boundary Kotlin class names use
    #
    # Neither matches `compact`, which is the second defect here: the previous unbounded
    # search classified `compact-filters-a11y.guard.test.ts` as CONTRACT because
    # "com-PACT-filters" contains the substring (#8263).
    #
    # A plain `\bpact\b` is NOT enough and looks like it is — it rejects `compact` correctly
    # and also rejects `LedgerPactTest`, since there is no word boundary inside CamelCase.
    # That silently reclassifies every Kotlin pact suite in the fleet as `unit`, which is a
    # worse defect than the one being fixed and passes any test written only from the issue's
    # three examples.
    if re.search(r"(?<![A-Za-z])pacts?(?![A-Za-z])", identity, re.I) \
            or re.search(r"(?<=[a-z0-9])Pacts?(?![a-z])", identity) \
            or re.search(r"\bcontract\b", identity, re.I):
        return "contract"

    # Only reachable when the task did not declare a lane — e.g. a Vitest run whose classname
    # merely mentions Playwright. `\be2e\b` keeps that from promoting a unit test:
    # `playwright-test-intelligence-evidence.guard.test.ts` is a Vitest guard ABOUT Playwright,
    # not an end-to-end test, and it was being reported as e2e.
    if re.search(r"\be2e\b", identity, re.I):
        return "e2e"
    if component == "openbank-simulation":
        return "simulation"
    if service is not None and source_declared_kind(service, classname) == "integration":
        return "integration"
    return "unit"


def junit_suites(root: Path):
    """Yield (task, testsuite element) for every JUnit report under build/test-results.

    Gradle writes ``TEST-<class>.xml`` with a ``<testsuite>`` root; vitest and Playwright
    write an arbitrarily named file with a ``<testsuites>`` wrapper. Globbing the Gradle
    filename convention silently produced an empty Admin UI envelope, so match any XML and
    discriminate on the parsed root tag instead. An unparsable report is skipped rather than
    failing the producing build: a missing observation must never gate the suite it observes.
    """
    if not root.exists():
        return
    for report in sorted(root.glob("**/*.xml")):
        try:
            tree = ET.parse(report).getroot()
        except ET.ParseError:
            print(f"::warning::test-intelligence: unparsable JUnit report skipped: {report}")
            continue
        if tree.tag not in ("testsuite", "testsuites"):
            continue
        task = report.relative_to(root).parts[0]
        if tree.tag == "testsuite":
            yield task, tree
            continue
        children = tree.findall("testsuite")
        for child in children or [tree]:
            yield task, child


def suites(component: str, service: Path) -> list[dict]:
    totals: dict[str, dict] = {}
    root = service / "build" / "test-results"
    for task, tree in junit_suites(root):
        cases = tree.findall(".//testcase")
        sample = cases[0] if cases else None
        kind = classify(tree.attrib.get("name", ""), sample.attrib.get("classname", "") if sample is not None else "", task, component, service)
        row = totals.setdefault(kind, {"kind": kind, "discovered": 0, "executed": 0, "passed": 0, "failed": 0, "skipped": 0, "errors": 0, "durationMs": 0})
        discovered = int(tree.attrib.get("tests", len(cases)))
        failed = int(tree.attrib.get("failures", 0))
        errors = int(tree.attrib.get("errors", 0))
        skipped = int(tree.attrib.get("skipped", 0))
        executed = discovered - skipped
        row.update(discovered=row["discovered"] + discovered, executed=row["executed"] + executed,
                   failed=row["failed"] + failed, errors=row["errors"] + errors,
                   skipped=row["skipped"] + skipped, passed=row["passed"] + max(0, executed - failed - errors),
                   durationMs=row["durationMs"] + round(float(tree.attrib.get("time", 0)) * 1000))
    for row in totals.values():
        # Derive the totals the v1 contract requires to be consistent. A report whose
        # failures+errors exceed tests-minus-skipped (a killed JVM, a partial write) must not
        # make validate_envelope reject the envelope and fail an otherwise green build.
        row["executed"] = row["passed"] + row["failed"] + row["errors"]
        row["discovered"] = row["executed"] + row["skipped"]
        row["state"] = "failed" if row["failed"] + row["errors"] else "skipped" if row["executed"] == 0 else "passed"
    return sorted(totals.values(), key=lambda row: row["kind"])


def test_definition_path(service: Path, classname: str) -> str | None:
    """Return a directly verified test source path, never an inferred production dependency.

    JUnit's classname normally names the compiled Kotlin/Java test class. Nested classes map to
    their enclosing source file. Non-JVM reporters (for example Playwright) deliberately return
    no path: guessing would turn missing provenance into false impact-analysis evidence.
    """
    top_level = classname.split("$", 1)[0]
    if not re.fullmatch(r"(?:[A-Za-z_][A-Za-z0-9_]*\.)*[A-Za-z_][A-Za-z0-9_]*", top_level):
        return None
    relative = Path(*top_level.split("."))
    for language, suffix in (("kotlin", ".kt"), ("java", ".java")):
        candidate = service / "src" / "test" / language / relative.with_suffix(suffix)
        if candidate.is_file():
            return candidate.relative_to(service).as_posix()
    return None


def source_declared_kind(service: Path, classname: str) -> str | None:
    """Read a producer-owned test annotation when JUnit naming alone is insufficient.

    Many Quarkus HTTP tests intentionally keep a concise ``*ResourceTest`` classname.
    Their runtime topology is declared by ``@QuarkusTest``, not their assertion prose or
    filename convention. Missing/unreadable source remains unknown to this helper so the
    conservative caller can retain its existing unit classification.
    """
    source_path = test_definition_path(service, classname)
    if source_path is None:
        return None
    source = (service / source_path).read_text(errors="replace")
    return "integration" if re.search(r"@Quarkus(?:Integration)?Test\b", source) else None


def junit_duration_ms(value: str | None, *, required: bool = False) -> int | None:
    """Parse a non-negative finite JUnit duration without converting invalid evidence to zero."""
    if value is None:
        return None if required else 0
    try:
        seconds = float(value)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(seconds) or seconds < 0:
        return None
    milliseconds = seconds * 1000
    if not math.isfinite(milliseconds) or milliseconds > JSON_SAFE_INTEGER_MAX:
        return None
    return round(milliseconds)


def safe_sum_duration_ms(values: list[int | None]) -> int | None:
    """Sum parsed durations only while their aggregate remains JSON/JavaScript-safe."""
    total = 0
    for value in values:
        if value is None or value < 0 or value > JSON_SAFE_INTEGER_MAX - total:
            return None
        total += value
    return total


# `verifies:<id>` convention (issue #13171): a test that proves a requirement names it in a form the
# collector can read, so "this requirement is verified" is a claim about an executed, green test and
# not about a class that merely exists. Kotlin/JUnit 5 uses the built-in `@Tag("verifies:<id>")`
# (class or method); Playwright puts `@verifies:<id>` in the test title, because the JUnit reporter
# writes the title into `name`. An id is `<scope>/<ref>`, e.g. `clearing/T1`.
VERIFIES_ID = r"[a-z0-9][a-z0-9-]*/[A-Za-z0-9][A-Za-z0-9._-]{0,63}"
VERIFIES_TAG = re.compile(r"""@Tag\(\s*"verifies:(""" + VERIFIES_ID + r""")"\s*\)""")
VERIFIES_TITLE = re.compile(r"(?<![A-Za-z0-9])@verifies:(" + VERIFIES_ID + r")")
MAX_VERIFIES = 8


def mask_kotlin_comments(source: str, *, mask_strings: bool = False) -> str:
    """Blank comments, optionally strings, preserving offsets and newlines."""
    out = list(source)
    i, depth, quote = 0, 0, None

    def blank(start, end):
        out[start:end] = ["\n" if c == "\n" else " " for c in source[start:end]]

    while i < len(source):
        start = i
        if depth:
            if source.startswith("/*", i):
                depth += 1
                i += 2
            elif source.startswith("*/", i):
                depth -= 1
                i += 2
            else:
                i += 1
            blank(start, i)
        elif quote:
            if source.startswith(quote, i):
                i += len(quote)
                quote = None
            elif quote != '"""' and source[i] == "\\":
                i = min(i + 2, len(source))
            else:
                i += 1
            if mask_strings:
                blank(start, i)
        elif source.startswith("//", i):
            end = source.find("\n", i)
            i = len(source) if end < 0 else end
            blank(start, i)
        elif source.startswith("/*", i):
            depth = 1
            i += 2
            blank(start, i)
        elif source.startswith('"""', i):
            quote = '"""'
            i += 3
            if mask_strings:
                blank(start, i)
        elif source[i] in ("'", '"'):
            quote = source[i]
            i += 1
            if mask_strings:
                blank(start, i)
        else:
            i += 1
    return "".join(out)



def kotlin_class_owners(code: str):
    """Return the direct class owner at an offset in comment/string-masked Kotlin.

    Every brace participates, so a local function or anonymous object cannot borrow its
    enclosing test class's method identity. Class headers may contain parenthesized lambdas.
    Unsupported/ambiguous headers have no class owner and therefore supply no tags.
    """
    class_openings = {}
    for declaration in re.finditer(r"(?<![:\w])\bclass\s+([A-Za-z_]\w*)", code):
        nesting = 0
        for token in re.finditer(r"[{}()[\]]|\b(?:class|fun|val|var|object)\b", code[declaration.end():]):
            value = token.group()
            if value in ("(", "["):
                nesting += 1
            elif value in (")", "]"):
                nesting -= 1
            elif nesting == 0:
                if value == "{":
                    class_openings[declaration.end() + token.start()] = declaration.group(1)
                break
    stack, spans = [], []
    for brace in re.finditer(r"[{}]", code):
        if brace.group() == "{":
            parent = stack[-1][1] if stack else ()
            name = class_openings.get(brace.start())
            owner = parent + (name,) if name is not None and parent is not None else None
            stack.append((brace.start(), owner))
        elif stack:
            start, owner = stack.pop()
            spans.append((start, brace.start(), owner))

    def owner_at(position: int):
        enclosing = [(start, owner) for start, end, owner in spans if start < position < end]
        return max(enclosing, key=lambda item: item[0])[1] if enclosing else ()

    return owner_at


def verifies_ids(service: Path, classname: str, name: str) -> list[str]:
    """Requirement ids a test case declares, from its source tag or its Playwright title."""
    found = set(VERIFIES_TITLE.findall(name))
    source_path = test_definition_path(service, classname)
    if source_path is not None:
        source = mask_kotlin_comments((service / source_path).read_text(errors="replace"))
        declarations = mask_kotlin_comments(source, mask_strings=True)
        expected_owner = tuple(classname.rsplit(".", 1)[-1].split("$"))
        owner_at = kotlin_class_owners(declarations)

        def annotation_ids(start: int, end: int) -> set[str]:
            ids = set()
            # Locate tokens in code, then read only THAT annotation's literal argument.
            # Scanning raw annotation blocks also credits @Tag examples inside @DisplayName.
            for token in re.finditer(r"@Tag\b", declarations[start:end]):
                tag = VERIFIES_TAG.match(source, start + token.start())
                if tag is not None and tag.end() <= end:
                    ids.add(tag.group(1))
            return ids

        # A class tag applies to that class and its nested tests, never a sibling/parent.
        for match in re.finditer(r"((?:[ \t]*@[A-Za-z][^\n]*\n)+)[ \t]*(?:\w+[ \t]+)*class[ \t]+([A-Za-z_]\w*)\b", declarations):
            parent = owner_at(match.start())
            if parent is not None:
                declared_owner = parent + (match.group(2),)
                if expected_owner[:len(declared_owner)] == declared_owner:
                    found.update(annotation_ids(match.start(1), match.end(1)))
        method = re.sub(r"\(\)$", "", re.sub(r"\s*\[[^]]*]\s*$", "", name)).strip()
        if method:
            for match in re.finditer(r"((?:[ \t]*@[A-Za-z][^\n]*\n)+)[ \t]*(?:\w+[ \t]+)*fun[ \t]+`?" + re.escape(method) + r"`?\s*\(", declarations):
                if owner_at(match.start()) == expected_owner:
                    found.update(annotation_ids(match.start(1), match.end(1)))
    return sorted(found)[:MAX_VERIFIES]


def test_cases(component: str, service: Path) -> list[dict]:
    """Emit secret-free observations with stable identity and verified test-source provenance."""
    result = []
    root = service / "build" / "test-results"
    for task, tree in junit_suites(root):
        for case in tree.findall(".//testcase"):
            name = case.attrib.get("name", "unknown")
            classname = case.attrib.get("classname", tree.attrib.get("name", "unknown"))
            kind = classify(name, classname, task, component, service)
            definition = re.sub(r"\s*(?:\[[^]]*]|\([^)]*\))\s*$", "", name).strip() or name
            identity = f"{component}\0{kind}\0{classname}\0{definition}"
            state = "skipped" if case.find("skipped") is not None else "failed" if (
                case.find("failure") is not None or case.find("error") is not None
            ) else "passed"
            # Playwright's JUnit `includeRetries` format nests prior failed attempts under an
            # eventually passing testcase, and later terminal failures under a failed testcase.
            # Read only the element kind and numeric duration:
            # message/type, stackTrace, stdout/stderr and attachments can contain fixtures,
            # endpoints or tokens and never enter canonical evidence.
            retry_failures = [
                child for child in case
                if child.tag in {"flakyFailure", "flakyError"}
            ] if state == "passed" else []
            terminal_reruns = [
                child for child in case
                if child.tag in {"rerunFailure", "rerunError"}
            ] if state == "failed" else []
            nested_attempts = retry_failures or terminal_reruns
            nested_durations = [junit_duration_ms(child.attrib.get("time"), required=True) for child in nested_attempts]
            nested_duration_ms = safe_sum_duration_ms(nested_durations)
            testcase_duration_ms = junit_duration_ms(case.attrib.get("time"))
            testcase_duration_valid = testcase_duration_ms is not None
            base_duration_ms = testcase_duration_ms if testcase_duration_ms is not None else 0
            total_duration_ms = safe_sum_duration_ms([testcase_duration_ms, nested_duration_ms])
            item = {
                "fingerprint": hashlib.sha256(identity.encode()).hexdigest()[:24],
                "kind": kind, "classname": classname, "name": definition, "state": state,
                # The testcase attribute is the final pass or first terminal failure. Add valid
                # nested attempts so duration remains the total cost of this observation.
                "durationMs": total_duration_ms if total_duration_ms is not None else base_duration_ms,
            }
            if retry_failures and testcase_duration_valid and nested_duration_ms is not None and total_duration_ms is not None:
                item.update({
                    "retryFlaky": True,
                    "failedAttemptCount": len(retry_failures),
                    "failedAttemptDurationMs": nested_duration_ms,
                })
            source_path = test_definition_path(service, classname)
            if source_path is not None:
                item["testDefinitionPath"] = source_path
            declared = verifies_ids(service, classname, name)
            if declared:
                item["verifies"] = declared
            result.append(item)
    return sorted(result, key=lambda item: (item["fingerprint"], item["state"]))


def escaped_failure_recall(
    suite_evidence: list[dict],
    full_suite_cases: list[dict],
    candidate_fingerprints: list[str],
    *,
    full_suite_complete: bool,
) -> dict:
    """Evaluate shadow candidates only against a complete, reconciled full-suite oracle.

    This helper deliberately does not publish test-impact evidence. Until a versioned mapping
    producer and an independent completion marker exist, the run envelope must remain the v1
    ``unknown``/``unavailable`` state. The controls here establish the recall arithmetic that a
    future producer has to satisfy without allowing a partial JUnit report to look authoritative.
    """
    if full_suite_complete is not True:
        raise ValueError("test-impact recall requires an explicit completed full-suite result")
    if not suite_evidence or not full_suite_cases:
        raise ValueError("test-impact recall requires non-empty full-suite evidence")
    if not isinstance(candidate_fingerprints, list):
        raise ValueError("test-impact candidates must be a deterministic list of fingerprints")

    totals = {key: 0 for key in ("discovered", "executed", "passed", "failed", "skipped", "errors")}
    for suite in suite_evidence:
        if not isinstance(suite, dict):
            raise ValueError("test-impact suite evidence is malformed")
        if suite.get("kind") not in SUITE_KINDS:
            raise ValueError("test-impact suite kind is invalid")
        counts = [suite.get(key) for key in totals]
        if any(not isinstance(value, int) or isinstance(value, bool) or value < 0 for value in counts):
            raise ValueError("test-impact suite counts must be non-negative integers")
        duration_ms = suite.get("durationMs")
        if not isinstance(duration_ms, int) or isinstance(duration_ms, bool) or duration_ms < 0:
            raise ValueError("test-impact suite duration must be a non-negative integer")
        if suite["executed"] + suite["skipped"] != suite["discovered"]:
            raise ValueError("test-impact suite discovery does not reconcile with execution")
        if suite["passed"] + suite["failed"] + suite["errors"] != suite["executed"]:
            raise ValueError("test-impact suite execution does not reconcile with outcomes")
        expected_state = ("failed" if suite["failed"] + suite["errors"] else
                          "skipped" if suite["executed"] == 0 else "passed")
        if suite.get("state") != expected_state:
            raise ValueError("test-impact suite state does not reconcile with outcomes")
        for key in totals:
            totals[key] += suite[key]

    for case in full_suite_cases:
        if (not isinstance(case, dict)
                or not isinstance(case.get("fingerprint"), str)
                or not re.fullmatch(r"[0-9a-f]{24}", case["fingerprint"])
                or case.get("state") not in {"passed", "failed", "skipped"}):
            raise ValueError("test-impact full-suite case evidence is malformed")
    if totals["discovered"] != len(full_suite_cases):
        raise ValueError("test-impact full-suite case count does not reconcile with suite discovery")
    case_states = {
        state: sum(case["state"] == state for case in full_suite_cases)
        for state in ("passed", "failed", "skipped")
    }
    if (totals["passed"] != case_states["passed"]
            or totals["failed"] + totals["errors"] != case_states["failed"]
            or totals["skipped"] != case_states["skipped"]):
        raise ValueError("test-impact full-suite testcase outcomes do not reconcile with suite totals")

    if any(not isinstance(item, str) or not re.fullmatch(r"[0-9a-f]{24}", item)
           for item in candidate_fingerprints):
        raise ValueError("test-impact candidate fingerprint is invalid")
    candidates = set(candidate_fingerprints)
    if len(candidates) != len(candidate_fingerprints):
        raise ValueError("test-impact candidate fingerprints must be unique")
    executed = {case["fingerprint"] for case in full_suite_cases if case["state"] != "skipped"}
    if not candidates.issubset(executed):
        raise ValueError("test-impact candidates must be observed in the executed full suite")

    failures = {case["fingerprint"] for case in full_suite_cases if case["state"] == "failed"}
    captured = failures & candidates
    escaped = failures - candidates
    return {
        # A fingerprint is the selectable test identity. Parameterized JUnit invocations may
        # legitimately share one, so compare candidates and failures in that same unit rather
        # than manufacturing savings by comparing fingerprints with raw invocation rows.
        "fullSuiteTestCount": len(executed),
        "candidateCount": len(candidates),
        "fullSuiteFailureCount": len(failures),
        "capturedFailureCount": len(captured),
        "escapedFailureCount": len(escaped),
        "recall": len(captured) / len(failures) if failures else None,
    }


def coverage(service: Path) -> dict | None:
    # CI supplies the actual render step outcome; interrupted/failed evidence is unknown.
    outcome = os.environ.get("OPENBANK_COVERAGE_REPORT_OUTCOME")
    if outcome is not None and outcome != "success":
        return None
    report = service / "build" / "reports" / "kover" / "report.xml"
    if not report.exists():
        return None
    root = ET.parse(report).getroot()
    counters = {node.attrib["type"].lower(): node.attrib for node in root.findall("counter")}
    def value(kind: str) -> dict:
        item = counters.get(kind, {})
        covered, missed = int(item.get("covered", 0)), int(item.get("missed", 0))
        return {"covered": covered, "missed": missed, "percentage": round(covered * 100 / (covered + missed), 2) if covered + missed else None}
    return {"source": str(report), "lines": value("line"), "branches": value("branch")}


def declared_infrastructure(service: Path, schema_version: int = 1) -> list[str]:
    sources = [path.read_text(errors="ignore") for path in service.glob("src/test/**/*.kt")]
    text = "\n".join(sources)
    build_file = service / "build.gradle.kts"
    build = build_file.read_text(errors="ignore") if build_file.exists() else ""
    values = set()
    if "PostgreSQLContainer" in text or "testcontainers.postgresql" in build: values.add("postgres")
    if "RedpandaContainer" in text or "testcontainers.redpanda" in build: values.add("redpanda")
    if re.search(r"valkey|redis", text, re.I) and "GenericContainer" in text: values.add("valkey")

    # Services using the shared test resources no longer declare the container
    # classes or dependencies locally. Count only resources actually attached to
    # a test, not an unused import or a mention in a comment.
    shared_resources = {
        "PostgresTestResource": {"postgres"},
        "PostgresRedisTestResource": {"postgres", "valkey"},
        "PostgresRedpandaTestResource": {"postgres", "redpanda"},
        "PostgresRedpandaRedisTestResource": {"postgres", "redpanda", "valkey"},
    }
    for source in sources:
        for name, infrastructure in shared_resources.items():
            imported = re.search(rf"(?m)^import com\.openbank\.libs\.testing\.containers\.{name}\s*$", source)
            attached = re.search(rf"(?m)^\s*@QuarkusTestResource\s*\(\s*(?:value\s*=\s*)?{name}::class\b", source)
            if imported and attached:
                values.update(infrastructure)
        if schema_version == 2 and re.search(r"(?m)^\s*@QuarkusTestResource\s*\(\s*(?:value\s*=\s*)?(?:ScaOidcTestResource|CatalogPensionOidcTestResource)::class\b", source):
            values.add("keycloak")
    return [name for name in ("postgres", "redpanda", "valkey", "keycloak") if name in values]


def runtime_image_identity(image: str) -> str:
    """Collapse Docker's canonical-library spelling for lifecycle deduplication only.

    Testcontainers records the image requested by the test (normally ``postgres:tag``),
    while Docker's event stream expands the same reference to
    ``docker.io/library/postgres:tag``.  These are one container, not two observations.
    Keep the original image in the published event for provenance; only the comparison key
    is normalized, and do not rewrite arbitrary registry names.
    """
    for prefix in ("docker.io/library/", "index.docker.io/library/"):
        if image.startswith(prefix):
            return image[len(prefix):]
    return image


def public_runtime_image(resource: str, image: object) -> str:
    """Project an untrusted image reference onto a safe runtime label.

    The raw Docker/Testcontainers image can contain an internal registry hostname,
    namespace, or (for a malformed local test input) credentials.  The aggregate
    needs only the declared runtime family plus an optional immutable digest or
    ordinary tag to reconcile its lifecycle; publishing the original reference
    would turn a CI evidence artifact into an inventory of private infrastructure.
    """
    reference = str(image).rsplit("/", 1)[-1]
    digest = re.search(r"@sha256:([0-9a-f]{64})$", reference, re.I)
    if digest:
        return f"{resource}@sha256:{digest.group(1).lower()}"
    tag = re.search(r":([A-Za-z0-9][A-Za-z0-9._-]{0,127})$", reference)
    return f"{resource}:{tag.group(1)}" if tag else resource


def observations(service: Path, schema_version: int = 1) -> list[dict]:
    infrastructure_vocabulary = infrastructure_for_version(schema_version)
    result = []
    for file in (service / "build" / "test-intelligence" / "runtime").rglob("*.jsonl"):
        for line in file.read_text().splitlines():
            try:
                item = json.loads(line)
                if not isinstance(item, dict):
                    continue
                item.pop("schemaVersion", None)
                if "observedAtUnix" in item:
                    image = str(item.get("image", ""))
                    resource = "postgres" if "postgres" in image else "redpanda" if "redpanda" in image else "valkey" if re.search(r"valkey|redis", image, re.I) else "keycloak" if schema_version == 2 and re.search(r"(?:^|/)keycloak(?::|@|$)", image, re.I) else None
                    lifecycle = {"start": "started", "die": "stopped"}.get(item.get("lifecycle"))
                    if resource and lifecycle:
                        # Docker's daemon id is a transient correlation key only. It never
                        # reaches the schema-valid observation returned below: an envelope
                        # must not disclose a container identity, but two different daemon
                        # containers of the same image must not be merged accidentally.
                        result.append((1, {"resource": resource, "image": public_runtime_image(resource, image), "lifecycle": lifecycle,
                                          "observedAt": datetime.fromtimestamp(int(item["observedAtUnix"]), timezone.utc).isoformat().replace("+00:00", "Z"),
                                          "_dockerContainerId": item.get("containerId")}))
                else:
                    # A resource's own recorder marks readiness and carries the
                    # stronger lifecycle observation than Docker's raw daemon
                    # stream. Keep that provenance only while deduplicating;
                    # the published schema deliberately contains no host data.
                    resource = item.get("resource")
                    if not isinstance(resource, str) or resource not in infrastructure_vocabulary:
                        # Same rule the Docker branch above already applies: a resource
                        # outside this version's vocabulary (for example opa) is not
                        # observed. Passing it through made validate_envelope raise, so ONE
                        # out-of-vocabulary recorder line cost the service its whole
                        # envelope, and Admin-UI deploy refuses to bake an artifact with
                        # no run.json (#11850). Never echo a recorder-supplied value to CI logs.
                        print("collect-test-run-evidence: ignoring unsupported runtime resource", file=sys.stderr)
                        continue
                    # The recorder may supply the same transient Docker id as the daemon
                    # stream. Keep it only for exact in-process correlation; never publish it.
                    container_id = item.pop("containerId", None)
                    if file.name == "testcontainers.jsonl" and container_id:
                        item["_dockerContainerId"] = container_id
                    item["image"] = public_runtime_image(resource, item.get("image", ""))
                    result.append((0 if file.name == "testcontainers.jsonl" else 1, item))
            except (json.JSONDecodeError, ValueError, OverflowError, TypeError):
                continue
    normalized = []
    for priority, item in result:
        try:
            required = {"resource", "image", "lifecycle", "observedAt"}
            allowed = required | {"resourceScopeId", "reprovisions", "_dockerContainerId"}
            if (not required.issubset(item) or set(item) - allowed
                    or item["resource"] not in infrastructure_vocabulary
                    or item["lifecycle"] not in {"started", "stopped"}
                    or not isinstance(item["image"], str) or not item["image"]):
                continue
            if "resourceScopeId" in item and not re.fullmatch(
                r"[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
                str(item["resourceScopeId"]),
            ):
                continue
            if "reprovisions" in item and (
                item["lifecycle"] != "stopped" or type(item["reprovisions"]) is not int
                or item["reprovisions"] < 1
            ):
                continue
            observed_at = parse_timestamp(item["observedAt"], "testInfrastructure.observed.observedAt")
        except (KeyError, TypeError, ValueError):
            continue
        normalized.append((priority, observed_at, item))
    normalized.sort(key=lambda entry: (entry[0], entry[1]))

    def same_lifecycle(observed_at: datetime, item: dict, previous_at: datetime, previous: dict) -> bool:
        return (
            item["resource"] == previous["resource"]
            and runtime_image_identity(item["image"]) == runtime_image_identity(previous["image"])
            and item["lifecycle"] == previous["lifecycle"]
            and abs(observed_at - previous_at) <= RUNTIME_OBSERVATION_DUPLICATE_WINDOW
        )

    # First deduplicate recorder records only. Different opaque scopes are different logical
    # resource managers even when their lifecycle events happen together.
    recorder = []
    docker = []
    for priority, observed_at, item in normalized:
        (docker if priority else recorder).append((observed_at, item))
    deduplicated_recorder = []
    for observed_at, item in recorder:
        duplicate = any(
            same_lifecycle(observed_at, item, previous_at, previous)
            and item.get("_dockerContainerId") == previous.get("_dockerContainerId")
            and (not item.get("resourceScopeId") or not previous.get("resourceScopeId")
                 or item["resourceScopeId"] == previous["resourceScopeId"])
            for previous_at, previous in deduplicated_recorder
        )
        if not duplicate:
            deduplicated_recorder.append((observed_at, item))

    # Exact container identity wins even when readiness delayed the recorder timestamp.
    # Old recorder files have no id; preserve their conservative one-to-one time pairing.
    # Never infer an id for a recorder that supplied a different one.
    published = list(deduplicated_recorder)
    for observed_at, item in docker:
        docker_id = item.get("_dockerContainerId")
        exact_matches = [previous for _, previous in deduplicated_recorder
                         if docker_id and previous.get("_dockerContainerId") == docker_id
                         and previous["resource"] == item["resource"]
                         and runtime_image_identity(previous["image"]) == runtime_image_identity(item["image"])
                         and previous["lifecycle"] == item["lifecycle"]]
        exact_docker_count = sum(1 for _, other in docker
                                 if docker_id and other.get("_dockerContainerId") == docker_id
                                 and other["resource"] == item["resource"]
                                 and runtime_image_identity(other["image"]) == runtime_image_identity(item["image"])
                                 and other["lifecycle"] == item["lifecycle"])
        if len(exact_matches) == 1 and exact_docker_count == 1:
            continue
        if exact_matches:
            # Duplicate exact claims are ambiguous; a nearby legacy recorder must
            # not make that ambiguity disappear.
            published.append((observed_at, item))
            continue
        matches = [(previous_at, previous) for previous_at, previous in deduplicated_recorder
                   if not previous.get("_dockerContainerId")
                   and same_lifecycle(observed_at, item, previous_at, previous)]
        same_recorder_raw_count = sum(
            1 for other_at, other in docker
            if same_lifecycle(other_at, other, matches[0][0], matches[0][1])
        ) if len(matches) == 1 else 0
        if len(matches) == 1 and (not docker_id or same_recorder_raw_count == 1):
            continue
        published.append((observed_at, item))

    return [{key: value for key, value in item.items() if key != "_dockerContainerId"}
            for _, item in sorted(published, key=lambda entry: entry[0])]


def trace_contract_evidence(service: Path) -> list[dict]:
    """Project only markers emitted by an executed, successfully asserted TraceContract."""
    marker = re.compile(r"(?m)^OPENBANK_TRACE_CONTRACT_V1:([a-z0-9][a-z0-9._-]{0,63})$")
    results: dict[str, dict] = {}
    root = service / "build" / "test-results"
    for _, tree in junit_suites(root):
        failed = int(tree.attrib.get("failures", 0)) + int(tree.attrib.get("errors", 0)) > 0
        output = "\n".join(node.text or "" for node in tree.findall(".//system-out"))
        for contract_id in marker.findall(output):
            row = results.setdefault(contract_id, {"failed": False, "markers": 0})
            row["failed"] = row["failed"] or failed
            row["markers"] += 1
    return [{
        "kind": "trace", "state": "failed" if row["failed"] else "passed",
        "source": f"trace-contract:{contract_id}",
        "detail": f"{row['markers']} executed marker(s); JUnit suite {'failed' if row['failed'] else 'passed'}",
    } for contract_id, row in sorted(results.items())]


def pitest_mutation_score(detected: int, total: int) -> int | None:
    """Return PIT's integer score: detected mutants, rounded half up."""
    return (detected * 100 + total // 2) // total if total else None


def visual_evidence(report: str, diff_artifact: str | None = None) -> dict:
    """One `visual` row from the visual lane's own JUnit file (ADR-0359).

    The verdict is the screenshot comparisons, counted per testcase: a lane that ran zero
    comparisons is `not-run`, never a pass, and an absent or unparsable report is absence,
    not success. The report deliberately lives outside build/test-results so the same cases
    are not ALSO counted as e2e suite evidence.
    """
    source = "playwright-visual:openbank-admin-ui"
    path = Path(report)
    try:
        cases = ET.parse(path).getroot().iter("testcase") if path.exists() else None
    except ET.ParseError:
        cases = None
    if cases is None:
        return {"kind": "visual", "state": "not-run", "source": source, "detail": "visual JUnit report absent or unparsable"}
    total = failed = skipped = 0
    for case in cases:
        total += 1
        if case.find("skipped") is not None:
            skipped += 1
        elif case.find("failure") is not None or case.find("error") is not None:
            failed += 1
    executed = total - skipped
    if executed == 0:
        return {"kind": "visual", "state": "not-run", "source": source, "detail": f"0/{total} screenshot comparisons executed"}
    detail = f"{executed - failed}/{executed} screenshots matched committed baselines"
    if failed and diff_artifact:
        detail += f"; diff images retained as artifact {diff_artifact}"
    return {"kind": "visual", "state": "failed" if failed else "passed", "source": source, "detail": detail}


MCP_CHANNELS = {"mcp"}
MCP_JOURNEY_SOURCES = {"read-revoke": "journey:mcp-customer-read", "read-only": "journey:mcp-customer-read",
                       "verify-proposal": "journey:mcp-propose-approve", "propose": "journey:mcp-propose-approve"}
MCP_ATTACK_SOURCE = "attack-suite:mcp-harness"


def mcp_channel_evidence(summaries: list[str], not_configured: str | None = None,
                         exclusions: dict[str, str] | None = None) -> list[dict]:
    """Customer MCP channel evidence (issue #16617 layer 8) from the harness's run summaries.

    A lane that did not run is `not-run` with the reason, never absent and never passed. An ACTIVE
    attack that could not run (harness exit 3) is `blocked`: coverage the run did not have is not
    a pass. Each executed lane carries a threshold denominator so the Admin UI projection keeps a
    pass only when something was actually evaluated."""
    if not_configured is not None:
        detail = f"not configured: {not_configured}"[:300]
        return [{"kind": "synthetic", "state": "not-run", "source": source, "detail": detail, "channel": "mcp"}
                for source in ("journey:mcp-customer-read", MCP_ATTACK_SOURCE)]
    evidence = []
    for path in summaries:
        file = Path(path)
        try:
            summary = json.loads(file.read_text()) if file.exists() else None
        except json.JSONDecodeError:
            summary = None
        valid = (isinstance(summary, dict) and summary.get("schemaVersion") == 1 and summary.get("channel") == "mcp"
                 and summary.get("lane") in {"journey", "attacks"}
                 and all(type(summary.get(k)) is int and summary[k] >= 0 for k in ("passed", "failed", "notCovered", "exitCode")))
        if not valid:
            evidence.append({"kind": "synthetic", "state": "not-run", "source": MCP_ATTACK_SOURCE if "attack" in file.name else "journey:mcp-customer-read",
                             "detail": "MCP harness summary absent or unreadable", "channel": "mcp"})
            continue
        if summary["lane"] == "journey":
            source = MCP_JOURNEY_SOURCES.get(summary.get("mode"))
            if source is None:
                raise ValueError("MCP journey summary names an unknown mode")
        else:
            source = MCP_ATTACK_SOURCE
        evaluated = summary["passed"] + summary["failed"]
        skipped = summary.get("skippedActive") if isinstance(summary.get("skippedActive"), list) else []
        excluded = [c for c in skipped if c in (exclusions or {})]
        # Exit 3 is excused only when every skipped ACTIVE case is a declared exclusion.
        uncovered = summary["exitCode"] == 3 and (len(excluded) < len(skipped) or not excluded)
        failed = summary["failed"] > 0 or summary["exitCode"] not in {0, 3}
        state = ("failed" if failed else "blocked" if uncovered
                 else "unknown" if evaluated == 0 else "passed")
        not_covered = summary["notCovered"] - len(excluded)
        detail = (f"{summary['passed']}/{evaluated} checks passed, {summary['failed']} failed, "
                  f"{not_covered} not covered (PENDING/SKIP; never counted as passed)"
                  + (f", {len(excluded)} excluded by design: {', '.join(excluded)}" if excluded else ""))
        evidence.append({"kind": "synthetic", "state": state, "source": source, "detail": detail, "channel": "mcp",
                         **({"thresholdResults": {"evaluated": evaluated, "breached": summary["failed"]}} if evaluated else {})})
    return evidence


def specialized_evidence(
    performance_summary: str | None,
    mutation_report: str | None,
    performance_not_run_detail: str | None = None,
    mutation_threshold: float | None = None,
    synthetic_summary: str | None = None,
    synthetic_journey: str | None = None,
    suite_evidence: list[dict] | None = None,
    browser_vitals: str | None = None,
    synthetic_variant: str | None = None,
) -> list[dict]:
    specialized = []
    if performance_summary:
        summary_file = Path(performance_summary)
        summary = json.loads(summary_file.read_text()) if summary_file.exists() else None
        thresholds = [value for metric in (summary or {}).get("metrics", {}).values()
                      for value in (metric.get("thresholds") or {}).values()]
        # k6 summary-export encodes a crossed threshold as bare True (and a passing
        # threshold as False). Accept the older object fixture form too.
        failed = sum(1 for value in thresholds if value is True or (isinstance(value, dict) and value.get("ok") is False))
        detail = (performance_not_run_detail or "performance summary absent") if summary is None \
            else f"{len(thresholds)} threshold result(s), {failed} breached"
        specialized.append({
            "kind": "performance",
            "state": "not-run" if summary is None else "unknown" if not thresholds else "failed" if failed else "passed",
            "source": str(summary_file),
            "detail": detail,
            **({"thresholdResults": {"evaluated": len(thresholds), "breached": failed}} if thresholds else {}),
        })
    if mutation_report:
        mutation_file = Path(mutation_report)
        if mutation_file.exists():
            root = ET.parse(mutation_file).getroot()
            mutations = root.findall(".//mutation")
            detected = sum(1 for item in mutations if item.attrib.get("status") in {"KILLED", "TIMED_OUT"})
            score = pitest_mutation_score(detected, len(mutations))
            state = "skipped" if not mutations else (
                "failed" if mutation_threshold is not None and score is not None and score < mutation_threshold else "passed"
            )
            target = f", target {mutation_threshold:g}%" if mutation_threshold is not None else ""
            specialized.append({"kind": "mutation", "state": state,
                                "source": str(mutation_file),
                                "detail": f"{detected}/{len(mutations)} detected ({score if score is not None else 'n/a'}%{target})"})
        else:
            specialized.append({"kind": "mutation", "state": "not-run", "source": str(mutation_file), "detail": "mutation report absent"})
    if synthetic_summary:
        if not synthetic_journey or not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?", synthetic_journey):
            raise ValueError("--synthetic-summary requires a valid --synthetic-journey id")
        summary_file = Path(synthetic_summary)
        summary = json.loads(summary_file.read_text()) if summary_file.exists() else None
        thresholds = [value for metric in (summary or {}).get("metrics", {}).values()
                      for value in (metric.get("thresholds") or {}).values()]
        failed = sum(1 for value in thresholds if value is True or
                     (isinstance(value, dict) and value.get("ok") is False))
        specialized.append({
            "kind": "synthetic",
            "state": "not-run" if summary is None else "unknown" if not thresholds else "failed" if failed else "passed",
            "source": f"journey:{synthetic_journey}",
            "detail": "synthetic summary absent" if summary is None else
                      f"{len(thresholds)} threshold result(s), {failed} breached",
            **({"thresholdResults": {"evaluated": len(thresholds), "breached": failed}} if thresholds else {}),
        })
    elif synthetic_journey:
        if not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?", synthetic_journey):
            raise ValueError("--synthetic-journey must be a valid journey id")
        e2e = next((item for item in (suite_evidence or []) if item["kind"] == "e2e"), None)
        vital_file = Path(browser_vitals) if browser_vitals else None
        try:
            vitals = json.loads(vital_file.read_text()) if vital_file and vital_file.exists() else None
        except json.JSONDecodeError:
            vitals = None
        metrics = (vitals or {}).get("metrics") if (vitals or {}).get("schemaVersion") == 1 and (vitals or {}).get("journey") == synthetic_journey else None
        sidecar_variant = (vitals or {}).get("browser")
        if synthetic_variant and synthetic_variant not in {"chromium", "firefox", "webkit"}:
            raise ValueError("--synthetic-variant must be a supported browser engine")
        if synthetic_variant and sidecar_variant and sidecar_variant != synthetic_variant:
            raise ValueError("browser vitals sidecar does not match --synthetic-variant")
        variant = synthetic_variant or sidecar_variant
        # A zero CLS is a valid, stable page. A zero FCP is not a paint observation:
        # k6's summary export uses it for an unavailable paint metric. Do not turn that
        # absence into a passing browser-performance verdict (#7371).
        valid = (variant in {"chromium", "firefox", "webkit"} and isinstance(metrics, dict)
                 and isinstance(metrics.get("fcpMs"), (int, float)) and metrics["fcpMs"] > 0
                 and isinstance(metrics.get("cls"), (int, float)) and metrics["cls"] >= 0)
        state = e2e["state"] if e2e and e2e["state"] == "failed" else "passed" if e2e and valid else "not-run"
        detail = (f"{e2e['executed']}/{e2e['discovered']} browser E2E checks; FCP {round(metrics['fcpMs'])}ms, CLS {metrics['cls']:.3f}"
                  if e2e and valid else "browser Web Vitals sample absent or unattributable" if e2e else "browser E2E JUnit report absent")
        attestation = build_attestation_from(vitals)
        if attestation and not attestation["matched"]:
            # The run was asked to prove one build and saw another (or none). Whatever else passed,
            # it did not validate the requested build, so it must never read as a pass for it.
            state = "failed" if e2e else "not-run"
            detail = (f"deployed build {attestation['observedSha'] or 'attestation unavailable'} "
                      f"does not match requested {attestation['requestedSha']}")
        specialized.append({"kind": "synthetic", "state": state,
                            "source": f"journey:{synthetic_journey}", "detail": detail,
                            **({"variant": variant} if variant else {}),
                            **({"buildAttestation": attestation} if attestation else {})})
    return specialized


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--service")
    parser.add_argument("--out")
    parser.add_argument("--component")
    # v1 remains the default until all readers have been upgraded and deployed.
    parser.add_argument("--schema-version", type=int, choices=(1, 2), default=1)
    parser.add_argument("--performance-summary")
    parser.add_argument("--performance-not-run-detail")
    parser.add_argument("--mutation-report")
    parser.add_argument("--mutation-threshold", type=float)
    parser.add_argument("--synthetic-summary")
    parser.add_argument("--synthetic-journey")
    parser.add_argument("--synthetic-variant")
    parser.add_argument("--browser-vitals")
    parser.add_argument("--browser-report-dir")
    parser.add_argument("--visual-report")
    parser.add_argument("--visual-diff-artifact")
    parser.add_argument("--mcp-summary", action="append", default=[])
    parser.add_argument("--mcp-not-configured")
    parser.add_argument("--mcp-exclusions", help="JSON object {case id: reason} of by-design exclusions for this lane")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        subprocess.run(
            [sys.executable, str(Path(__file__).with_name("test-keycloak-test-intelligence.py"))],
            check=True,
        )
        with tempfile.TemporaryDirectory() as directory:
            service = Path(directory)
            runtime = service / "build/test-intelligence/runtime"
            runtime.mkdir(parents=True)
            (runtime / "docker-events.jsonl").write_text(
                '{"image":"docker.io/library/postgres:16.3-alpine","containerId":"pg-one","lifecycle":"start","observedAtUnix":1787433000}\n'
                '{"image":"docker.io/library/postgres:16.3-alpine","containerId":"pg-one","lifecycle":"die","observedAtUnix":1787433060}\n'
                # These are two physical daemon containers near the second shared
                # recorder start. They must not disappear merely because the published
                # schema intentionally redacts their identities.
                '{"image":"docker.io/library/postgres:16.3-alpine","containerId":"pg-two","lifecycle":"start","observedAtUnix":1787433010}\n'
                '{"image":"docker.io/library/postgres:16.3-alpine","containerId":"pg-three","lifecycle":"start","observedAtUnix":1787433010}\n'
            )
            # The shared recorder and daemon event stream observe the same
            # lifecycle at slightly different instants. Keep one event per
            # lifecycle rather than inflating the UI's runtime evidence count.
            test_runtime = runtime / "test"
            test_runtime.mkdir()
            (test_runtime / "testcontainers.jsonl").write_text(
                # The shared recorder may be configured through an internal image
                # mirror. Its hostname/namespace are not allowed in the aggregate.
                '{"schemaVersion":1,"resource":"postgres","image":"registry.openbank.invalid/team/postgres:16.3-alpine","lifecycle":"started","observedAt":"2026-08-22T21:10:01Z","resourceScopeId":"11111111-1111-4111-8111-111111111111"}\n'
                '{"schemaVersion":1,"resource":"postgres","image":"postgres:16.3-alpine","lifecycle":"stopped","observedAt":"2026-08-22T21:11:01Z","resourceScopeId":"11111111-1111-4111-8111-111111111111"}\n'
                '{"schemaVersion":1,"resource":"postgres","image":"postgres:16.3-alpine","lifecycle":"started","observedAt":"2026-08-22T21:10:10Z","resourceScopeId":"22222222-2222-4222-8222-222222222222"}\n'
                # A recorder outside the schema vocabulary (sca/settlement record opa and
                # keycloak) must be dropped, not fail the whole envelope (#11850).
                '{"schemaVersion":1,"resource":"opa","image":"openpolicyagent/opa:1.23.3","lifecycle":"started","observedAt":"2026-08-22T21:10:20Z"}\n'
                '{"schemaVersion":1,"resource":{"unexpected":"object"},"lifecycle":"started"}\n'
                '["unexpected", "record"]\n'
            )
            performance = service / "perf.json"
            # This is k6's actual summary-export form: true means the threshold was crossed.
            performance.write_text('{"metrics":{"http_req_duration":{"thresholds":{"p(95)<500":true}}}}')
            mutation = service / "mutations.xml"
            mutation.write_text('<mutations><mutation status="KILLED"/><mutation status="SURVIVED"/></mutations>')
            rounded_mutation = service / "rounded-mutations.xml"
            rounded_mutation.write_text(
                "<mutations>"
                + '<mutation status="KILLED"/>' * 4
                + '<mutation status="TIMED_OUT"/>'
                + '<mutation status="SURVIVED"/>' * 3
                + "</mutations>"
            )
            # Negative control for the report discovery itself: a vitest/Playwright
            # `<testsuites>` file is not named TEST-*.xml, and globbing that Gradle
            # convention reported an empty Admin UI envelope while its suites passed.
            for task, payload in (
                ("test", '<testsuites name="vitest" tests="2" failures="1" errors="0" skipped="0" time="1.5">'
                          '<testsuite name="unit" tests="2" failures="1" errors="0" skipped="0" time="1.5">'
                          '<testcase classname="com.openbank.GuardTest" name="allows" time="0.5"/>'
                          '<testcase classname="com.openbank.GuardTest" name="denies" time="1.0"><failure/></testcase>'
                          '<system-out>OPENBANK_TRACE_CONTRACT_V1:failed-contract\n'
                          'OPENBANK_TRACE_CONTRACT_V1:customer supplied trace id</system-out>'
                          '</testsuite></testsuites>'),
                ("e2e", '<testsuites name="playwright" tests="1" failures="0" errors="0" skipped="0" time="3.25">'
                        '<testsuite name="nav" tests="1" failures="0" errors="0" skipped="0" time="3.25">'
                        '<testcase classname="nav.spec.ts" name="loads" time="2">'
                        '<flakyFailure message="customer fixture leaked" type="FAILURE" time="0.75">'
                        '<stackTrace>PRIVATE_STACK_TOKEN</stackTrace><system-out>PRIVATE_STDOUT_TOKEN</system-out>'
                        '</flakyFailure>'
                        '<flakyError message="internal endpoint leaked" type="ERROR" time="0.5">'
                        '<stackTrace>PRIVATE_ERROR_TOKEN</stackTrace><system-err>PRIVATE_STDERR_TOKEN</system-err>'
                        '</flakyError></testcase>'
                        '<system-out>OPENBANK_TRACE_CONTRACT_V1:public-edge</system-out>'
                        '</testsuite></testsuites>'),
            ):
                directory = service / "build/test-results" / task
                directory.mkdir(parents=True, exist_ok=True)
                (directory / f"{task}.xml").write_text(payload)
            source = service / "src/test/kotlin/com/openbank/GuardTest.kt"
            source.parent.mkdir(parents=True, exist_ok=True)
            source.write_text("package com.openbank\nclass GuardTest\n")
            topology_service = service / "topology-service"
            topology_test = topology_service / "src/test/kotlin/TopologyIT.kt"
            topology_test.parent.mkdir(parents=True)
            topology_test.write_text(
                "import com.openbank.libs.testing.containers.PostgresRedpandaTestResource\n"
                "@QuarkusTestResource(\n    value = PostgresRedpandaTestResource::class,\n)\n"
            )
            assert declared_infrastructure(topology_service) == ["postgres", "redpanda"]
            topology_test.write_text(
                "import com.openbank.libs.testing.containers.PostgresRedisTestResource\n"
                "@QuarkusTestResource(PostgresRedisTestResource::class)\n"
            )
            assert declared_infrastructure(topology_service) == ["postgres", "valkey"]
            topology_test.write_text(
                "import com.openbank.libs.testing.containers.PostgresRedisTestResource\n"
                "// @QuarkusTestResource(PostgresRedisTestResource::class)\n"
            )
            assert declared_infrastructure(topology_service) == []
            quarkus_source = service / "src/test/kotlin/com/openbank/CatalogPlatformResourceTest.kt"
            quarkus_source.write_text("package com.openbank\n@QuarkusTest\nclass CatalogPlatformResourceTest\n")
            discovered = {row["kind"]: row for row in suites("openbank-admin-ui", service)}
            assert set(discovered) == {"unit", "e2e"}, discovered
            assert (discovered["unit"]["discovered"], discovered["unit"]["failed"]) == (2, 1), discovered
            assert discovered["unit"]["state"] == "failed" and discovered["e2e"]["state"] == "passed"
            assert discovered["e2e"]["durationMs"] == 3250
            cases = test_cases("openbank-admin-ui", service)
            assert len(cases) == 3
            assert {item.get("testDefinitionPath") for item in cases} == {"src/test/kotlin/com/openbank/GuardTest.kt", None}
            retry_flaky = next(item for item in cases if item["kind"] == "e2e")
            assert retry_flaky == {
                "fingerprint": retry_flaky["fingerprint"],
                "kind": "e2e",
                "classname": "nav.spec.ts",
                "name": "loads",
                "state": "passed",
                "durationMs": 3250,
                "retryFlaky": True,
                "failedAttemptCount": 2,
                "failedAttemptDurationMs": 1250,
            }
            serialized_retry_flaky = json.dumps(retry_flaky)
            assert all(secret not in serialized_retry_flaky for secret in (
                "customer fixture leaked", "internal endpoint leaked", "PRIVATE_STACK_TOKEN",
                "PRIVATE_STDOUT_TOKEN", "PRIVATE_ERROR_TOKEN", "PRIVATE_STDERR_TOKEN",
            ))
            retry_edge_service = service / "retry-edge-cases"
            retry_edge_report = retry_edge_service / "build/test-results/e2e/playwright.xml"
            retry_edge_report.parent.mkdir(parents=True)
            retry_edge_report.write_text(
                '<testsuite name="retry edges" tests="7" failures="1" errors="0" skipped="0" time="3.1">'
                '<testcase classname="terminal.spec.ts" name="exhausts retries" time="0.5">'
                '<failure message="PRIVATE_FIRST_FAILURE"><stackTrace>PRIVATE_FIRST_STACK</stackTrace></failure>'
                '<rerunFailure message="PRIVATE_RERUN_FAILURE" time="0.7"><stackTrace>PRIVATE_RERUN_STACK</stackTrace></rerunFailure>'
                '<rerunError message="PRIVATE_RERUN_ERROR" time="0.3"><system-err>PRIVATE_RERUN_STDERR</system-err></rerunError>'
                '</testcase>'
                '<testcase classname="malformed.spec.ts" name="rejects NaN retry time" time="0.4">'
                '<flakyFailure message="PRIVATE_NAN_FAILURE" time="NaN"/></testcase>'
                '<testcase classname="malformed.spec.ts" name="rejects negative retry time" time="0.4">'
                '<flakyError message="PRIVATE_NEGATIVE_ERROR" time="-0.2"/></testcase>'
                '<testcase classname="malformed.spec.ts" name="rejects malformed retry time" time="0.4">'
                '<flakyFailure message="PRIVATE_VALID_FAILURE" time="0.1"/>'
                '<flakyError message="PRIVATE_GARBAGE_ERROR" time="garbage"/></testcase>'
                '<testcase classname="malformed.spec.ts" name="rejects overflowing retry time" time="0.4">'
                '<flakyFailure message="PRIVATE_OVERFLOW_FAILURE" time="1e308"/></testcase>'
                '<testcase classname="aggregate.spec.ts" name="rejects total retry duration overflow" time="5000000000000">'
                '<flakyFailure message="PRIVATE_TOTAL_OVERFLOW" time="5000000000000"/></testcase>'
                '<testcase classname="aggregate.spec.ts" name="rejects failed attempt duration overflow" time="0.4">'
                '<flakyFailure message="PRIVATE_SUM_OVERFLOW_ONE" time="5000000000000"/>'
                '<flakyError message="PRIVATE_SUM_OVERFLOW_TWO" time="5000000000000"/></testcase>'
                '</testsuite>'
            )
            retry_edge_cases = test_cases("openbank-admin-ui", retry_edge_service)
            terminal_failure = next(item for item in retry_edge_cases if item["name"] == "exhausts retries")
            assert terminal_failure["state"] == "failed" and terminal_failure["durationMs"] == 1500
            assert "retryFlaky" not in terminal_failure
            malformed_retry_cases = [item for item in retry_edge_cases if item["classname"] == "malformed.spec.ts"]
            assert len(malformed_retry_cases) == 4
            assert all(item["state"] == "passed" and item["durationMs"] == 400 for item in malformed_retry_cases)
            assert all("retryFlaky" not in item for item in malformed_retry_cases)
            aggregate_retry_cases = {item["name"]: item for item in retry_edge_cases if item["classname"] == "aggregate.spec.ts"}
            assert aggregate_retry_cases["rejects total retry duration overflow"]["durationMs"] == 5_000_000_000_000_000
            assert aggregate_retry_cases["rejects failed attempt duration overflow"]["durationMs"] == 400
            assert all("retryFlaky" not in item for item in aggregate_retry_cases.values())
            serialized_retry_edges = json.dumps(retry_edge_cases)
            assert all(secret not in serialized_retry_edges for secret in (
                "PRIVATE_FIRST_FAILURE", "PRIVATE_FIRST_STACK", "PRIVATE_RERUN_FAILURE",
                "PRIVATE_RERUN_STACK", "PRIVATE_RERUN_ERROR", "PRIVATE_RERUN_STDERR",
                "PRIVATE_NAN_FAILURE", "PRIVATE_NEGATIVE_ERROR", "PRIVATE_VALID_FAILURE",
                "PRIVATE_GARBAGE_ERROR", "PRIVATE_OVERFLOW_FAILURE", "PRIVATE_TOTAL_OVERFLOW",
                "PRIVATE_SUM_OVERFLOW_ONE", "PRIVATE_SUM_OVERFLOW_TWO",
            ))
            suite_rows = list(discovered.values())
            failing_fingerprint = next(item["fingerprint"] for item in cases if item["state"] == "failed")
            no_candidates = escaped_failure_recall(suite_rows, cases, [], full_suite_complete=True)
            assert no_candidates == {
                "fullSuiteTestCount": 3,
                "candidateCount": 0,
                "fullSuiteFailureCount": 1,
                "capturedFailureCount": 0,
                "escapedFailureCount": 1,
                "recall": 0.0,
            }
            all_candidates = escaped_failure_recall(
                suite_rows,
                cases,
                [item["fingerprint"] for item in cases],
                full_suite_complete=True,
            )
            assert all_candidates == {
                "fullSuiteTestCount": 3,
                "candidateCount": 3,
                "fullSuiteFailureCount": 1,
                "capturedFailureCount": 1,
                "escapedFailureCount": 0,
                "recall": 1.0,
            }
            no_failure_suites = json.loads(json.dumps(suite_rows))
            for suite in no_failure_suites:
                suite["passed"] += suite["failed"] + suite["errors"]
                suite["failed"] = 0
                suite["errors"] = 0
                suite["state"] = "passed" if suite["executed"] else "skipped"
            no_failure_cases = [
                {**item, "state": "passed"} if item["state"] == "failed" else item
                for item in cases
            ]
            no_failures = escaped_failure_recall(
                no_failure_suites,
                no_failure_cases,
                [item["fingerprint"] for item in no_failure_cases],
                full_suite_complete=True,
            )
            assert no_failures["fullSuiteFailureCount"] == 0
            assert no_failures["capturedFailureCount"] == 0
            assert no_failures["escapedFailureCount"] == 0
            assert no_failures["recall"] is None

            mismatched_suites = json.loads(json.dumps(suite_rows))
            mismatched_suites[0]["discovered"] += 1
            mismatched_failures = json.loads(json.dumps(suite_rows))
            failing_suite = next(item for item in mismatched_failures if item["failed"])
            failing_suite["failed"] -= 1
            failing_suite["passed"] += 1
            mismatched_execution = json.loads(json.dumps(suite_rows))
            mismatched_execution[0]["executed"] = 0
            mismatched_execution[0]["skipped"] = mismatched_execution[0]["discovered"]
            invalid_kind = json.loads(json.dumps(suite_rows))
            invalid_kind[0]["kind"] = "not-a-suite-kind"
            mismatched_state = json.loads(json.dumps(suite_rows))
            mismatched_state[0]["state"] = "failed" if mismatched_state[0]["failed"] == 0 else "passed"
            rejected_recall_inputs = (
                (suite_rows, cases, ["f" * 24], True),
                (suite_rows, cases, [failing_fingerprint, failing_fingerprint], True),
                (mismatched_suites, cases, [], True),
                (mismatched_failures, cases, [], True),
                (mismatched_execution, cases, [], True),
                (invalid_kind, cases, [], True),
                (mismatched_state, cases, [], True),
                ([], [], [], True),
                (suite_rows, cases, [], False),
            )
            for candidate_suites, candidate_cases, candidate_fingerprints, complete in rejected_recall_inputs:
                try:
                    escaped_failure_recall(
                        candidate_suites,
                        candidate_cases,
                        candidate_fingerprints,
                        full_suite_complete=complete,
                    )
                except ValueError:
                    pass
                else:
                    raise AssertionError("unsafe test-impact recall input was accepted")

            # Parameterized invocations can share one stable fingerprint. Candidate size and
            # failure recall must use that selectable identity on both sides of the ratio.
            parameterized_failure = next(item for item in cases if item["state"] == "failed")
            parameterized_cases = [parameterized_failure, dict(parameterized_failure)]
            parameterized_suites = [{
                "kind": "unit", "state": "failed", "discovered": 2, "executed": 2,
                "passed": 0, "failed": 2, "skipped": 0, "errors": 0, "durationMs": 1,
            }]
            parameterized_recall = escaped_failure_recall(
                parameterized_suites,
                parameterized_cases,
                [parameterized_failure["fingerprint"]],
                full_suite_complete=True,
            )
            assert parameterized_recall == {
                "fullSuiteTestCount": 1,
                "candidateCount": 1,
                "fullSuiteFailureCount": 1,
                "capturedFailureCount": 1,
                "escapedFailureCount": 0,
                "recall": 1.0,
            }
            assert trace_contract_evidence(service) == [
                {"kind": "trace", "state": "failed", "source": "trace-contract:failed-contract",
                 "detail": "1 executed marker(s); JUnit suite failed"},
                {"kind": "trace", "state": "passed", "source": "trace-contract:public-edge",
                 "detail": "1 executed marker(s); JUnit suite passed"},
            ]
            # An unparsable report is observed as absent, never as a build failure.
            (service / "build/test-results/test/broken.xml").write_text("<testsuite")
            assert len(suites("openbank-admin-ui", service)) == 2
            # A report whose failures exceed its executed count still yields a valid envelope.
            (service / "build/test-results/test/TEST-Truncated.xml").write_text(
                '<testsuite name="Truncated" tests="1" failures="3" errors="0" skipped="0" time="0"/>')
            validate_envelope({
                "schemaVersion": 1,
                "run": {"id": "1", "attempt": 1, "commit": "1234567", "branch": "main",
                        "workflow": "CI", "url": "", "observedAt": "2026-08-22T00:00:00Z"},
                "component": "openbank-admin-ui", "suites": suites("openbank-admin-ui", service),
                "coverage": None, "testInfrastructure": {"declared": [], "observed": []},
            })
            # `reprovisions` (issue #7640) is accepted only on a terminal `stopped`, and only as a
            # positive integer — a `started` carrying one, or a zero, is a malformed record, not a
            # quietly tolerated one.
            def envelope_with(observation):
                return {
                    "schemaVersion": 1,
                    "run": {"id": "1", "attempt": 1, "commit": "1234567", "branch": "main",
                            "workflow": "CI", "url": "", "observedAt": "2026-08-22T00:00:00Z"},
                    "component": "openbank-admin-ui", "suites": suites("openbank-admin-ui", service),
                    "coverage": None,
                    "testInfrastructure": {"declared": [], "observed": [observation]},
                }
            base_observation = {"resource": "postgres", "image": "postgres:16.3-alpine",
                                "observedAt": "2026-08-22T00:00:00Z"}
            validate_envelope(envelope_with({**base_observation, "lifecycle": "stopped", "reprovisions": 41}))
            validate_envelope(envelope_with({
                **base_observation,
                "lifecycle": "stopped",
                "resourceScopeId": "11111111-1111-4111-8111-111111111111",
                "reprovisions": 41,
            }))
            for rejected in ({**base_observation, "lifecycle": "started", "reprovisions": 41},
                             {**base_observation, "lifecycle": "stopped", "reprovisions": 0},
                             {**base_observation, "lifecycle": "stopped", "reprovisions": True}):
                try:
                    validate_envelope(envelope_with(rejected))
                except ValueError:
                    pass
                else:
                    raise AssertionError(f"invalid reprovision count was accepted: {rejected}")
            assert classify("PaymentApiIT", "com.openbank.PaymentApiIT", "test", "openbank-x") == "integration"
            assert classify("UnitTest", "com.openbank.UnitTest", "test", "openbank-x") == "unit"
            assert classify("creates LOAN_PACK_E2E", "com.openbank.CatalogPlatformResourceTest", "test", "openbank-x") == "unit"
            assert classify("reads products", "com.openbank.CatalogPlatformResourceTest", "test", "openbank-x", service) == "integration"
            observed = observations(service)
            assert [item["lifecycle"] for item in observed] == ["started", "started", "started", "started", "stopped"]
            assert [item["observedAt"] for item in observed] == [
                "2026-08-22T21:10:01Z", "2026-08-22T21:10:10Z", "2026-08-22T21:10:10Z",
                "2026-08-22T21:10:10Z", "2026-08-22T21:11:01Z",
            ]
            assert [item.get("resourceScopeId") for item in observed] == [
                "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222", None,
                None, "11111111-1111-4111-8111-111111111111",
            ]
            assert {item["image"] for item in observed} == {"postgres:16.3-alpine"}
            assert all("openbank.invalid" not in item["image"] for item in observed)
            assert public_runtime_image("postgres", "registry.openbank.invalid/team/postgres@sha256:" + "A" * 64) == "postgres@sha256:" + "a" * 64
            assert public_runtime_image("postgres", "registry.openbank.invalid/team/postgres:tag?credential=secret") == "postgres"
            assert all("containerId" not in item and "_dockerContainerId" not in item for item in observed)
            # Two same-image containers overlap. The recorder identifies only the
            # first, and its readiness timestamp is deliberately outside the old
            # duplicate window; only that exact daemon lifecycle may disappear.
            exact_service = service / "exact-container"
            exact_runtime = exact_service / "build/test-intelligence/runtime"
            exact_runtime.mkdir(parents=True)
            (exact_runtime / "docker-events.jsonl").write_text(
                '{"image":"postgres:18.6-alpine","containerId":"pg-a","lifecycle":"start","observedAtUnix":1787433000}\n'
                '{"image":"postgres:18.6-alpine","containerId":"pg-b","lifecycle":"start","observedAtUnix":1787433001}\n'
                '{"image":"postgres:18.6-alpine","containerId":"pg-a","lifecycle":"die","observedAtUnix":1787433060}\n'
                '{"image":"postgres:18.6-alpine","containerId":"pg-b","lifecycle":"die","observedAtUnix":1787433061}\n'
            )
            recorder_file = exact_runtime / "testcontainers.jsonl"
            recorder_file.write_text(
                '{"resource":"postgres","image":"postgres:18.6-alpine","containerId":"pg-a","lifecycle":"started","observedAt":"2026-08-22T21:12:00Z"}\n'
                '{"resource":"postgres","image":"postgres:18.6-alpine","containerId":"pg-a","lifecycle":"stopped","observedAt":"2026-08-22T21:13:00Z"}\n'
            )
            exact_observed = observations(exact_service)
            assert [item["lifecycle"] for item in exact_observed].count("started") == 2
            assert [item["lifecycle"] for item in exact_observed].count("stopped") == 2
            assert all("containerId" not in item and "_dockerContainerId" not in item for item in exact_observed)
            recorder_file.write_text(recorder_file.read_text().replace("pg-a", "pg-other"))
            unmatched_observed = observations(exact_service)
            assert [item["lifecycle"] for item in unmatched_observed].count("started") == 3
            assert [item["lifecycle"] for item in unmatched_observed].count("stopped") == 3
            recorder_only_service = service / "distinct-recorder-containers"
            recorder_only_runtime = recorder_only_service / "build/test-intelligence/runtime"
            recorder_only_runtime.mkdir(parents=True)
            recorder_rows = [
                {"resource": "postgres", "image": "postgres:18.6-alpine", "containerId": identity,
                 "lifecycle": lifecycle, "observedAt": timestamp}
                for lifecycle, timestamp in (("started", "2026-08-22T21:12:00Z"),
                                             ("stopped", "2026-08-22T21:13:00Z"))
                for identity in ("pg-a", "pg-b", "pg-a")
            ]
            (recorder_only_runtime / "testcontainers.jsonl").write_text(
                "\n".join(json.dumps(item) for item in recorder_rows) + "\n"
            )
            recorder_only_observed = observations(recorder_only_service)
            assert [item["lifecycle"] for item in recorder_only_observed].count("started") == 2
            assert [item["lifecycle"] for item in recorder_only_observed].count("stopped") == 2
            assert all("containerId" not in item and "_dockerContainerId" not in item
                       for item in recorder_only_observed)
            pact_runtime = runtime / "providerPactTest"
            pact_runtime.mkdir()
            (pact_runtime / "testcontainers.jsonl").write_text(
                '{"schemaVersion":1,"resource":"valkey","image":"valkey/valkey:7.2-alpine","lifecycle":"started","observedAt":"2026-08-22T21:12:00Z"}\n'
                '{"schemaVersion":1,"resource":"valkey","image":"valkey/valkey:7.2-alpine","lifecycle":"stopped","observedAt":"2026-08-22T21:13:00Z"}\n'
            )
            assert [item["lifecycle"] for item in observations(service) if item["resource"] == "valkey"] == ["started", "stopped"]
            specialized = specialized_evidence(str(performance), str(mutation), mutation_threshold=70)
            assert [(item["kind"], item["state"]) for item in specialized] == [("performance", "failed"), ("mutation", "failed")]
            assert specialized[0]["thresholdResults"] == {"evaluated": 1, "breached": 1}
            assert "target 70%" in specialized[1]["detail"]
            rounded = specialized_evidence(None, str(rounded_mutation), mutation_threshold=63)
            assert rounded == [{
                "kind": "mutation", "state": "passed", "source": str(rounded_mutation),
                "detail": "5/8 detected (63%, target 63%)",
            }]
            absent = specialized_evidence(str(service / "missing-summary.json"), None, "no safe target configured")
            assert absent == [{"kind": "performance", "state": "not-run", "source": str(service / "missing-summary.json"), "detail": "no safe target configured"}]
            synthetic = specialized_evidence(None, None, synthetic_summary=str(performance), synthetic_journey="public-edge")
            assert synthetic == [{
                "kind": "synthetic", "state": "failed", "source": "journey:public-edge",
                "detail": "1 threshold result(s), 1 breached",
                "thresholdResults": {"evaluated": 1, "breached": 1},
            }]
            browser_synthetic = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]])
            assert browser_synthetic == [{"kind": "synthetic", "state": "not-run", "source": "journey:admin-ui-sso-boundary", "detail": "browser Web Vitals sample absent or unattributable"}]
            # MCP channel (#16617 layer 8): not configured, harness exit 3 and an empty run must
            # never read as passed; only an evaluated, failure-free summary does.
            def mcp(name: str, **over) -> str:
                f = service / name
                f.write_text(json.dumps({"schemaVersion": 1, "channel": "mcp", "lane": "attacks", "mode": "default",
                                         "passed": 4, "failed": 0, "notCovered": 2, "exitCode": 0} | over))
                return str(f)
            assert [e["state"] for e in mcp_channel_evidence([], "MCP_SANDBOX_RESOURCE_URL")] == ["not-run", "not-run"]
            assert all(e["channel"] == "mcp" and "not configured" in e["detail"] for e in mcp_channel_evidence([], "x"))
            assert mcp_channel_evidence([mcp("attacks-ok.json")])[0]["state"] == "passed"
            assert mcp_channel_evidence([mcp("attacks-ok.json")])[0]["thresholdResults"] == {"evaluated": 4, "breached": 0}
            assert mcp_channel_evidence([mcp("attacks-skip.json", exitCode=3)])[0]["state"] == "blocked", "exit 3 read as a pass"
            excl = {"openbank-app-token-401": "no secrets on the batch pool"}
            by_design = mcp_channel_evidence([mcp("attacks-ex.json", exitCode=3, skippedActive=["openbank-app-token-401"])], None, excl)[0]
            assert by_design["state"] == "passed" and "1 excluded by design: openbank-app-token-401" in by_design["detail"]
            assert mcp_channel_evidence([mcp("attacks-ex2.json", exitCode=3, skippedActive=["openbank-app-token-401", "x"])], None, excl)[0]["state"] == "blocked"
            assert mcp_channel_evidence([mcp("attacks-ex3.json", exitCode=3, passed=0, skippedActive=["openbank-app-token-401"])], None, excl)[0]["state"] == "unknown", \
                "an all-excluded run read as a pass"
            assert mcp_channel_evidence([mcp("attacks-fail.json", failed=1, exitCode=1)])[0]["state"] == "failed"
            assert mcp_channel_evidence([mcp("attacks-crash.json", exitCode=2)])[0]["state"] == "failed", "a usage/crash exit read as a pass"
            assert mcp_channel_evidence([mcp("attacks-empty.json", passed=0)])[0]["state"] == "unknown", "an empty run read as a pass"
            assert mcp_channel_evidence([str(service / "attacks-missing.json")])[0]["state"] == "not-run"
            journey = mcp_channel_evidence([mcp("journey.json", lane="journey", mode="verify-proposal")])[0]
            assert journey["source"] == "journey:mcp-propose-approve" and journey["state"] == "passed"
            def mcp_envelope(item: dict) -> dict:
                return {"schemaVersion": 1, "run": {"id": "1", "attempt": 1, "commit": "a" * 40, "branch": "b",
                        "workflow": "w", "url": "", "observedAt": "2026-01-01T00:00:00Z"},
                        "component": "openbank-platform", "suites": [], "testCases": [], "coverage": None,
                        "testInfrastructure": {"declared": [], "observed": []}, "specializedEvidence": [item]}
            validate_envelope(mcp_envelope({"kind": "synthetic", "state": "passed", "source": "s", "channel": "mcp"}))
            for bad in ({"channel": "web"}, {"kind": "performance", "channel": "mcp"}):
                try:
                    validate_envelope(mcp_envelope({"kind": "synthetic", "state": "passed", "source": "s"} | bad))
                except ValueError as exc:
                    assert "channel" in str(exc), exc
                    continue
                raise AssertionError(f"specialized evidence accepted channel {bad}")
            # Visual lane: counted per testcase from its own JUnit; zero comparisons and an
            # absent report must never read as a pass.
            visual = service / "visual.xml"
            assert visual_evidence(str(visual))["state"] == "not-run"
            visual.write_text('<testsuites><testsuite name="v"><testcase name="a"/><testcase name="b"/></testsuite></testsuites>')
            assert visual_evidence(str(visual)) == {"kind": "visual", "state": "passed", "source": "playwright-visual:openbank-admin-ui", "detail": "2/2 screenshots matched committed baselines"}
            visual.write_text('<testsuites><testsuite name="v"><testcase name="a"/><testcase name="b"><failure message="diff"/></testcase></testsuite></testsuites>')
            failed_visual = visual_evidence(str(visual), "visual-diff-1-a1")
            assert failed_visual["state"] == "failed" and failed_visual["detail"] == "1/2 screenshots matched committed baselines; diff images retained as artifact visual-diff-1-a1", failed_visual
            visual.write_text('<testsuites><testsuite name="v"><testcase name="a"><skipped/></testcase></testsuite></testsuites>')
            assert visual_evidence(str(visual))["state"] == "not-run"
            visual.write_text('<testsuites')
            assert visual_evidence(str(visual))["state"] == "not-run"
            browser_vitals = service / "browser-vitals.json"
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004}}')
            browser_synthetic = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert browser_synthetic == [{"kind": "synthetic", "state": "passed", "source": "journey:admin-ui-sso-boundary", "detail": "1/1 browser E2E checks; FCP 321ms, CLS 0.004", "variant": "chromium"}]
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-security-excellence","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004}}')
            wrong_journey = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            right_journey = specialized_evidence(None, None, synthetic_journey="admin-ui-security-excellence", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert wrong_journey[0]["state"] == "not-run", wrong_journey
            assert right_journey[0]["state"] == "passed" and right_journey[0]["source"] == "journey:admin-ui-security-excellence", right_journey
            # A browser summary may encode an unavailable FCP as zero. That must stay
            # explicit instead of becoming a green Web Vitals sample; zero CLS remains valid.
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":0,"cls":0}}')
            browser_synthetic = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert browser_synthetic == [{"kind": "synthetic", "state": "not-run", "source": "journey:admin-ui-sso-boundary", "detail": "browser Web Vitals sample absent or unattributable", "variant": "chromium"}]
            # #7451: a run asked to prove a build carries the attestation; a matching one stays a pass,
            # a mismatching or unavailable one can never read as a pass for the requested build.
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004},"buildAttestation":{"requestedSha":"abc1234","observedSha":"abc1234def5678"}}')
            attested = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert attested[0]["state"] == "passed", attested
            assert attested[0]["buildAttestation"] == {"requestedSha": "abc1234", "observedSha": "abc1234def5678", "matched": True}, attested
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004},"buildAttestation":{"requestedSha":"abc1234def5678","observedSha":"abc1234"}}')
            abbreviated = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert abbreviated[0]["state"] == "passed" and abbreviated[0]["buildAttestation"]["matched"] is True, abbreviated
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004},"buildAttestation":{"requestedSha":"abc1234","observedSha":"9999999aaaa"}}')
            mismatch = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert mismatch[0]["state"] == "failed" and mismatch[0]["buildAttestation"]["matched"] is False, mismatch
            assert "does not match requested abc1234" in mismatch[0]["detail"], mismatch
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004},"buildAttestation":{"requestedSha":"abc1234","observedSha":null}}')
            unavailable = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert unavailable[0]["state"] == "failed" and unavailable[0]["buildAttestation"]["observedSha"] is None, unavailable
            assert "attestation unavailable" in unavailable[0]["detail"], unavailable
            # The sidecar's own claim of a match is ignored: `matched` is derived, never trusted.
            browser_vitals.write_text('{"schemaVersion":1,"journey":"admin-ui-sso-boundary","browser":"chromium","metrics":{"fcpMs":321,"cls":0.004},"buildAttestation":{"requestedSha":"abc1234","observedSha":"9999999aaaa","matched":true}}')
            forged = specialized_evidence(None, None, synthetic_journey="admin-ui-sso-boundary", suite_evidence=[discovered["e2e"]], browser_vitals=str(browser_vitals))
            assert forged[0]["buildAttestation"]["matched"] is False and forged[0]["state"] == "failed", forged
            # And the envelope validator refuses an attestation whose `matched` disagrees with its SHAs.
            assert valid_build_attestation({"requestedSha": "abc1234", "observedSha": "abc1234def", "matched": True})
            assert valid_build_attestation({"requestedSha": "abc1234def", "observedSha": "abc1234", "matched": True})
            assert not valid_build_attestation({"requestedSha": "abc1234", "observedSha": "9999999", "matched": True})
            assert not valid_build_attestation({"requestedSha": "abc1234", "observedSha": None, "matched": True, "extra": 1})
            valid = {
                "schemaVersion": 1,
                "run": {"id": "1", "attempt": 1, "commit": "1234567", "branch": "main", "workflow": "CI", "url": "https://github.com/JiRaska/open-bank-oss/actions/runs/1", "observedAt": "2026-08-22T21:12:00Z"},
                "component": "openbank-x",
                "suites": [{"kind": "integration", "state": "passed", "discovered": 1, "executed": 1, "passed": 1, "failed": 0, "skipped": 0, "errors": 0, "durationMs": 1}],
                "coverage": None,
                "testInfrastructure": {"declared": ["postgres"], "observed": observations(service)},
                "specializedEvidence": [{"kind": "performance", "state": "passed", "source": "summary.json"}],
                "testCases": [],
                "testImpact": {"schemaVersion": 1, "mode": "shadow", "mappingState": "unknown", "selectionState": "unavailable"},
            }
            structured = json.loads(json.dumps(valid))
            structured["specializedEvidence"][0]["thresholdResults"] = {"evaluated": 2, "breached": 0}
            validate_envelope(structured)
            for bad_results in (
                {"evaluated": 0, "breached": 0},
                {"evaluated": 2, "breached": 3},
                {"evaluated": True, "breached": 0},
                {"evaluated": 2, "breached": 0, "extra": 1},
            ):
                invalid = json.loads(json.dumps(structured))
                invalid["specializedEvidence"][0]["thresholdResults"] = bad_results
                try:
                    validate_envelope(invalid)
                except ValueError:
                    pass
                else:
                    raise AssertionError(f"accepted invalid threshold results: {bad_results}")
            retry_envelope = json.loads(json.dumps(valid))
            retry_envelope["testCases"] = [retry_flaky]
            validate_envelope(retry_envelope)
            rejected_retry_cases = []
            missing_retry_duration = dict(retry_flaky)
            del missing_retry_duration["failedAttemptDurationMs"]
            rejected_retry_cases.append(missing_retry_duration)
            for field, value in (
                ("retryFlaky", False),
                ("failedAttemptCount", 0),
                ("failedAttemptCount", True),
                ("failedAttemptCount", JSON_SAFE_INTEGER_MAX + 1),
                ("failedAttemptDurationMs", -1),
                ("failedAttemptDurationMs", retry_flaky["durationMs"] + 1),
                ("state", "failed"),
            ):
                rejected_retry_cases.append({**retry_flaky, field: value})
            rejected_retry_cases.append({
                **retry_flaky,
                "durationMs": JSON_SAFE_INTEGER_MAX + 1,
                "failedAttemptDurationMs": JSON_SAFE_INTEGER_MAX + 1,
            })
            for rejected_case in rejected_retry_cases:
                rejected_retry_envelope = json.loads(json.dumps(valid))
                rejected_retry_envelope["testCases"] = [rejected_case]
                try:
                    validate_envelope(rejected_retry_envelope)
                except ValueError:
                    pass
                else:
                    raise AssertionError(f"invalid retry-flaky metadata was accepted: {rejected_case}")
            traversal = {**valid, "testCases": [{
                "fingerprint": "0123456789abcdef01234567", "kind": "integration",
                "classname": "com.openbank.GuardTest", "name": "guards", "state": "passed",
                "durationMs": 1, "testDefinitionPath": "src/test/kotlin/../../outside.kt",
            }]}
            try:
                validate_envelope(traversal)
                raise AssertionError("a traversing test definition path was accepted")
            except ValueError:
                pass
            invented_impact = json.loads(json.dumps(valid))
            invented_impact["testImpact"]["mappingState"] = "mapped"
            try:
                validate_envelope(invented_impact)
                raise AssertionError("unverified test impact mapping was accepted")
            except ValueError:
                pass
            (service / "playwright-report").mkdir()
            (service / "playwright-report/index.html").write_text("diagnostic")
            valid["diagnostics"] = browser_diagnostics(str(service / "playwright-report"), "1", 1, "https://github.com/JiRaska/open-bank-oss/actions/runs/1")
            assert valid["diagnostics"] == [{
                "kind": "playwright-report", "suiteKind": "e2e", "name": "playwright-report-1-a1",
                "url": "https://github.com/JiRaska/open-bank-oss/actions/runs/1#artifacts", "retentionDays": 7,
                "access": "github-run-authenticated", "mayContainSensitiveData": True,
            }]
            validate_envelope(valid)
            untrusted_run = json.loads(json.dumps(valid))
            untrusted_run["run"]["url"] = "https://attacker.example/actions/runs/1"
            try:
                validate_envelope(untrusted_run)
                raise AssertionError("an untrusted run URL must be rejected")
            except ValueError:
                pass
            untrusted_diagnostic = json.loads(json.dumps(valid))
            untrusted_diagnostic["diagnostics"][0]["url"] = "https://attacker.example/report"
            try:
                validate_envelope(untrusted_diagnostic)
                raise AssertionError("an off-run diagnostic URL must be rejected")
            except ValueError:
                pass
            invalid = json.loads(json.dumps(valid))
            invalid["suites"][0]["executed"] = 0
            try:
                validate_envelope(invalid)
                raise AssertionError("invalid suite arithmetic was accepted")
            except ValueError:
                pass
            future_run = json.loads(json.dumps(valid))
            future_run["run"]["observedAt"] = "2999-01-01T00:00:00Z"
            try:
                validate_envelope(future_run)
                raise AssertionError("a future-dated run was accepted")
            except ValueError:
                pass
            naive_run = json.loads(json.dumps(valid))
            naive_run["run"]["observedAt"] = "2026-08-22T00:00:00"
            try:
                validate_envelope(naive_run)
                raise AssertionError("a timezone-less run timestamp was accepted")
            except ValueError:
                pass
            future_runtime = json.loads(json.dumps(valid))
            future_runtime["testInfrastructure"]["observed"][0]["observedAt"] = "2999-01-01T00:00:00Z"
            try:
                validate_envelope(future_runtime)
                raise AssertionError("a runtime observation after its run was accepted")
            except ValueError:
                pass
        # Classification, in BOTH directions. The three must-move cases come from #8263; the
        # must-stay ones exist because the obvious fix for them is wrong: a plain `\bpact\b`
        # rejects `compact` correctly AND rejects `LedgerPactTest`, since CamelCase has no word
        # boundary — silently reclassifying every Kotlin pact suite in the fleet as `unit`.
        # That regression passes any test written only from the issue's examples, which is why
        # the must-stay rows are here.
        for classname, task, want in [
            # must MOVE (the reported defects)
            ("campaign-visual-contract.spec.ts", "e2e", "e2e"),
            ("playwright-test-intelligence-evidence.guard.test.ts", "test", "unit"),
            ("compact-filters-a11y.guard.test.ts", "test", "unit"),
            # must STAY (the regressions a narrower fix would cause)
            ("opsmessage-api.contract.test.ts", "test", "contract"),
            ("com.openbank.ledger.LedgerPactTest", "test", "contract"),
            ("SwiftPactFolderProviderVerificationTest", "test", "contract"),
            ("ledger-pact.spec.ts", "test", "contract"),
            ("LedgerOutboxProjectionIT", "integrationTest", "integration"),
            ("com.openbank.party.PartyServiceTest", "test", "unit"),
            ("compaction-policy.guard.test.ts", "test", "unit"),
        ]:
            got = classify("a case", classname, task, "openbank-admin-ui")
            if got != want:
                raise AssertionError(
                    f"classify({classname!r}, task={task!r}) returned {got!r}, expected {want!r}"
                )

        # `verifies:` convention: read from a Kotlin @Tag (class AND method level) and from a
        # Playwright title; a NEAR-MISS spelling must be ignored (a negative control — a reader
        # that accepts `verified:` or an unscoped id would credit a test with a claim it never made).
        with tempfile.TemporaryDirectory() as directory:
            service = Path(directory)
            source_dir = service / "src/test/kotlin/com/openbank/x"
            source_dir.mkdir(parents=True)
            (source_dir / "GuardTest.kt").write_text(
                '@Tag("verifies:x/T1")\nclass GuardTest {\n'
                '    @Test\n    @Tag("verifies:x/R2")\n    fun `denies`() {}\n\n'
                '    @Test\n    @Tag("verified:x/R9")\n    @Tag("verifies:unscoped")\n    fun `allows`() {}\n}\n')
            got = verifies_ids(service, "com.openbank.x.GuardTest", "denies()")
            assert got == ["x/R2", "x/T1"], f"verifies: class+method tags not read: {got}"
            got = verifies_ids(service, "com.openbank.x.GuardTest", "allows()")
            assert got == ["x/T1"], f"verifies: near-miss spellings were credited: {got}"
            got = verifies_ids(service, "nav.spec.ts", "loads the inbox @verifies:approvals/A1")
            assert got == ["approvals/A1"], f"verifies: Playwright title tag not read: {got}"
            assert verifies_ids(service, "nav.spec.ts", "loads the inbox @verifies:nonsense") == [], \
                "verifies: unscoped title id accepted"
        # A `test` task restored FROM-CACHE/UP-TO-DATE leaves XML and Kover data produced for an
        # EARLIER commit. Only a marker written by THIS commit's execution may claim "executed".
        with tempfile.TemporaryDirectory() as directory:
            service = Path(directory)
            assert test_task_outcome(service, "a" * 40) is None, "no test results must not claim an outcome"
            (service / "build/test-results/test").mkdir(parents=True)
            assert test_task_outcome(service, "a" * 40) == "reused", "results without a marker were credited as executed"
            marker = service / "build/test-task-outcome/test.properties"
            marker.parent.mkdir(parents=True)
            marker.write_text("executedCommit=" + "b" * 40 + "\n")
            assert test_task_outcome(service, "a" * 40) == "reused", "a stale marker from another commit was credited"
            marker.write_text("executedCommit=" + "a" * 40 + "\n")
            assert test_task_outcome(service, "a" * 40) == "executed", "this commit's execution was not recognised"
            example = {"id": "1", "attempt": 1, "commit": "a" * 40, "branch": "b", "workflow": "w", "url": "",
                       "observedAt": "2026-01-01T00:00:00Z"}
            for outcome in ("executed", "reused"):
                validate_run(example | {"testTaskOutcome": outcome})
            for bad in ({"testTaskOutcome": "cached"}, {"unknownField": 1}):
                try:
                    validate_run(example | bad)
                except ValueError:
                    continue
                raise AssertionError(f"run provenance accepted {bad}")
        print("test-run evidence collector self-test: classification and runtime red/green paths proven")
        return
    if not args.service or not args.out:
        parser.error("--service and --out are required unless --self-test is used")
    service = Path(args.service)
    component = args.component or service.name
    server = os.getenv("GITHUB_SERVER_URL", "")
    repository = os.getenv("GITHUB_REPOSITORY", "")
    run_id = os.getenv("GITHUB_RUN_ID", "local")
    run_attempt = int(os.getenv("GITHUB_RUN_ATTEMPT", "1"))
    run_url = f"{server}/{repository}/actions/runs/{run_id}" if server and repository else ""
    suite_evidence = suites(component, service)
    specialized = specialized_evidence(
        args.performance_summary,
        args.mutation_report,
        args.performance_not_run_detail,
        args.mutation_threshold,
        args.synthetic_summary,
        args.synthetic_journey,
        suite_evidence,
        args.browser_vitals,
        args.synthetic_variant,
    )
    specialized.extend(trace_contract_evidence(service))
    if args.visual_report:
        specialized.append(visual_evidence(args.visual_report, args.visual_diff_artifact))
    if args.mcp_summary or args.mcp_not_configured is not None:
        specialized.extend(mcp_channel_evidence(args.mcp_summary, args.mcp_not_configured,
                                                json.loads(args.mcp_exclusions) if args.mcp_exclusions else None))
    envelope = {
        "schemaVersion": args.schema_version,
        "run": {
            "id": run_id, "attempt": run_attempt,
            "commit": os.getenv("GITHUB_SHA", "local000"),
            "branch": os.getenv("GITHUB_HEAD_REF") or os.getenv("GITHUB_REF_NAME", "local"),
            "workflow": os.getenv("GITHUB_WORKFLOW", "local"),
            "url": run_url,
            "observedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        },
        "component": component, "suites": suite_evidence, "testCases": test_cases(component, service), "coverage": coverage(service),
        # v1 intentionally records absence rather than guessing a test-to-production mapping.
        # A future producer may only advance this after emitting versioned, verified coverage or
        # dependency edges and measuring recommendations against the preserved full suite (#7207).
        "testImpact": {"schemaVersion": 1, "mode": "shadow", "mappingState": "unknown", "selectionState": "unavailable"},
        "testInfrastructure": {"declared": declared_infrastructure(service, args.schema_version), "observed": observations(service, args.schema_version)},
        "specializedEvidence": specialized,
        "diagnostics": browser_diagnostics(args.browser_report_dir, run_id, run_attempt, run_url),
    }
    # `commit`/`observedAt` describe this CI run; whether the test suite itself ran for this
    # commit is a separate fact (a cache hit replays results from an identical-source commit).
    outcome = test_task_outcome(service, envelope["run"]["commit"])
    if outcome:
        envelope["run"]["testTaskOutcome"] = outcome
    validate_envelope(envelope)
    output = Path(args.out)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(envelope, indent=2) + "\n")
    print(f"test-intelligence: {component}: {len(envelope['suites'])} suite kinds, {len(envelope['testCases'])} test observations, {len(envelope['testInfrastructure']['observed'])} runtime events -> {output}")


if __name__ == "__main__":
    main()
