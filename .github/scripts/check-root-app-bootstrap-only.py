#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""OpenTofu may create the Argo CD root Application, but must never update it.

`gitops/bootstrap/root-app.yaml` declares automated sync with prune and selfHeal. When the
running root is paused on purpose, an ordinary platform apply would switch all of that back
on. `ignore_changes = all` on the resource limits OpenTofu to the first creation.

Every resource in an environment that reads root-app.yaml must carry that setting. Finding
no such resource is an error too: the check would otherwise pass after a rename.
"""
import argparse
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
MANIFEST = "bootstrap/root-app.yaml"
TOKEN = re.compile(r'"(?:\\.|[^"\\\n])*"|#[^\n]*|//[^\n]*|/\*.*?\*/', re.S)


def strip_comments(text):
    return TOKEN.sub(lambda m: m[0] if m[0].startswith('"') else " ", text)


def blocks(text, header):
    """Yield (match, body) for each block whose header matches; braces in strings do not count."""
    masked = TOKEN.sub(lambda m: '"' + "_" * (len(m[0]) - 2) + '"', text)
    for match in re.finditer(header, text):
        depth, start = 1, match.end()
        for pos in range(start, len(masked)):
            depth += {"{": 1, "}": -1}.get(masked[pos], 0)
            if depth == 0:
                yield match, text[start:pos]
                break


def check(text):
    """Return (resources that read the manifest, those an apply could update)."""
    seen, bad = [], []
    for match, body in blocks(strip_comments(text), r'(?m)^\s*resource\s+"([^"]+)"\s+"([^"]+)"\s*\{'):
        if MANIFEST not in body:
            continue
        name = f"{match[1]}.{match[2]}"
        seen.append(name)
        if not any(re.search(r"(?m)^\s*ignore_changes\s*=\s*all\s*$", inner)
                   for _, inner in blocks(body, r"\blifecycle\s*\{")):
            bad.append(name)
    return seen, bad


def self_test():
    def res(extra, manifest=MANIFEST):
        return ('resource "kubectl_manifest" "root" {\n'
                f'  yaml_body = file("${{path.module}}/../{manifest}")\n{extra}}}\n')
    guard = "  lifecycle {\n    ignore_changes = all\n  }\n"
    other = 'resource "x" "other" {\n' + guard + "}\n"
    cases = [
        ("guarded", res(guard), 1, 0),
        ("no lifecycle", res(""), 1, 1),
        ("only some fields ignored", res("  lifecycle {\n    ignore_changes = [yaml_body]\n  }\n"), 1, 1),
        ("guard commented out", res("  # lifecycle {\n  #   ignore_changes = all\n  # }\n"), 1, 1),
        ("setting outside lifecycle", res("  ignore_changes = all\n"), 1, 1),
        ("guard on another resource", other + res(""), 1, 1),
        ("manifest only in a comment", 'resource "x" "y" {\n  # bootstrap/root-app.yaml\n}\n', 0, 0),
        ("another manifest", res("", "bootstrap/other.yaml"), 0, 0),
    ]
    failed = [name for name, text, seen, bad in cases
              if tuple(map(len, check(text))) != (seen, bad)]
    for name in failed:
        print(f"self-test FAIL: {name}")
    print(f"self-test: {len(cases) - len(failed)}/{len(cases)} cases passed")
    return 1 if failed else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    if parser.parse_args().self_test:
        return self_test()
    seen, bad = [], []
    for path in sorted((ROOT / "openbank-infra/aws").rglob("*.tf")):
        if ".terraform" in path.parts:
            continue
        found, wrong = check(path.read_text(encoding="utf-8"))
        rel = path.relative_to(ROOT)
        seen += found
        bad += [f"{rel}: {name}" for name in wrong]
    print(f"SUBJECTS={len(seen)}  # resources that apply {MANIFEST}")
    if not seen:
        print(f"::error::no OpenTofu resource applies {MANIFEST}; update this check if it moved")
        return 1
    for item in bad:
        print(f"::error::{item} needs lifecycle {{ ignore_changes = all }}: without it a platform "
              "apply can switch the root Application's automated sync back on")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
