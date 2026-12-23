#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail when an OPA install copy or sidecar image drifts from .github/opa-pin.yaml.

WHY THIS EXISTS
---------------
Four workflows each carried their own OPA version and checksums, and comments asked
humans to bump them together. #19323 changed one copy. The sidecar tag lives in
gitops, including a factoring pin that stayed on 1.21.1 after the fleet and the
live pods moved to 1.23.3. A comment is not a check.

The pin file is the one place. This gate enumerates every workflow that downloads
an OPA binary and every openpolicyagent/opa image reference under openbank-infra,
whatever the file suffix. A short hand-kept list of the four workflows would read
as passing when a fifth installer appeared. A `.yaml` workflow, an untagged
`latest` image, a digest-only reference, or a pin outside `.yaml`/`.yml` is a
drift too: those copies are how a fifth installer stays invisible.

Usage:  check-opa-version-parity.py [--root DIR] [--enforce] [--self-test]
"""

from __future__ import annotations

import argparse
import pathlib
import re
import sys
import tempfile

import yaml

PIN = pathlib.Path(".github/opa-pin.yaml")
WORKFLOWS = pathlib.Path(".github/workflows")
INFRA = pathlib.Path("openbank-infra")
VERSION_IN_URL = re.compile(
    r"(?:open-policy-agent/opa/releases/download/v|openpolicyagent\.org/downloads/v|"
    r"gh release download v)(\d+\.\d+\.\d+)"
)
OPA_VERSION_ASSIGN = re.compile(r'OPA_VERSION="(\d+\.\d+\.\d+)"')
SUFFIX_CHECKSUM = re.compile(
    r'SUFFIX="(darwin_arm64_static|darwin_amd64|linux_arm64_static|linux_amd64)";\s*'
    r'OPA_SHA256="([0-9a-f]{64})"'
)
BARE_CHECKSUM = re.compile(r"(?<![0-9a-f])([0-9a-f]{64})(?![0-9a-f])")
# A tag or a digest makes this an image reference. A bare name in a comment is not.
IMAGE = re.compile(
    r"openpolicyagent/opa(?::([A-Za-z0-9._-]+))?(?:@(?i:sha256):([0-9a-fA-F]{64}))?"
)
IMAGE_REF = re.compile(r"openpolicyagent/opa(?::|@(?i:sha256):)")
KUSTOMIZE_OPA = re.compile(
    r"(?:^|\n)[ \t-]*(?:name|newName):\s*[\"']?(?:docker\.io/)?openpolicyagent/opa[\"']?\s*(?:\n|$)"
)
KUSTOMIZE_TAG = re.compile(r"(?:^|\n)[ \t-]*newTag:\s*[\"']?([^\s\"']+)")
ACTIONS = pathlib.Path(".github/actions")
INSTALL_HINT = re.compile(
    r"OPA_SHA256|open-policy-agent/opa/releases/download/v|openpolicyagent\.org/downloads/v|"
    r"gh release download v\d+\.\d+\.\d+ --repo open-policy-agent/opa"
)


def load_pin(root: pathlib.Path) -> dict:
    path = root / PIN
    data = yaml.safe_load(path.read_text())
    if not isinstance(data, dict):
        raise ValueError(f"{PIN} is not a mapping")
    version = data.get("version")
    digest = data.get("image_digest")
    checksums = data.get("checksums")
    if not isinstance(version, str) or not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError(f"{PIN} version is missing")
    if not isinstance(digest, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise ValueError(f"{PIN} image_digest is missing")
    if not isinstance(checksums, dict) or set(checksums) != {
        "darwin_arm64_static",
        "darwin_amd64",
        "linux_arm64_static",
        "linux_amd64",
    }:
        raise ValueError(f"{PIN} checksums must name the four release platforms")
    for name, value in checksums.items():
        if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
            raise ValueError(f"{PIN} checksum {name} is not a sha256")
    return {"version": version, "image_digest": digest, "checksums": checksums}


def workflow_findings(path: pathlib.Path, pin: dict) -> list[str]:
    text = path.read_text()
    if not INSTALL_HINT.search(text):
        return []
    found: list[str] = []
    versions = set(VERSION_IN_URL.findall(text)) | set(OPA_VERSION_ASSIGN.findall(text))
    if not versions:
        found.append(f"{path}: installs OPA but names no version")
    for version in sorted(versions):
        if version != pin["version"]:
            found.append(f"{path}: OPA version {version} differs from pin {pin['version']}")
    pairs = SUFFIX_CHECKSUM.findall(text)
    if pairs:
        seen = set()
        for suffix, digest in pairs:
            seen.add(suffix)
            if digest != pin["checksums"][suffix]:
                found.append(f"{path}: checksum for {suffix} differs from the pin")
        # A Linux-only installer may omit the darwin checksums. Naming a platform
        # is not a checksum: every SUFFIX the file selects must have its own pair,
        # and linux_amd64 must be one of them.
        named = set(re.findall(r'SUFFIX="([^"]+)"', text))
        for suffix in sorted(named):
            if suffix in pin["checksums"] and suffix not in seen:
                found.append(f"{path}: no checksum for {suffix}")
        if "linux_amd64" not in seen:
            found.append(f"{path}: no linux_amd64 checksum")
    else:
        checksums = set(BARE_CHECKSUM.findall(text))
        expected = set(pin["checksums"].values())
        if not checksums & expected:
            found.append(f"{path}: installs OPA but carries none of the pinned checksums")
        unexpected = checksums - expected
        # Other sha256 values in the same file are action pins or unrelated. Only
        # flag a checksum that sits next to an OPA download and is not in the pin.
        for digest in sorted(unexpected):
            window = text[max(0, text.find(digest) - 180) : text.find(digest) + 80]
            if "opa" in window.lower() and digest not in expected:
                found.append(f"{path}: checksum {digest} is not in the OPA pin")
    return found


def image_findings(root: pathlib.Path, pin: dict) -> tuple[list[str], int]:
    found: list[str] = []
    count = 0
    infra = root / INFRA
    if not infra.is_dir():
        return [f"{INFRA} is missing"], 0
    for path in sorted(infra.rglob("*")):
        if not path.is_file():
            continue
        text = path.read_text(errors="replace")
        rel = path.relative_to(root)
        if IMAGE_REF.search(text):
            for match in IMAGE.finditer(text):
                version, digest = match.group(1), match.group(2)
                if version is None and digest is None:
                    continue
                count += 1
                if version is None:
                    found.append(f"{rel}: sidecar image has no version tag")
                elif version != pin["version"]:
                    found.append(f"{rel}: sidecar image {version} differs from pin {pin['version']}")
                if digest and f"sha256:{digest.lower()}" != pin["image_digest"]:
                    found.append(f"{rel}: sidecar digest differs from the pin")
        if KUSTOMIZE_OPA.search(text):
            tags = KUSTOMIZE_TAG.findall(text)
            if not tags:
                found.append(f"{rel}: kustomize names openpolicyagent/opa and sets no newTag")
            for tag in tags:
                count += 1
                if tag != pin["version"]:
                    found.append(f"{rel}: sidecar image {tag} differs from pin {pin['version']}")
    return found, count


def check(root: pathlib.Path) -> tuple[list[str], int]:
    pin = load_pin(root)
    findings: list[str] = []
    workflows = 0
    workflow_dir = root / WORKFLOWS
    if not workflow_dir.is_dir():
        return [f"{WORKFLOWS} is missing"], 0
    for path in sorted(workflow_dir.rglob("*")):
        if path.suffix not in {".yml", ".yaml"} or not path.is_file():
            continue
        hits = workflow_findings(path, pin)
        if INSTALL_HINT.search(path.read_text()):
            workflows += 1
            findings.extend(hits)
    action_dir = root / ACTIONS
    if action_dir.is_dir():
        for path in sorted(action_dir.rglob("*")):
            if path.name not in {"action.yml", "action.yaml"} or not path.is_file():
                continue
            hits = workflow_findings(path, pin)
            if INSTALL_HINT.search(path.read_text()):
                workflows += 1
                findings.extend(hits)
    images, image_count = image_findings(root, pin)
    findings.extend(images)
    if workflows == 0:
        findings.append("no workflow installs OPA")
    if image_count == 0:
        findings.append("no openpolicyagent/opa image found under openbank-infra")
    return findings, workflows + image_count


def write_fixture(root: pathlib.Path, *, version: str = "1.23.3", checksum: str | None = None,
                  image: str = "1.23.3") -> None:
    pin = {
        "version": "1.23.3",
        "image_digest": "sha256:" + ("a" * 64),
        "checksums": {
            "darwin_arm64_static": "1" * 64,
            "darwin_amd64": "2" * 64,
            "linux_arm64_static": "3" * 64,
            "linux_amd64": "4" * 64,
        },
    }
    (root / ".github/workflows").mkdir(parents=True, exist_ok=True)
    (root / "openbank-infra").mkdir(exist_ok=True)
    (root / PIN).write_text(yaml.safe_dump(pin))
    digest = checksum or pin["checksums"]["linux_amd64"]
    (root / ".github/workflows/opa-policy.yml").write_text(
        "jobs:\n  verify:\n    steps:\n      - run: |\n"
        f'          OPA_VERSION="{version}"\n'
        '          SUFFIX="linux_amd64"; OPA_SHA256="' + digest + '"\n'
        f'          curl https://openpolicyagent.org/downloads/v{version}/opa_${{SUFFIX}}\n'
    )
    (root / "openbank-infra/service.yaml").write_text(
        f"image: docker.io/openpolicyagent/opa:{image}\n"
    )


def self_test() -> int:
    cases = []

    def run_case(label: str, mutate, predicate) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            write_fixture(root)
            mutate(root)
            findings, subjects = check(root)
            cases.append((label, predicate(findings, subjects), findings))

    run_case("matching copies pass", lambda root: None, lambda findings, subjects: findings == [] and subjects == 2)
    run_case(
        "workflow version mismatch fails",
        lambda root: write_fixture(root, version="1.21.1"),
        lambda findings, subjects: any("version" in item for item in findings),
    )
    run_case(
        "checksum mismatch fails",
        lambda root: write_fixture(root, checksum="b" * 64),
        lambda findings, subjects: any("checksum" in item for item in findings),
    )
    run_case(
        "sidecar tag mismatch fails",
        lambda root: write_fixture(root, image="1.21.1"),
        lambda findings, subjects: any("sidecar" in item for item in findings),
    )
    run_case(
        "sidecar digest mismatch fails",
        lambda root: (root / "openbank-infra/service.yaml").write_text(
            "image: docker.io/openpolicyagent/opa:1.23.3@sha256:" + ("b" * 64) + "\n"
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
    )
    run_case(
        "untagged latest sidecar fails",
        lambda root: (root / "openbank-infra/service.yaml").write_text(
            "image: docker.io/openpolicyagent/opa:latest\n"
        ),
        lambda findings, subjects: any("latest" in item for item in findings),
    )
    run_case(
        "digest-only sidecar fails",
        lambda root: (root / "openbank-infra/service.yaml").write_text(
            "image: docker.io/openpolicyagent/opa@sha256:" + ("c" * 64) + "\n"
        ),
        lambda findings, subjects: any("no version tag" in item for item in findings),
    )
    run_case(
        "json sidecar mismatch fails",
        lambda root: (root / "openbank-infra/pin.json").write_text(
            '{"image": "docker.io/openpolicyagent/opa:1.21.1"}\n'
        ),
        lambda findings, subjects: any("pin.json" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "yaml workflow mismatch fails",
        lambda root: (root / ".github/workflows/extra-opa.yaml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: |\n"
            '          curl https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64\n'
            '          printf \'%s  opa\\n\' \'4444444444444444444444444444444444444444444444444444444444444444\'\n'
        ),
        lambda findings, subjects: any("extra-opa.yaml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "missing linux checksum fails",
        lambda root: (root / ".github/workflows/opa-policy.yml").write_text(
            (root / ".github/workflows/opa-policy.yml").read_text().replace(
                'SUFFIX="linux_amd64"; OPA_SHA256="' + ("4" * 64) + '"',
                'SUFFIX="linux_arm64_static"; OPA_SHA256="' + ("3" * 64) + '"\n'
                '          SUFFIX="linux_amd64"; OPA_SHA256=""',
            )
        ),
        lambda findings, subjects: any("linux_amd64" in item for item in findings),
    )
    run_case(
        "uppercase digest mismatch fails",
        lambda root: (root / "openbank-infra/service.yaml").write_text(
            "image: docker.io/openpolicyagent/opa:1.23.3@sha256:" + ("B" * 64) + "\n"
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
    )
    run_case(
        "composite action mismatch fails",
        lambda root: (
            (root / ".github/actions/install-opa").mkdir(parents=True),
            (root / ".github/actions/install-opa/action.yml").write_text(
                "runs:\n  using: composite\n  steps:\n    - shell: bash\n      run: |\n"
                '          curl https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64\n'
                '          printf \'%s  opa\\n\' \'4444444444444444444444444444444444444444444444444444444444444444\'\n'
            ),
        ),
        lambda findings, subjects: any("action.yml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "kustomize newTag mismatch fails",
        lambda root: (root / "openbank-infra/kustomization.yaml").write_text(
            "images:\n  - name: openpolicyagent/opa\n    newTag: \"1.21.1\"\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )

    failed = 0
    for label, ok, findings in cases:
        if not ok:
            failed += 1
            print(f"selftest FAIL: {label}: {findings}")
    if failed:
        return 1
    print(
        f"selftest OK: {len(cases)} fixture(s) — match, version, checksum, sidecar, "
        "digest, latest, digest-only, json, yaml workflow, checksum, action, kustomize."
    )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", default=".")
    parser.add_argument("--enforce", action="store_true")
    parser.add_argument("--self-test", action="store_true", dest="self_test")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    root = pathlib.Path(args.root)
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
    import gatelib

    try:
        findings, subjects = check(root)
    except (OSError, ValueError, yaml.YAMLError) as exc:
        print(f"::error::{exc}")
        gatelib.subjects_unresolved(str(exc))
        return 1
    for item in findings:
        print(("::error::" if args.enforce else "::warning::") + item)
    gatelib.subjects(subjects, "OPA install copies and sidecar images")
    print(
        "check-opa-version-parity: "
        + ("clean." if not findings else f"{len(findings)} finding(s).")
    )
    return 1 if findings and args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
