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
import ast
import os
import pathlib
import re
import sys
import tempfile

import yaml

PIN = pathlib.Path(".github/opa-pin.yaml")
WORKFLOWS = pathlib.Path(".github/workflows")
INFRA = pathlib.Path("openbank-infra")
VERSION_IN_URL = re.compile(
    r"(?:open-policy-agent/opa/releases/download/\s*v?|openpolicyagent\.org/downloads/\s*v?|"
    r"gh release download v)(\d+\.\d+\.\d+)"
)
GH_RELEASE_VERSION = re.compile(
    r"gh release download\b.*?\bv(\d+\.\d+\.\d+)"
)
LATEST_DOWNLOAD = re.compile(
    r"open-policy-agent/opa/releases/latest/download|openpolicyagent\.org/downloads/latest"
)
GH_RELEASE = re.compile(r"gh release download\b.*open-policy-agent/opa")
# gh accepts --repo, -R, and GH_REPO, with or without quotes, and with a github.com/ prefix.
OPA_REPO = re.compile(
    r"(?:--repo(?:=|\s+)|(?:^|\s)-R(?:=|\s*)|GH_REPO\s*[:=]\s*)"
    r"[\"']?(?:https://github\.com/|github\.com/)?open-policy-agent/opa[\"']?"
)
GH_DOWNLOAD = re.compile(r"\bgh\b.*\brelease\s+download\b")
OPA_VERSION_ASSIGN = re.compile(r'OPA_VERSION="(\d+\.\d+\.\d+)"')
SUFFIX_CHECKSUM = re.compile(
    r'SUFFIX="(darwin_arm64_static|darwin_amd64|linux_arm64_static|linux_amd64)";\s*'
    r'OPA_SHA256="([0-9a-f]{64})"'
)
BARE_CHECKSUM = re.compile(r"(?<![0-9a-f])([0-9a-f]{64})(?![0-9a-f])")
# A tag or a digest makes this an image reference. A bare name in a comment is not.
OPA_IMAGE_NAME = r"(?:openpolicyagent/opa|open-policy-agent/opa)"
IMAGE = re.compile(
    OPA_IMAGE_NAME + r"(?::([A-Za-z0-9._-]+))?(?:@(?i:sha256):([0-9a-fA-F]{64}))?"
)
IMAGE_REF = re.compile(OPA_IMAGE_NAME + r"(?::|@(?i:sha256):)")
OPA_IMAGE_REF = (
    r"(?:(?:(?!github\.com/)[A-Za-z0-9.-]+(?::[0-9]+)?/)?openpolicyagent/opa|"
    r"(?:(?!github\.com/)[A-Za-z0-9.-]+(?::[0-9]+)?/)open-policy-agent/opa)"
)
UNTAGGED_IMAGE = re.compile(
    r"(?:(?:^|\n)\s*(?:-\s*)?image:|^\s*FROM)\s*[\"']?" + OPA_IMAGE_REF + r"[\"']?\s*(?:#.*)?$",
    re.MULTILINE,
)
KUSTOMIZE_OPA = re.compile(
    r"(?:^|\n)[ \t-]*(?:name|newName):\s*[\"']?" + OPA_IMAGE_REF + r"[\"']?\s*(?:\n|$)"
)
KUSTOMIZE_TAG = re.compile(r"(?:^|\n)[ \t-]*newTag:\s*[\"']?([^\s\"']+)")
KUSTOMIZE_DIGEST = re.compile(r"(?:^|\n)[ \t-]*digest:\s*[\"']?(sha256:[0-9a-fA-F]{64})")
HELM_OPA = re.compile(
    r"(?:^|\n)\s*repository:\s*[\"']?" + OPA_IMAGE_REF + r"[\"']?\s*(?:\n|$)"
)
HELM_TAG = re.compile(r"(?:^|\n)\s*tag:\s*[\"']?([^\s\"']+)")
HELM_DIGEST = re.compile(r"(?:^|\n)\s*digest:\s*[\"']?(sha256:[0-9a-fA-F]{64})")
ACTIONS = pathlib.Path(".github/actions")
SCRIPTS = pathlib.Path(".github/scripts")
SCRIPT_REF = re.compile(r"\.github/scripts/[A-Za-z0-9_./-]+")
# `build` and `dist` are not skipped. GitOps and `src/**/build` can hold a tracked pin copy.
SKIP_DIRS = {".git", ".gradle", "node_modules", "__pycache__", ".idea"}
BINARY_SUFFIXES = {
    ".gz", ".zip", ".jar", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico",
    ".ttf", ".woff", ".woff2", ".pdf", ".class", ".so", ".dylib", ".bin",
}
OPA_TOKEN = re.compile(rb"opa|openpolicyagent|open-policy-agent", re.IGNORECASE)
SHELL_SELFTEST = re.compile(
    r"""if \[ "\$\{1:-\}" = "--self-test" \]; then\n[\s\S]*?\n  exit 0\nfi\n"""
)


def _container_build_file(path: pathlib.Path) -> bool:
    # Path.suffix of Dockerfile.native is .native and of service.Dockerfile is
    # .Dockerfile. Both still build an image and can download an OPA binary.
    name = path.name.lower()
    return (
        "dockerfile" in name
        or name == "containerfile"
        or name.startswith("containerfile.")
        or name.endswith(".containerfile")
        or path.name.startswith("docker-compose")
    )


def _iter_files(root: pathlib.Path):
    for dirpath, dirnames, filenames in os.walk(root):
        # Hexagonal ports live under `port/out`. An IntelliJ `out/` beside `src/`
        # is compile output and is not a pin copy.
        kept = []
        for name in dirnames:
            if name in SKIP_DIRS:
                continue
            # IntelliJ writes compile output to `out/` beside `src/`. Any other
            # directory named `out`, including GitOps and script copies, stays in the scan.
            if name == "out" and (pathlib.Path(dirpath) / "src").is_dir():
                continue
            kept.append(name)
        dirnames[:] = kept
        for name in filenames:
            if pathlib.Path(name).suffix.lower() in BINARY_SUFFIXES:
                continue
            yield pathlib.Path(dirpath) / name


_SCAN_CACHE: dict[str, str | None] = {}


def _read_scan_text(path: pathlib.Path) -> str | None:
    # Most of the tree cannot name an OPA install or sidecar. A byte search
    # skips the decode and the checker parse for those files. The install
    # scan and the image scan walk the same tree, so the second walk reuses
    # the first read.
    key = str(path)
    if key in _SCAN_CACHE:
        return _SCAN_CACHE[key]
    raw = path.read_bytes()
    if b"\0" in raw or OPA_TOKEN.search(raw) is None:
        text = None
    else:
        text = raw.decode("utf-8", errors="replace")
    _SCAN_CACHE[key] = text
    return text


def _mentions_opa(text: str) -> bool:
    lowered = text.lower()
    return "opa" in lowered or "openpolicyagent" in lowered or "open-policy-agent" in lowered


def _live_checker_text(path: pathlib.Path, text: str) -> str:
    # A checker self-test may quote an old OPA pin as a sample. A live pin in
    # the same file, outside that self-test, is still a copy.
    if not (path.name.startswith("check-") or path.name.startswith("check_")):
        return text
    if path.name.endswith("_test.py"):
        return text
    if not (
        "def self_test" in text
        or "def selftest" in text
        or "self-test" in text
        or "--self-test" in text
    ):
        return text
    live = text
    if path.suffix == ".py":
        try:
            tree = ast.parse(text)
        except SyntaxError:
            tree = None
        if tree is not None:
            lines = live.splitlines(keepends=True)
            for node in tree.body:
                if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name in {
                    "self_test",
                    "selftest",
                }:
                    for index in range(node.lineno - 1, node.end_lineno or node.lineno):
                        if 0 <= index < len(lines):
                            lines[index] = "\n"
            live = "".join(lines)
            # A fixture constant used only by the self-test is a sample. A pin
            # that live code reads, or that nothing reads, stays in the scan.
            if tree is not None:
                live = _blank_selftest_only_constants(tree, live)
    live = SHELL_SELFTEST.sub("", live)
    # Self-test bodies are already blanked. A live triple-quoted pin outside that
    # body is still a copy, so the remaining source stays in the scan.
    return live


def _blank_selftest_only_constants(tree: ast.AST, live: str) -> str:
    self_fn = None
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name in {
            "self_test",
            "selftest",
        }:
            self_fn = node
            break
    if self_fn is None:
        return live
    used_in_self = {
        child.id
        for child in ast.walk(self_fn)
        if isinstance(child, ast.Name) and isinstance(child.ctx, ast.Load)
    }
    used_elsewhere: set[str] = set()
    for node in tree.body:
        if node is self_fn:
            continue
        for child in ast.walk(node):
            if isinstance(child, ast.Name) and isinstance(child.ctx, ast.Load):
                used_elsewhere.add(child.id)
    fixture_names = used_in_self - used_elsewhere
    if not fixture_names:
        return live
    lines = live.splitlines(keepends=True)
    for node in tree.body:
        targets: list[str] = []
        if isinstance(node, ast.Assign):
            targets = [target.id for target in node.targets if isinstance(target, ast.Name)]
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            targets = [node.target.id]
        if targets and all(name in fixture_names for name in targets):
            for index in range(node.lineno - 1, node.end_lineno or node.lineno):
                if 0 <= index < len(lines):
                    lines[index] = "\n"
    return "".join(lines)
INSTALL_HINT = re.compile(
    r"OPA_SHA256|open-policy-agent/opa/releases/(?:download/\s*v?\d|latest/download)|"
    r"openpolicyagent\.org/downloads/(?:\s*v?\d|latest)|"
    r"(?:--repo(?:=|\s+)|(?:^|\s)-R(?:=|\s*)|GH_REPO\s*[:=]\s*)"
    r"[\"']?(?:https://github\.com/|github\.com/)?open-policy-agent/opa|"
    r"go\s+(?:(?:-C\s+\S+|-[^\s]+)\s+)*install\s+"
    r"(?:(?:-C\s+\S+|-[^\s]+)\s+)*"
    r"[\"']?(?:github\.com/)?open-policy-agent/opa(?:/v\d+)?"
)
# `go install module@version` is how this repo already pins a CI tool. The
# module path may carry a `/v1` suffix, and the version may be `@latest`.
# Flags such as `-v` or `-mod=mod` can sit between `install` and the module.
# `-C` takes a directory argument, `go -C dir install` is the same install,
# and shell quotes around the module do not change it.
GO_INSTALL = re.compile(
    r"go\s+(?:(?:-C\s+\S+|-[^\s]+)\s+)*install\s+"
    r"(?:(?:-C\s+\S+|-[^\s]+)\s+)*"
    r"[\"']?(?:github\.com/)?open-policy-agent/opa(?:/v\d+)?"
    r"(?:@(v(\d+\.\d+\.\d+)|latest))?[\"']?"
)
# Operational copies are not limited to shell and YAML. A download in a
# `.toml`, `.go`, or template file is still an install copy.
INSTALL_SUFFIXES = {
    ".py", ".sh", ".bash", ".yml", ".yaml", ".mk", ".groovy", ".kts", ".kt", ".java",
    ".gradle", ".xml", ".ts", ".tsx", ".json", ".properties",
    ".mjs", ".cjs", ".js", ".tf",
    ".tfvars", ".hcl", ".tftpl", ".tmpl", ".tpl",
    ".go", ".toml", ".gotmpl", ".j2", ".example", ".env", ".conf", ".in", ".template",
}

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


def _joined_lines(text: str) -> str:
    # A shell continuation removes the newline. Inserting a space hides a version
    # split across the continuation.
    return re.sub(r"\\\n\s*", "", text)


def _joined_strings(text: str) -> str:
    # Bash `""` / `''` and Python `" "` / `' '` / `"+" ` concatenate adjacent literals.
    joined = _joined_lines(text)
    joined = re.sub(r'"\s*#[^\n]*\n\s*"', "", joined)
    joined = re.sub(r"'\s*#[^\n]*\n\s*'", "", joined)
    joined = re.sub(r'"\s*\+\s*"', "", joined)
    joined = re.sub(r"'\s*\+\s*'", "", joined)
    joined = re.sub(r'"\s*"', "", joined)
    joined = re.sub(r"'\s*'", "", joined)
    return joined


def _installs_opa(text: str) -> bool:
    # A continued download URL splits "downloads/" from the version. The raw
    # text then misses the install hint even though the joined command still
    # downloads OPA. Joining every file is the slow path; only a file that
    # already names an OPA download, a release, or a line continuation needs it.
    if INSTALL_HINT.search(text) or GO_INSTALL.search(text):
        return True
    lowered = text.lower()
    if not (
        "\\" in text
        or "downloads/" in lowered
        or "releases/" in lowered
        or "opa_sha256" in lowered
        or "open-policy-agent/opa" in lowered
        or "go install" in lowered
    ):
        return False
    joined = _joined_lines(text)
    joined_strings = _joined_strings(text)
    return bool(
        INSTALL_HINT.search(joined)
        or INSTALL_HINT.search(joined_strings)
        or GO_INSTALL.search(joined)
        or GO_INSTALL.search(joined_strings)
    )


def _gh_opa_commands(text: str) -> list[str]:
    commands = []
    joined = _joined_lines(text)
    for line in joined.splitlines():
        if GH_DOWNLOAD.search(line) and OPA_REPO.search(line):
            commands.append(line)
    # GH_REPO may be a workflow or step env key on another line. A pinned
    # same-line download must not hide a second unversioned download.
    if OPA_REPO.search(text) and GH_DOWNLOAD.search(joined):
        for line in joined.splitlines():
            if GH_DOWNLOAD.search(line) and line not in commands:
                commands.append(line)
    return commands


def _without_quoted(text: str) -> str:
    # A checker fixture quotes an old download as a sample. A live curl in the
    # same file is not inside those quotes.
    return re.sub(
        r'"""[\s\S]*?"""|\'\'\'[\s\S]*?\'\'\'|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
        "",
        text,
    )


def workflow_findings(path: pathlib.Path, pin: dict, text: str | None = None) -> list[str]:
    if text is None:
        text = path.read_text(errors="replace")
    if not _installs_opa(text):
        return []
    found: list[str] = []
    if LATEST_DOWNLOAD.search(text):
        found.append(f"{path}: installs OPA from latest")
    gh_commands = _gh_opa_commands(text)
    gh_versions = set()
    for command in gh_commands:
        match = re.search(r"\bv(\d+\.\d+\.\d+)\b", command)
        if match:
            gh_versions.add(match.group(1))
        else:
            # Each download is its own install. A pinned sibling does not version this one.
            found.append(f"{path}: gh release download names no OPA version")
    go_versions = set()
    for match in GO_INSTALL.finditer(_joined_lines(text)):
        spec = match.group(1)
        if spec is None:
            found.append(f"{path}: go install names no OPA version")
        elif spec == "latest":
            found.append(f"{path}: installs OPA from latest")
        else:
            go_versions.add(match.group(2))
    versions = (
        set(VERSION_IN_URL.findall(text))
        | set(VERSION_IN_URL.findall(_joined_lines(text)))
        | set(VERSION_IN_URL.findall(_joined_strings(text)))
        | set(OPA_VERSION_ASSIGN.findall(text))
        | gh_versions
        | go_versions
    )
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
    for path in sorted(_iter_files(root)):
        if not path.is_file():
            continue
        under_infra = INFRA in path.relative_to(root).parents or path.relative_to(root).parts[:1] == (str(INFRA),)
        deploy_like = (
            path.suffix in {".yml", ".yaml", ".json", ".xml"}
            or "Dockerfile" in path.name
            or path.name == "Containerfile"
            or path.name.startswith("docker-compose")
        )
        # A runtime test, a Makefile, a suffixless installer, and a service-local
        # script are still image copies. Skipping *_test.py left those pins green.
        install_copy = (
            path.name in {"Makefile", "makefile", "GNUmakefile"}
            or path.suffix.lower() in INSTALL_SUFFIXES
            or path.suffix == ""
            or _container_build_file(path)
        )
        script_copy = path.name != "check-opa-version-parity.py" and (
            (root / SCRIPTS) in path.parents
            or (root / "scripts") in path.parents
            or install_copy
        )
        if path.name == "check-opa-version-parity.py":
            continue
        if not under_infra and not deploy_like and not script_copy:
            continue
        scanned = _read_scan_text(path)
        if scanned is None:
            continue
        text = _live_checker_text(path, scanned)
        if "openpolicyagent/opa" not in text and "open-policy-agent/opa" not in text:
            continue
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
        if UNTAGGED_IMAGE.search(text):
            count += 1
            found.append(f"{rel}: sidecar image has no version tag")
        if KUSTOMIZE_OPA.search(text):
            tags = KUSTOMIZE_TAG.findall(text)
            if not tags:
                found.append(f"{rel}: kustomize names openpolicyagent/opa and sets no newTag")
            for tag in tags:
                count += 1
                if tag != pin["version"]:
                    found.append(f"{rel}: sidecar image {tag} differs from pin {pin['version']}")
            for digest in KUSTOMIZE_DIGEST.findall(text):
                if digest.lower() != pin["image_digest"]:
                    found.append(f"{rel}: sidecar digest differs from the pin")
        if HELM_OPA.search(text):
            tags = HELM_TAG.findall(text)
            if not tags:
                found.append(f"{rel}: helm names openpolicyagent/opa and sets no tag")
            for tag in tags:
                count += 1
                if tag != pin["version"]:
                    found.append(f"{rel}: sidecar image {tag} differs from pin {pin['version']}")
            for digest in HELM_DIGEST.findall(text):
                if digest.lower() != pin["image_digest"]:
                    found.append(f"{rel}: sidecar digest differs from the pin")
    return found, count


def workflow_image_findings(path: pathlib.Path, pin: dict) -> list[str]:
    text = path.read_text(errors="replace")
    found: list[str] = []
    if UNTAGGED_IMAGE.search(text) or re.search(OPA_IMAGE_REF + r"(?:[\"'\s]|$)", text):
        if UNTAGGED_IMAGE.search(text) or (
            re.search(OPA_IMAGE_NAME, text) and not IMAGE_REF.search(text) and "releases/" not in text
        ):
            # A download URL is not an image. A bare image name in a workflow is.
            # open-policy-agent/opa is also the GitHub release repo. A bare copy of
            # that name is an image only when a registry prefixes it.
            if re.search(
                r"(?:^|[\s\"'])" + OPA_IMAGE_REF + r"(?:[\"'\s]|$)",
                text,
            ):
                found.append(f"{path}: sidecar image has no version tag")
    for match in IMAGE.finditer(text):
        version, digest = match.group(1), match.group(2)
        if version is None and digest is None:
            continue
        if version is None:
            found.append(f"{path}: sidecar image has no version tag")
        elif version != pin["version"]:
            found.append(f"{path}: sidecar image {version} differs from pin {pin['version']}")
        if digest and f"sha256:{digest.lower()}" != pin["image_digest"]:
            found.append(f"{path}: sidecar digest differs from the pin")
    return found


def _eval_py_str(node: ast.AST) -> str | None:
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left = _eval_py_str(node.left)
        right = _eval_py_str(node.right)
        if left is not None and right is not None:
            return left + right
    return None


def _image_findings_in_text(rel: pathlib.Path, text: str, pin: dict) -> tuple[list[str], int]:
    found: list[str] = []
    count = 0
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
    return found, count


def deploy_image_findings(root: pathlib.Path, pin: dict) -> tuple[list[str], int]:
    # Adjacent string literals, including single quotes and a comment between
    # them, are one constant in the AST. A `+` join is evaluated too. A deploy
    # file that names an OPA image but yields no constant is a finding.
    found: list[str] = []
    count = 0
    for path in sorted(_iter_files(root)):
        # A deploy test that pins the sidecar image is still a copy. Skipping
        # test_ left test_retained_worker.py free to drift while the gate stayed green.
        if path.suffix != ".py" or path.parent.name != "deploy":
            continue
        text = _read_scan_text(path)
        if text is None:
            continue
        if "openpolicyagent/opa" not in text and "open-policy-agent/opa" not in text:
            continue
        rel = path.relative_to(root)
        try:
            tree = ast.parse(text)
        except SyntaxError:
            found.append(f"{rel}: deploy pin is not parseable")
            count += 1
            continue
        resolved: list[str] = []
        for node in ast.walk(tree):
            value = _eval_py_str(node)
            if value and IMAGE_REF.search(value):
                resolved.append(value)
        if not resolved:
            found.append(f"{rel}: OPA image pin is not a constant string")
            count += 1
            continue
        pinned = False
        for value in resolved:
            piece, n = _image_findings_in_text(rel, value, pin)
            found.extend(piece)
            count += n
            if n:
                pinned = True
            elif IMAGE_REF.search(value) or re.search(OPA_IMAGE_NAME + r"(?:[\"'\s]|$)", value):
                # A format string or join leaves an OPA name with no version the pin check can read.
                found.append(f"{rel}: OPA image pin is not a constant string")
                count += 1
        if not pinned and not any("not a constant" in item for item in found):
            found.append(f"{rel}: OPA image pin is not a constant string")
            count += 1
    return found, count


def kotlin_image_findings(root: pathlib.Path, pin: dict) -> tuple[list[str], int]:
    found: list[str] = []
    count = 0
    for path in sorted(
        path for path in _iter_files(root) if path.suffix in {".kt", ".java", ".groovy", ".kts"}
    ):
        text_path = str(path)
        if "/src/test/" not in text_path and "/src/main/" not in text_path and "/src/testFixtures/" not in text_path:
            continue
        text = _read_scan_text(path)
        if text is None:
            continue
        if "openpolicyagent/opa" not in text and "open-policy-agent/opa" not in text:
            continue
        # A comment pin must not hide an untagged or interpolated constant.
        text = re.sub(r"//.*?$", "", text, flags=re.M)
        text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
        # `"openpolicyagent/opa:" + "1.21.1"` is one image once the concatenation is joined.
        joined = re.sub(r'"\s*\+\s*"', "", text)
        if re.search(r"[\"']" + OPA_IMAGE_REF + r"[\"']", joined) and not IMAGE_REF.search(joined):
            found.append(f"{path.relative_to(root)}: sidecar image has no version tag")
            count += 1
            continue
        if re.search(OPA_IMAGE_NAME + r":[^\"'\s]*\$", joined) or re.search(
            OPA_IMAGE_NAME + r":[\"']\s*\+\s*[A-Za-z_]", joined
        ):
            found.append(f"{path.relative_to(root)}: OPA image pin is not a constant string")
            count += 1
            continue
        if not IMAGE_REF.search(joined):
            continue
        piece, n = _image_findings_in_text(path.relative_to(root), joined, pin)
        found.extend(piece)
        count += n
    return found, count


def check(root: pathlib.Path) -> tuple[list[str], int]:
    _SCAN_CACHE.clear()
    pin = load_pin(root)
    findings: list[str] = []
    workflows = 0
    workflow_dir = root / WORKFLOWS
    if not workflow_dir.is_dir():
        return [f"{WORKFLOWS} is missing"], 0
    for path in sorted(workflow_dir.rglob("*")):
        if path.suffix not in {".yml", ".yaml"} or not path.is_file():
            continue
        text = path.read_text()
        hits = workflow_findings(path, pin)
        if _installs_opa(text):
            workflows += 1
            findings.extend(hits)
        findings.extend(workflow_image_findings(path, pin))
    action_dir = root / ACTIONS
    referenced: set[pathlib.Path] = set()
    if action_dir.is_dir():
        for path in sorted(action_dir.rglob("*")):
            if path.name not in {"action.yml", "action.yaml"} or not path.is_file():
                continue
            text = path.read_text()
            hits = workflow_findings(path, pin)
            if _installs_opa(text):
                workflows += 1
                findings.extend(hits)
            findings.extend(workflow_image_findings(path, pin))
            for ref in SCRIPT_REF.findall(text):
                referenced.add(root / ref)
        for path in sorted(action_dir.rglob("*")):
            if not path.is_file() or path.name in {"action.yml", "action.yaml"}:
                continue
            text = _read_scan_text(path)
            if text is None or not _installs_opa(text):
                continue
            workflows += 1
            findings.extend(workflow_findings(path, pin))
            findings.extend(workflow_image_findings(path, pin))
    for path in sorted(workflow_dir.rglob("*")):
        if path.suffix not in {".yml", ".yaml"} or not path.is_file():
            continue
        for ref in SCRIPT_REF.findall(path.read_text(errors="replace")):
            referenced.add(root / ref)
    # An installer under openbank-infra/scripts or a service tools/ directory is
    # still a copy. Walking only .github/scripts and repo scripts/ left those green.
    script_paths = set(referenced)
    for path in sorted(_iter_files(root)):
        if not path.is_file() or path.name == "check-opa-version-parity.py":
            continue
        # Workflows and actions are already counted above. Counting them again
        # doubles the subject total on a matching tree.
        if (root / WORKFLOWS) in path.parents or (root / ACTIONS) in path.parents:
            continue
        install_suffix = (
            path.suffix.lower() in INSTALL_SUFFIXES
            or path.suffix == ""
            or path.name in {"Makefile", "makefile", "GNUmakefile"}
            or _container_build_file(path)
        )
        if not install_suffix:
            continue
        script_paths.add(path)
    for path in sorted(script_paths):
        if not path.is_file():
            continue
        text = _read_scan_text(path)
        if text is None:
            continue
        scan = _live_checker_text(path, text)
        if not _mentions_opa(scan) or not _installs_opa(scan):
            continue
        workflows += 1
        findings.extend(workflow_findings(path, pin, scan))
    images, image_count = image_findings(root, pin)
    findings.extend(images)
    deploy_findings, deploy_count = deploy_image_findings(root, pin)
    findings.extend(deploy_findings)
    image_count += deploy_count
    kotlin_findings, kotlin_count = kotlin_image_findings(root, pin)
    findings.extend(kotlin_findings)
    image_count += kotlin_count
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
        "untagged sidecar fails",
        lambda root: (root / "openbank-infra/service.yaml").write_text(
            "image: docker.io/openpolicyagent/opa\n"
        ),
        lambda findings, subjects: any("no version tag" in item for item in findings),
    )
    run_case(
        "latest download url fails",
        lambda root: (root / ".github/workflows/extra-opa.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: curl https://openpolicyagent.org/downloads/latest/opa_linux_amd64\n"
        ),
        lambda findings, subjects: any("extra-opa.yml" in item for item in findings),
    )
    run_case(
        "workflow sidecar image fails",
        lambda root: (root / ".github/workflows/extra-opa.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: docker run --rm openpolicyagent/opa:1.21.1 version\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "script download mismatch fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa.py").write_text(
                "url = 'https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64'\n"
            ),
        ),
        lambda findings, subjects: any("install-opa.py" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "helm tag mismatch fails",
        lambda root: (root / "openbank-infra/values.yaml").write_text(
            "repository: docker.io/openpolicyagent/opa\ntag: \"1.21.1\"\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "helm digest mismatch fails",
        lambda root: (root / "openbank-infra/values.yaml").write_text(
            "repository: docker.io/openpolicyagent/opa\ntag: \"1.23.3\"\ndigest: sha256:"
            + ("b" * 64)
            + "\n"
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
    )
    run_case(
        "unreferenced check script mismatch fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/check-install-opa.py").write_text(
                "url = 'https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64'\n"
            ),
        ),
        lambda findings, subjects: any("check-install-opa.py" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "action helper download mismatch fails",
        lambda root: (
            (root / ".github/actions/opa").mkdir(parents=True, exist_ok=True),
            (root / ".github/actions/opa/action.yml").write_text(
                "runs:\n  using: composite\n  steps:\n    - run: bash setup-opa.sh\n"
            ),
            (root / ".github/actions/opa/setup-opa.sh").write_text(
                "curl https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "service deploy pin mismatch fails",
        lambda root: (
            (root / "openbank-transaction-service/deploy").mkdir(parents=True, exist_ok=True),
            (root / "openbank-transaction-service/deploy/render-retained-worker.py").write_text(
                'OPA_IMAGE = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("render-retained-worker.py" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "latest download beside a pinned version fails",
        lambda root: (root / ".github/workflows/opa-policy.yml").write_text(
            (root / ".github/workflows/opa-policy.yml").read_text()
            + "\n# https://github.com/open-policy-agent/opa/releases/latest/download/opa_linux_amd64\n"
        ),
        lambda findings, subjects: any("latest" in item for item in findings),
    )
    run_case(
        "gh release download version after flags fails",
        lambda root: (root / ".github/workflows/extra.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: |\n"
            '          OPA_VERSION="1.23.3"\n'
            '          SUFFIX="linux_amd64"; OPA_SHA256="' + ("4" * 64) + '"\n'
            "          gh release download --repo open-policy-agent/opa v1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "unversioned gh release download fails",
        lambda root: (root / ".github/workflows/extra.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: |\n"
            '          OPA_VERSION="1.23.3"\n'
            '          SUFFIX="linux_amd64"; OPA_SHA256="' + ("4" * 64) + '"\n'
            "          gh release download --repo open-policy-agent/opa\n"
        ),
        lambda findings, subjects: any("no OPA version" in item for item in findings),
    )
    run_case(
        "ghcr opa image mismatch fails",
        lambda root: (root / "openbank-infra/ghcr.yaml").write_text(
            "image: ghcr.io/open-policy-agent/opa:1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "kustomize digest mismatch fails",
        lambda root: (root / "openbank-infra/kustomization.yaml").write_text(
            "images:\n  - name: docker.io/openpolicyagent/opa\n    newTag: 1.23.3\n    digest: sha256:"
            + ("b" * 64)
            + "\n"
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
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
    run_case(
        "single-quoted deploy digest split fails",
        lambda root: (
            (root / "openbank-transaction-service/deploy").mkdir(parents=True, exist_ok=True),
            (root / "openbank-transaction-service/deploy/render-retained-worker.py").write_text(
                "OPA_IMAGE = (\n"
                "    'docker.io/openpolicyagent/opa:1.23.3@sha256:'\n"
                "    '" + ("b" * 64) + "'\n"
                ")\n"
            ),
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
    )
    run_case(
        "comment between deploy digest literals fails",
        lambda root: (
            (root / "openbank-transaction-service/deploy").mkdir(parents=True, exist_ok=True),
            (root / "openbank-transaction-service/deploy/render-retained-worker.py").write_text(
                "OPA_IMAGE = (\n"
                '    "docker.io/openpolicyagent/opa:1.23.3@sha256:"\n'
                "    # split\n"
                '    "' + ("b" * 64) + '"\n'
                ")\n"
            ),
        ),
        lambda findings, subjects: any("digest" in item for item in findings),
    )
    run_case(
        "concatenated deploy version fails",
        lambda root: (
            (root / "openbank-transaction-service/deploy").mkdir(parents=True, exist_ok=True),
            (root / "openbank-transaction-service/deploy/render-retained-worker.py").write_text(
                'OPA_IMAGE = "docker.io/openpolicyagent/opa:" + "1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "multiline unversioned gh download beside a pin fails",
        lambda root: (root / ".github/workflows/merge-train.yml").write_text(
            (root / ".github/workflows/merge-train.yml").read_text()
            + "\n          gh release download \\\n            --repo open-policy-agent/opa \\\n            --pattern 'opa_linux_amd64'\n"
            if (root / ".github/workflows/merge-train.yml").exists()
            else
            "jobs:\n  verify:\n    steps:\n      - run: |\n"
            '          OPA_VERSION="1.23.3"\n'
            '          SUFFIX="linux_amd64"; OPA_SHA256="' + ("4" * 64) + '"\n'
            "          gh release download v1.23.3 --repo open-policy-agent/opa\n"
            "          gh release download \\\n            --repo open-policy-agent/opa\n"
        ),
        lambda findings, subjects: any("no OPA version" in item for item in findings),
    )
    run_case(
        "gh repo equals form without a version fails",
        lambda root: (root / ".github/workflows/extra-eq.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: gh release download --repo=open-policy-agent/opa --pattern 'opa_linux_amd64'\n"
        ),
        lambda findings, subjects: any("no OPA version" in item or "no version" in item for item in findings),
    )
    run_case(
        "gh repo equals form with the wrong version fails",
        lambda root: (root / ".github/workflows/extra-eq.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: gh release download --repo=open-policy-agent/opa v1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "untagged ghcr opa image fails",
        lambda root: (root / "openbank-infra/ghcr-untagged.yaml").write_text(
            "image: ghcr.io/open-policy-agent/opa\n"
        ),
        lambda findings, subjects: any("no version tag" in item for item in findings),
    )
    run_case(
        "ghcr helm tag mismatch fails",
        lambda root: (root / "openbank-infra/values-ghcr.yaml").write_text(
            'repository: ghcr.io/open-policy-agent/opa\ntag: "1.21.1"\n'
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "ghcr kustomize tag mismatch fails",
        lambda root: (root / "openbank-infra/kustomization-ghcr.yaml").write_text(
            'images:\n  - name: ghcr.io/open-policy-agent/opa\n    newTag: "1.21.1"\n'
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "deploy test image drift fails",
        lambda root: (
            (root / "openbank-transaction-service/deploy").mkdir(parents=True, exist_ok=True),
            (root / "openbank-transaction-service/deploy/test_retained_worker.py").write_text(
                'IMAGE = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("test_retained_worker.py" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "attached gh -R drift fails",
        lambda root: (root / ".github/workflows/extra-r.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: gh release download -R=open-policy-agent/opa v1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "yaml GH_REPO drift fails",
        lambda root: (root / ".github/workflows/extra-env.yml").write_text(
            "jobs:\n  verify:\n    env:\n      GH_REPO: open-policy-agent/opa\n    steps:\n      - run: gh release download v1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "gh repo beside a pinned download fails",
        lambda root: (root / ".github/workflows/opa-policy.yml").write_text(
            (root / ".github/workflows/opa-policy.yml").read_text()
            + "\n      - run: gh release download v1.23.3 --repo open-policy-agent/opa\n"
            + "      - env:\n          GH_REPO: open-policy-agent/opa\n        run: gh release download --pattern opa_linux_amd64\n"
        ),
        lambda findings, subjects: any("names no OPA version" in item for item in findings),
    )
    run_case(
        "split download url drift fails",
        lambda root: (root / ".github/workflows/opa-policy.yml").write_text(
            (root / ".github/workflows/opa-policy.yml").read_text().replace(
                "downloads/v1.23.3/",
                "downloads/\\\n          v1.21.1/",
            )
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "split url without a checksum token fails",
        lambda root: (root / ".github/workflows/pension.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: |\n"
            "          curl https://openpolicyagent.org/downloads/\\\n"
            "          v1.21.1/opa_linux_amd64\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "bash quote concat download drift fails",
        lambda root: (root / ".github/workflows/opa-policy.yml").write_text(
            (root / ".github/workflows/opa-policy.yml").read_text().replace(
                "downloads/v1.23.3/",
                'downloads/""v1.21.1/',
            )
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "python adjacent download drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/collect-test-run-evidence.py").write_text(
                'OPA_URL = "https://openpolicyagent.org/downloads/" "v1.21.1/opa_linux_amd64"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "repo scripts image drift fails",
        lambda root: (
            (root / "scripts").mkdir(parents=True, exist_ok=True),
            (root / "scripts/push-test-results.py").write_text(
                'image = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "nested script image drift fails",
        lambda root: (
            (root / ".github/scripts/tests").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/tests/test_codeql_scope_classifier.py").write_text(
                'image = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "script image drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/test_service_application_readiness.py").write_text(
                'image = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "https repo drift fails",
        lambda root: (root / ".github/workflows/extra-https.yml").write_text(
            "jobs:\n  verify:\n    steps:\n      - run: gh release download --repo=https://github.com/open-policy-agent/opa v1.21.1\n"
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "compose outside infra drift fails",
        lambda root: (
            (root / "openbank-api-gateway").mkdir(parents=True, exist_ok=True),
            (root / "openbank-api-gateway/docker-compose.yml").write_text(
                "services:\n  opa:\n    image: openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "kotlin test image drift fails",
        lambda root: (
            (root / "openbank-libs-runtime/src/test/kotlin").mkdir(parents=True, exist_ok=True),
            (root / "openbank-libs-runtime/src/test/kotlin/OpaIT.kt").write_text(
                'const val IMAGE = "openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("OpaIT.kt" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "checker live image drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/check-otel-exporter-endpoint.py").write_text(
                "def self_test():\n    return 0\n"
                'OPA_IMAGE = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "shell checker live image drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/check-adr-registry.sh").write_text(
                'if [ "${1:-}" = "--self-test" ]; then\n  exit 0\nfi\n'
                "OPA_IMAGE=docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "gradle download drift fails",
        lambda root: (
            (root / "openbank-ledger-service").mkdir(parents=True, exist_ok=True),
            (root / "openbank-ledger-service/build.gradle.kts").write_text(
                'val opa = "https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64"\n'
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "xml image drift fails",
        lambda root: (
            (root / "openbank-ledger-service/src/test/resources").mkdir(parents=True, exist_ok=True),
            (root / "openbank-ledger-service/src/test/resources/opa-image.xml").write_text(
                "<image>docker.io/openpolicyagent/opa:1.21.1</image>\n"
            ),
        ),
        lambda findings, subjects: any("1.21.1" in item for item in findings),
    )
    run_case(
        "port out kotlin image drift fails",
        lambda root: (
            (root / "openbank-account-service/src/main/kotlin/com/openbank/account/port/out").mkdir(
                parents=True, exist_ok=True
            ),
            (
                root
                / "openbank-account-service/src/main/kotlin/com/openbank/account/port/out/AccountPorts.kt"
            ).write_text('const val IMAGE = "openpolicyagent/opa:1.21.1"\n'),
        ),
        lambda findings, subjects: any("AccountPorts.kt" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "kotlin download drift fails",
        lambda root: (
            (root / "openbank-ledger-service/src/test/kotlin").mkdir(parents=True, exist_ok=True),
            (root / "openbank-ledger-service/src/test/kotlin/OpaDownload.kt").write_text(
                'const val URL = "https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64"\n'
            ),
        ),
        lambda findings, subjects: any("OpaDownload.kt" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "java download drift fails",
        lambda root: (
            (root / "openbank-ledger-service/src/test/java").mkdir(parents=True, exist_ok=True),
            (root / "openbank-ledger-service/src/test/java/OpaDownload.java").write_text(
                'class OpaDownload { static final String URL = "https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64"; }\n'
            ),
        ),
        lambda findings, subjects: any("OpaDownload.java" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "checker triple-quoted live pin fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/check-live-pin.py").write_text(
                "def self_test():\n    return 0\n"
                'OPA_IMAGE = """docker.io/openpolicyagent/opa:1.21.1"""\n'
            ),
        ),
        lambda findings, subjects: any("check-live-pin.py" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "checker self-test fixture pin passes",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/check-fixture-pin.py").write_text(
                'SAMPLE = """docker.io/openpolicyagent/opa:1.0.0"""\n'
                "def self_test():\n    return SAMPLE\n"
            ),
        ),
        lambda findings, subjects: findings == [] and subjects == 2,
    )
    run_case(
        "gitops out image drift fails",
        lambda root: (
            (root / "openbank-infra/gitops/out").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/gitops/out/opa.yaml").write_text(
                "image: docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("opa.yaml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "script out download drift fails",
        lambda root: (
            (root / ".github/scripts/out").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/out/install-opa.sh").write_text(
                "curl https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("install-opa.sh" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "typescript image drift fails",
        lambda root: (
            (root / "openbank-admin-ui/src").mkdir(parents=True, exist_ok=True),
            (root / "openbank-admin-ui/src/opaPin.ts").write_text(
                'export const image = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("opaPin.ts" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "script json download drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa.json").write_text(
                '{"url":"https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64"}\n'
            ),
        ),
        lambda findings, subjects: any("install-opa.json" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "properties image drift fails",
        lambda root: (
            (root / "openbank-account-service/src/test/resources").mkdir(parents=True, exist_ok=True),
            (root / "openbank-account-service/src/test/resources/opa.properties").write_text(
                "opa.image=docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("opa.properties" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "unreferenced mjs download drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa.mjs").write_text(
                'const url = "https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64";\n'
            ),
        ),
        lambda findings, subjects: any("install-opa.mjs" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "terraform download drift fails",
        lambda root: (
            (root / "openbank-infra").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/opa-install.tf").write_text(
                'provisioner "local-exec" { command = "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64" }\n'
            ),
        ),
        lambda findings, subjects: any("opa-install.tf" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "terraform template download drift fails",
        lambda root: (
            (root / "openbank-infra/aws/modules/runner").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/aws/modules/runner/user-data.sh.tftpl").write_text(
                "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("user-data.sh.tftpl" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "hcl download drift fails",
        lambda root: (
            (root / "openbank-infra/aws/envs/sandbox-openbao/policies").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/aws/envs/sandbox-openbao/policies/opa.hcl").write_text(
                "curl -L https://openpolicyagent.org/downloads/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("opa.hcl" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "gitops template download drift fails",
        lambda root: (
            (root / "openbank-infra/gitops/dr-restore-templates").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/gitops/dr-restore-templates/restore.yaml.tmpl").write_text(
                "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("restore.yaml.tmpl" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "helm template image drift fails",
        lambda root: (
            (root / "openbank-product-catalog/helm/product-catalog/templates").mkdir(parents=True, exist_ok=True),
            (root / "openbank-product-catalog/helm/product-catalog/templates/opa.tpl").write_text(
                "image: docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("opa.tpl" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "go install drift fails",
        lambda root: (
            (root / ".github/workflows").mkdir(parents=True, exist_ok=True),
            (root / ".github/workflows/go-install-opa.yml").write_text(
                "name: go-install\non: workflow_dispatch\njobs:\n  x:\n    runs-on: ubuntu-latest\n"
                "    steps:\n      - run: go install github.com/open-policy-agent/opa@v1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("go-install-opa.yml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "flagged go install drift fails",
        lambda root: (
            (root / ".github/workflows").mkdir(parents=True, exist_ok=True),
            (root / ".github/workflows/go-install-opa-flag.yml").write_text(
                "name: go-install\non: workflow_dispatch\njobs:\n  x:\n    runs-on: ubuntu-latest\n"
                "    steps:\n      - run: go install -v github.com/open-policy-agent/opa@v1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("go-install-opa-flag.yml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "go install module path drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa.sh").write_text(
                "go install github.com/open-policy-agent/opa/v1@v1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("install-opa.sh" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "quoted go install drift fails",
        lambda root: (
            (root / ".github/workflows").mkdir(parents=True, exist_ok=True),
            (root / ".github/workflows/go-install-opa-quoted.yml").write_text(
                "name: go-install\non: workflow_dispatch\njobs:\n  x:\n    runs-on: ubuntu-latest\n"
                "    steps:\n      - run: go install \"github.com/open-policy-agent/opa@v1.21.1\"\n"
            ),
        ),
        lambda findings, subjects: any("go-install-opa-quoted.yml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "go install -C drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa-c.sh").write_text(
                "go install -C . github.com/open-policy-agent/opa@v1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("install-opa-c.sh" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "go -C install drift fails",
        lambda root: (
            (root / ".github/scripts").mkdir(parents=True, exist_ok=True),
            (root / ".github/scripts/install-opa-global-c.sh").write_text(
                "go -C . install github.com/open-policy-agent/opa@v1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("install-opa-global-c.sh" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "toml download drift fails",
        lambda root: (
            (root / "openbank-libs/gradle").mkdir(parents=True, exist_ok=True),
            (root / "openbank-libs/gradle/opa.versions.toml").write_text(
                'opa_url = "https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64"\n'
            ),
        ),
        lambda findings, subjects: any("opa.versions.toml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "go download drift fails",
        lambda root: (
            (root / "openbank-infra/tests/canary").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/tests/canary/install-opa.go").write_text(
                'package main\nconst url = "https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64"\n'
            ),
        ),
        lambda findings, subjects: any("install-opa.go" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "gotmpl download drift fails",
        lambda root: (
            (root / "openbank-infra").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/user-data.sh.gotmpl").write_text(
                "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("user-data.sh.gotmpl" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "jinja download drift fails",
        lambda root: (
            (root / "openbank-infra").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/user-data.sh.j2").write_text(
                "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("user-data.sh.j2" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "env example download drift fails",
        lambda root: (
            (root / "openbank-infra").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/install.env.example").write_text(
                "curl -L https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("install.env.example" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "service toml image drift fails",
        lambda root: (
            (root / "openbank-product-catalog").mkdir(parents=True, exist_ok=True),
            (root / "openbank-product-catalog/opa.toml").write_text(
                'image = "docker.io/openpolicyagent/opa:1.21.1"\n'
            ),
        ),
        lambda findings, subjects: any("opa.toml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "dockerfile native download drift fails",
        lambda root: (
            (root / "openbank-product-catalog").mkdir(parents=True, exist_ok=True),
            (root / "openbank-product-catalog/Dockerfile.native").write_text(
                "FROM eclipse-temurin:25\n"
                "RUN curl -L -o /tmp/opa https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any("Dockerfile.native" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "named dockerfile download drift fails",
        lambda root: (
            (root / "openbank-infra/docker/services").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/docker/services/standalone-service.Dockerfile").write_text(
                "FROM eclipse-temurin:25\n"
                "RUN curl -L -o /tmp/opa https://github.com/open-policy-agent/opa/releases/download/v1.21.1/opa_linux_amd64\n"
            ),
        ),
        lambda findings, subjects: any(
            "standalone-service.Dockerfile" in item and "1.21.1" in item for item in findings
        ),
    )
    run_case(
        "gitops build image drift fails",
        lambda root: (
            (root / "openbank-infra/gitops/build").mkdir(parents=True, exist_ok=True),
            (root / "openbank-infra/gitops/build/opa-pin.yaml").write_text(
                "image: docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: any("opa-pin.yaml" in item and "1.21.1" in item for item in findings),
    )
    run_case(
        "intellij out beside src is skipped",
        lambda root: (
            (root / "openbank-account-service/src").mkdir(parents=True, exist_ok=True),
            (root / "openbank-account-service/out").mkdir(parents=True, exist_ok=True),
            (root / "openbank-account-service/out/opa.yaml").write_text(
                "image: docker.io/openpolicyagent/opa:1.21.1\n"
            ),
        ),
        lambda findings, subjects: findings == [] and subjects == 2,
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
        "digest, latest, digest-only, json, yaml workflow, checksum, action, kustomize, "
        "untagged, latest url, workflow image, script, helm, kustomize digest."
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
