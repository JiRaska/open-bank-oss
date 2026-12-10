#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""ADR-0392 / #17826: a module that posts ledger journals must say whether they touch a customer
pocket, and a module that says yes must record each posting in transaction-service.

A journal that credits or debits a customer pocket without a matching transaction is invisible on
the customer's statement (ADR-0035) and reads as a reconciliation break at period close (#17802).
Nothing at runtime says which module forgot, so this gate makes the omission a declaration:

  1. POSTERS are derived from code, never listed: a non-ledger module whose src/main has a REST
     client interface with class-level `@Path("/api/v1/journals...")` and a `@POST` in the same file
     (comments stripped — three of the ten modules that mention the path only quote it).
  2. Every poster must have an entry in rules.yaml `pocket_posting_modules.modules`:
       customer_pocket: true|false
       reason:          required for `false` (why no pocket is touched)
       record_only:     required for `true` — `client` (calls RecordOnlyTransactionClient) or
                        `owner` (the module IS transaction-service and writes the transaction itself)
       baseline:        issue ref for a KNOWN gap; a baseline whose gap is closed is itself a finding
  3. `client` needs a RecordOnlyTransactionClient declaration in src/main AND a method call on a
     client-typed instance in another file. `owner` is valid only for transaction-service itself.
  4. Cross-check of `false`: a journal-building file (it names PostJournalRequest / JournalLineRequest
     / LedgerPostJournalRequest / LedgerLine*) that assigns a non-null `subAccountId = …` or names
     deposit-control GL 2100-2103 has a customer-pocket leg — the sub-ledger dimension exists only on
     the customer deposit-control accounts (ADR-0039 Phase B).

What it CANNOT catch (be honest, #17826): a `false` module that reaches a pocket without any of those
tokens (a GL resolved from config by id, a programmatic client with no `@Path("/api/v1/journals")`,
a module posting to its own ledger deployment such as pension-fund). The runtime control for that is
the StatementPostingWithoutTransaction alert (#17819), which must be routed by 2027-01-31 before this
gate graduates.

Usage: check-pocket-posting-record-only.py [--root DIR] [--enforce] | --self-test
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import tempfile
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.stderr.write("PyYAML required: pip install pyyaml\n")
    sys.exit(2)

RULES_YAML = "openbank-libs/governance/rules.yaml"
LEDGER = "openbank-ledger-service"
PATH_RE = re.compile(r'@Path\(\s*"/api/v1/journals')
POST_RE = re.compile(r"@POST\b")
FACTORY_RE = re.compile(r"PostJournalRequest|JournalLineRequest|LedgerPostJournalRequest|LedgerLine\w*")
SUB_RE = re.compile(r"\bsubAccountId\s*=\s*(?!null\b)[A-Za-z_(]")
GL_RE = re.compile(r"(?<![\w.])210[0-3](?![\w])")
CLIENT = "RecordOnlyTransactionClient"
CLIENT_DECL_RE = re.compile(r"\b(?:class|interface)\s+" + CLIENT + r"\b")
CLIENT_VAR_RE = re.compile(r"\b(\w+)\s*:\s*" + CLIENT + r"\b")
TRANSACTION_OWNER = "openbank-transaction-service"
RECORD_ONLY = {"client", "owner"}


def strip_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def modules(root: Path) -> list[Path]:
    return sorted(p for p in root.iterdir() if p.is_dir() and p.name.startswith("openbank-")
                  and not p.name.startswith("openbank-libs") and (p / "src" / "main").is_dir())


def kotlin(module: Path):
    for path in sorted((module / "src" / "main").rglob("*.kt")):
        yield path, strip_comments(path.read_text(errors="replace"))


def posters(root: Path) -> set[str]:
    out: set[str] = set()
    for m in modules(root):
        if m.name == LEDGER:
            continue
        if any(PATH_RE.search(t) and POST_RE.search(t) for _, t in kotlin(m)):
            out.add(m.name)
    return out


def pocket_signals(module: Path) -> list[str]:
    hits = []
    for path, text in kotlin(module):
        if FACTORY_RE.search(text) and (SUB_RE.search(text) or GL_RE.search(text)):
            hits.append(path.name)
    return hits


def calls_record_only(module: Path) -> bool:
    declared = False
    called = False
    for _, text in kotlin(module):
        if CLIENT_DECL_RE.search(text):
            declared = True
            continue
        variables = CLIENT_VAR_RE.findall(text)
        if any(re.search(r"\b" + re.escape(variable) + r"\s*\.\s*\w+\s*\(", text)
               for variable in variables):
            called = True
    return declared and called


def declarations(root: Path) -> dict[str, dict]:
    rules = yaml.safe_load((root / RULES_YAML).read_text()) or {}
    return dict((rules.get("pocket_posting_modules") or {}).get("modules") or {})


def findings(root: Path) -> tuple[list[str], int]:
    out: list[str] = []
    decl = declarations(root)
    found = posters(root)

    def gap(name: str, cfg: dict, problem: str) -> None:
        ref = cfg.get("baseline")
        if ref:
            return  # known gap, tracked at `ref`
        out.append(f"{name}: {problem}")

    for name in sorted(found - set(decl)):
        out.append(f"{name}: posts ledger journals but declares no customer_pocket in rules.yaml pocket_posting_modules")
    for name in sorted(set(decl) - found):
        out.append(f"{name}: declared in pocket_posting_modules but posts no ledger journals — remove the entry")
    for name in sorted(found & set(decl)):
        cfg = decl[name] or {}
        pocket = cfg.get("customer_pocket")
        module = root / name
        signals = pocket_signals(module)
        baseline = cfg.get("baseline")
        if not isinstance(pocket, bool):
            out.append(f"{name}: customer_pocket must be true or false, got {pocket!r}")
            continue
        if pocket is False:
            if not cfg.get("reason"):
                out.append(f"{name}: customer_pocket: false needs a reason")
            if signals:
                gap(name, cfg, f"declares customer_pocket: false but {', '.join(signals)} build a customer-pocket "
                    "leg (non-null subAccountId / deposit-control GL 2100-2103)")
            elif baseline:
                out.append(f"{name}: baseline {baseline} is stale — no pocket leg found any more; remove it")
        else:
            mode = cfg.get("record_only")
            if mode not in RECORD_ONLY:
                out.append(f"{name}: customer_pocket: true needs record_only: client|owner, got {mode!r}")
            elif mode == "client":
                ok = calls_record_only(module)
                if not ok:
                    gap(name, cfg, f"declares customer_pocket: true but never calls {CLIENT} "
                        "(declaration + client-typed instance method call in another src/main file)")
                elif baseline:
                    out.append(f"{name}: baseline {baseline} is stale — {CLIENT} is now called; remove it")
            elif name != TRANSACTION_OWNER:
                out.append(f"{name}: record_only: owner is allowed only for {TRANSACTION_OWNER}")
            elif baseline:
                out.append(f"{name}: baseline on an owner entry has no meaning; remove it")
    return out, len(found)


def run(root: Path, enforce: bool) -> int:
    out, subjects = findings(root)
    for line in out:
        print(f"::{'error' if enforce else 'warning'}::pocket-posting-record-only: {line}")
    print(f"SUBJECTS={subjects}")
    print(f"pocket-posting-record-only: {subjects} posting module(s), {len(out)} finding(s)")
    if subjects == 0:
        print("::error::pocket-posting-record-only: no ledger-posting module detected — nothing was measured")
        return 1
    return 1 if (out and enforce) else 0


def _fixture(tmp: Path, decl: str, *, factory: str = "val l = JournalLineRequest(subAccountId = null)\n",
             record_only: tuple[str, ...] = (), post: bool = True,
             module: str = "openbank-interest-service") -> Path:
    root = tmp / f"case-{len(list(tmp.iterdir()))}"
    (root / "openbank-libs/governance").mkdir(parents=True)
    (root / RULES_YAML).write_text("pocket_posting_modules:\n  modules:\n" + decl)
    src = root / module / "src/main/kotlin"
    src.mkdir(parents=True)
    client = '@Path("/api/v1/journals")\ninterface LedgerRestClient {\n    @POST\n    fun postJournal()\n}\n' if post else "// POST /api/v1/journals\n"
    (src / "LedgerRestClient.kt").write_text(client)
    (src / "Factory.kt").write_text(factory)
    for i, text in enumerate(record_only):
        (src / f"Rec{i}.kt").write_text(text)
    (root / "openbank-ledger-service/src/main/kotlin").mkdir(parents=True)
    (root / "openbank-ledger-service/src/main/kotlin/R.kt").write_text('@Path("/api/v1/journals")\n@POST\n')
    return root


def self_test() -> int:
    false_ok = "    openbank-interest-service:\n      customer_pocket: false\n      reason: gl only\n"
    true_client = "    openbank-interest-service:\n      customer_pocket: true\n      record_only: client\n"
    sub = "val l = JournalLineRequest(subAccountId = accountId)\n"
    decl_rec = f"interface {CLIENT} {{ fun recordOnly() }}\n"
    use_rec = f"class U {{ fun record(c: {CLIENT}) {{ c.recordOnly() }} }}\n"
    inject_rec = f"class U(val c: {CLIENT})\n"
    true_owner = "    openbank-transaction-service:\n      customer_pocket: true\n      record_only: owner\n"
    wrong_owner = "    openbank-interest-service:\n      customer_pocket: true\n      record_only: owner\n"
    with tempfile.TemporaryDirectory() as d:
        tmp = Path(d)
        cases = [
            ("false + no pocket leg", _fixture(tmp, false_ok), False),
            ("undeclared poster", _fixture(tmp, "    openbank-other-service:\n      customer_pocket: false\n      reason: x\n"), True),
            ("false without reason", _fixture(tmp, "    openbank-interest-service:\n      customer_pocket: false\n"), True),
            ("false but sub-ledger leg", _fixture(tmp, false_ok, factory=sub), True),
            ("false but deposit-control GL", _fixture(tmp, false_ok, factory="val l = JournalLineRequest(gl = 2101)\n"), True),
            ("false + leg + baseline", _fixture(tmp, false_ok + "      baseline: '#1'\n", factory=sub), False),
            ("stale false baseline", _fixture(tmp, false_ok + "      baseline: '#1'\n"), True),
            ("true, client declared AND called", _fixture(tmp, true_client, factory=sub, record_only=(decl_rec, use_rec)), False),
            ("true, client declared only", _fixture(tmp, true_client, factory=sub, record_only=(decl_rec,)), True),
            ("true, client injected but never called", _fixture(tmp, true_client, factory=sub,
                                                                 record_only=(decl_rec, inject_rec)), True),
            ("true, no client", _fixture(tmp, true_client, factory=sub), True),
            ("true, no client + baseline", _fixture(tmp, true_client + "      baseline: '#1'\n", factory=sub), False),
            ("stale true baseline", _fixture(tmp, true_client + "      baseline: '#1'\n", factory=sub,
                                             record_only=(decl_rec, use_rec)), True),
            ("true without record_only", _fixture(tmp, "    openbank-interest-service:\n      customer_pocket: true\n", factory=sub), True),
            ("true, transaction-service owner", _fixture(tmp, true_owner, factory=sub,
                                                          module="openbank-transaction-service"), False),
            ("true, owner outside transaction-service", _fixture(tmp, wrong_owner, factory=sub), True),
            ("path only in a comment", _fixture(tmp, "", post=False), False),
        ]
        ok = True
        for label, root, expect_findings in cases:
            try:
                out, subjects = findings(root)
            except Exception as exc:  # a crash must not read as a pass
                print(f"SELF-TEST FAIL: {label}: raised {exc!r}")
                ok = False
                continue
            if label == "path only in a comment":
                good = subjects == 0 and not out
                enforce_exit = None
            else:
                enforce_exit = run(root, enforce=True)
                good = (bool(out) == expect_findings and subjects == 1
                        and enforce_exit == (1 if expect_findings else 0))
            print(f"SELF-TEST {'PASS' if good else 'FAIL'}: {label} (enforce_exit={enforce_exit})")
            if not good:
                print(f"  expected {'findings' if expect_findings else 'clean'}, got {out} (subjects={subjects})")
                ok = False
        print(f"self-test: {len(cases)} cases, " + ("pass" if ok else "FAIL"))
        return 0 if ok else 1


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=os.getcwd())
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()
    if args.self_test:
        return self_test()
    return run(Path(args.root), args.enforce)


if __name__ == "__main__":
    sys.exit(main())
