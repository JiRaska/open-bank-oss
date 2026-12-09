#!/usr/bin/env python3
"""Build a read-only evidence inventory for every numbered ADR.

The inventory is a review aid, not an automatic delivery verdict. A citation proves
that an ADR was mentioned; only reading the cited artifact and the ADR's mandatory
scope can establish delivery.
"""
from __future__ import annotations

import argparse
import collections
import concurrent.futures
import json
import pathlib
import re
import subprocess
import sys

ADR_RE = re.compile(r"ADR-(\d{4})")
ISSUE_RE = re.compile(r"(?<![A-Za-z0-9_-])#([1-9][0-9]*)")
GENERATED_NAMES = {"CHANGELOG.md", "catalog.json", "governance.json", "ai-governance-snapshot.json"}


def run(args: list[str], cwd: pathlib.Path, check: bool = True) -> str:
    proc = subprocess.run(args, cwd=cwd, text=True, capture_output=True)
    if check and proc.returncode != 0:
        raise RuntimeError(f"{' '.join(args)} exited {proc.returncode}: {proc.stderr.strip()[:500]}")
    return proc.stdout


def classify_path(path: str) -> str:
    name = path.rsplit("/", 1)[-1]
    if name in GENERATED_NAMES or path.startswith("docs/adr/"):
        return "generated_references"
    if path.startswith((".github/gates/", ".github/workflows/", ".github/scripts/")):
        return "gate_references"
    if "/src/test/" in path or "/src/testFixtures/" in path or path.startswith(("e2e/", "pacts/", "fuzz/", "perf/")):
        return "test_references"
    if path.endswith((".md", ".mdx")) or "/docs/" in path:
        return "doc_references"
    return "code_references"


def parse_frontmatter(text: str) -> dict[str, str]:
    if not text.startswith("---\n"):
        return {}
    end = text.find("\n---\n", 4)
    if end < 0:
        return {}
    out: dict[str, str] = {}
    for line in text[4:end].splitlines():
        if ":" in line and not line.startswith((" ", "\t")):
            key, value = line.split(":", 1)
            out[key] = value.strip()
    return out


def parse_grep_line(line: str) -> tuple[str, str, str] | None:
    match = re.match(r"^([^:]+):(\d+):(.*)$", line)
    return match.groups() if match else None


def collect_references(root: pathlib.Path) -> dict[str, dict[str, list[dict[str, str]]]]:
    out: dict[str, dict[str, list[dict[str, str]]]] = {}
    # Exclude the collector itself: its self-test deliberately contains synthetic ADR-0001
    # and ADR-0039 strings, which are test fixtures, not implementation evidence.
    text = run([
        "git", "grep", "-n", "-E", "ADR-[0-9]{4}", "--",
        ":!docs/adr", ":!**/CHANGELOG.md", ":!docs/superpowers", ":!tmp",
        ":!scripts/adr-audit/collect_adr_evidence.py",
    ], root, check=False)
    for line in text.splitlines():
        parsed = parse_grep_line(line)
        if parsed is None:
            continue
        path, line_no, content = parsed
        for number in set(ADR_RE.findall(content)):
            bucket = out.setdefault(number, collections.defaultdict(list))
            bucket[classify_path(path)].append({"path": path, "line": line_no, "text": content.strip()[:240]})
    return out


def collect_commits(root: pathlib.Path) -> dict[str, list[dict[str, str]]]:
    text = run([
        "git", "log", "origin/main", "--date=short", "--extended-regexp", "--grep=ADR-[0-9]{4}",
        "--pretty=format:%H%x09%ad%x09%s%x09%b%x1e",
    ], root)
    out: dict[str, list[dict[str, str]]] = collections.defaultdict(list)
    for record in text.split("\x1e"):
        record = record.strip("\n")
        if not record.strip():
            continue
        parts = record.split("\t", 3)
        if len(parts) != 4:
            continue
        sha, date, subject, body = parts
        numbers = set(ADR_RE.findall(subject + "\n" + body))
        for number in numbers:
            out[number].append({"sha": sha[:12], "date": date, "subject": subject})
    return out


def collect_gate_modes(root: pathlib.Path) -> dict[str, list[dict[str, str]]]:
    text = (root / ".github/gates/gates.yaml").read_text(encoding="utf-8")
    blocks = re.split(r"(?=^  - id:)", text, flags=re.M)
    out: dict[str, list[dict[str, str]]] = collections.defaultdict(list)
    for block in blocks:
        id_match = re.match(r"^  - id:\s*(\S+)", block)
        if not id_match:
            continue
        mode_match = re.search(r"^    mode:\s*(\S+)", block, flags=re.M)
        mode = mode_match.group(1) if mode_match else "unknown"
        for number in set(ADR_RE.findall(block)):
            out[number].append({"id": id_match.group(1), "mode": mode})
    return out


def fetch_issue(repo: str, number: str) -> tuple[str, dict[str, str]]:
    proc = subprocess.run([
        "gh", "issue", "view", number, "--repo", repo,
        "--json", "number,state,title,closedAt,url",
    ], text=True, capture_output=True)
    if proc.returncode != 0:
        return number, {"number": number, "state": "UNAVAILABLE", "error": proc.stderr.strip()[:240]}
    return number, json.loads(proc.stdout)


def load_issue_cache(path: pathlib.Path) -> dict[str, dict[str, str]]:
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else {}


def collect(root: pathlib.Path, with_issues: bool) -> list[dict]:
    index = json.loads((root / "docs/adr/index.json").read_text(encoding="utf-8"))
    references = collect_references(root)
    commits = collect_commits(root)
    gate_modes = collect_gate_modes(root)
    records: list[dict] = []
    issue_numbers: set[str] = set()
    for item in index["adrs"]:
        number = item["number"]
        path = root / "docs/adr" / item["file"]
        text = path.read_text(encoding="utf-8")
        frontmatter = parse_frontmatter(text)
        followup = frontmatter.get("followup", "")
        issue_numbers.update(ISSUE_RE.findall(followup))
        refs = references.get(number, {})
        record = dict(item)
        record.update({
            "followup": followup,
            "code_references": refs.get("code_references", []),
            "test_references": refs.get("test_references", []),
            "gate_references": refs.get("gate_references", []),
            "doc_references": refs.get("doc_references", []),
            "generated_references": refs.get("generated_references", []),
            "gate_modes": gate_modes.get(number, []),
            "implementation_commits": commits.get(number, []),
            "delivery_check": bool(re.search(r"^## Delivery check", text, flags=re.M)),
            "followup_issue_states": [],
        })
        records.append(record)
    if with_issues and issue_numbers:
        cache_path = root / "scripts/adr-audit/issue-cache.json"
        cache = load_issue_cache(cache_path)
        missing = sorted(issue_numbers - set(cache), key=int)
        if missing:
            with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
                for number, result in pool.map(lambda n: fetch_issue("JiRaska/open-bank-oss", n), missing):
                    cache[number] = result
        cache_path.write_text(json.dumps(cache, indent=2, sort_keys=True, ensure_ascii=False) + "\n", encoding="utf-8")
        for record in records:
            record["followup_issue_states"] = [cache[n] for n in ISSUE_RE.findall(record["followup"]) if n in cache]
    return records


def write_outputs(root: pathlib.Path, records: list[dict]) -> None:
    out_dir = root / "scripts/adr-audit"
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "evidence.json").write_text(json.dumps(records, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    counts = collections.Counter(r["delivery_status"] for r in records)
    lines = [
        "# ADR delivery evidence inventory", "",
        "This is a review queue, not an automatic verdict. References must be read in context before changing status.", "",
        f"Total: **{len(records)}**; " + ", ".join(f"**{k} {v}**" for k, v in sorted(counts.items())), "",
        "| ADR | Decision | Delivery | Title | Code | Tests | Gates | Commits | Check | Follow-up / issue state |",
        "|---|---|---|---|---:|---:|---:|---:|---|---|",
    ]
    order = {"planned": 0, "partial": 1, "shipped": 2, "n-a": 3}
    for r in sorted(records, key=lambda x: (order[x["delivery_status"]], x["number"])):
        followup = r["followup"].replace("|", "\\|")
        states = ", ".join(f"#{i.get('number')}={i.get('state')}" for i in r["followup_issue_states"])
        tail = "; ".join(x for x in [followup, states] if x)
        lines.append(
            f"| [{r['number']}](../../docs/adr/{r['file']}) | {r['decision_status']} | {r['delivery_status']} | "
            f"{r['title'].replace('|', '\\|')} | {len(r['code_references'])} | {len(r['test_references'])} | "
            f"{len(r['gate_modes'])} | {len(r['implementation_commits'])} | {'yes' if r['delivery_check'] else 'no'} | {tail} |"
        )
    (out_dir / "evidence.md").write_text("\n".join(lines) + "\n", encoding="utf-8")


def self_test() -> int:
    assert classify_path("openbank-ledger-service/src/main/kotlin/Ledger.kt") == "code_references"
    assert classify_path("docs/adr/index.json") == "generated_references"
    assert classify_path("openbank-ledger-service/src/test/kotlin/LedgerTest.kt") == "test_references"
    assert classify_path(".github/gates/gates.yaml") == "gate_references"
    frontmatter = parse_frontmatter("---\ndelivery-status: partial\nfollowup: \"#12 — tail\"\n---\n# ADR-0001\n")
    assert frontmatter["delivery-status"] == "partial"
    assert ISSUE_RE.findall(frontmatter["followup"]) == ["12"]
    assert ISSUE_RE.findall("openbank-app#42") == []
    assert ADR_RE.findall("no evidence here") == []
    assert parse_grep_line("openbank-ledger-service/src/main/Ledger.kt:17:ADR-0039") == (
        "openbank-ledger-service/src/main/Ledger.kt", "17", "ADR-0039"
    )
    root = pathlib.Path(__file__).resolve().parents[2]
    references = collect_references(root)
    own_references = [
        ref
        for record in references.values()
        for bucket in record.values()
        for ref in bucket
        if ref["path"] == "scripts/adr-audit/collect_adr_evidence.py"
    ]
    assert not own_references, f"collector self-test references must not enter evidence: {own_references}"
    print("collector self-test: 11 assertions passed")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--issues", action="store_true", help="Resolve explicit front-matter issue refs through gh")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    root = pathlib.Path(args.root).resolve()
    records = collect(root, args.issues)
    if len(records) != 390:
        raise RuntimeError(f"Expected 390 ADRs, collected {len(records)}")
    write_outputs(root, records)
    counts = collections.Counter(r["delivery_status"] for r in records)
    print(f"Collected {len(records)} ADRs: {dict(sorted(counts.items()))}")
    print(f"Wrote {root / 'scripts/adr-audit/evidence.json'}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
