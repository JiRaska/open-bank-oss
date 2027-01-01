#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Fail when a Kotlin test names a container image that hosted prewarm cannot pin."""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INVENTORY = ROOT / ".github/testcontainers-public-images.tsv"
PREWARM = ROOT / ".github/scripts/service-ci-steps/prewarm-public-images.sh"
CONTAINER = (
    r"(?:(?<![A-Za-z0-9_])[A-Z][A-Za-z0-9]*Container|(?<![A-Za-z])container)"
)
DEFAULT_CONTAINER = r"(?<![A-Za-z0-9_])[A-Z][A-Za-z0-9]*Container"
IMAGE_RE = re.compile(
    r"""(?:DockerImageName\.parse|DockerImageName|setDockerImageName|""" + CONTAINER + r""")"""
    r"""\s*(?:<[^>]*>)?\s*\(\s*(?:dockerImageName\s*=\s*)?(?:\"\"\"([^\"]+)\"\"\"|"([^"]+)")|"""
    r"""const val \w*IMAGE\w*\s*=\s*"([^"]+)"|"""
    r"""(?:const val \w*IMAGE\w*\s*=\s*"([^"]+)"\s*\+\s*"([^"]+)")"""
)
FALLBACK_IMAGE_RE = re.compile(
    r"""(?:""" + CONTAINER + r"""|DockerImageName\.parse|DockerImageName)\([\s\S]*?(?:\?:\s*|System\.getenv\(\s*"[^"]+"\s*,\s*|System\.getProperty\(\s*(?:key\s*=\s*)?"[^"]+"\s*,\s*(?:defaultValue\s*=\s*)?|\.getProperty\(\s*(?:key\s*=\s*)?"[^"]+"\s*,\s*(?:defaultValue\s*=\s*)?)"([^"]+)"\s*\)"""
)
TYPEALIAS_RE = re.compile(
    r"typealias\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:[A-Za-z0-9_.]+\.)?" + CONTAINER
)
IMPORT_ALIAS_RE = re.compile(
    r"import\s+(?:[A-Za-z0-9_.]+\.)?" + CONTAINER + r"\s+as\s+([A-Za-z_][A-Za-z0-9_]*)"
)


def _container_names(text: str) -> list[str]:
    aliases = [*TYPEALIAS_RE.findall(text), *IMPORT_ALIAS_RE.findall(text)]
    return [CONTAINER, *(re.escape(name) for name in aliases)]
IMAGE_LOOKING_RE = re.compile(r'"(/?[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*:[^"]+)"')
IMAGE_LITERAL_RE = re.compile(r'"([A-Za-z0-9.-]+(?:/[A-Za-z0-9._-]+)+:[^"]+)"')
KEYCLOAK_DOCKERFILE_READ = 'System.getProperty("openbank.test.keycloak-dockerfile")'
LOCAL_UPSTREAM_RE = re.compile(
    r"""fun\s+upstreamImage\s*\([^)]*\)\s*(?::\s*String)?\s*(?:=\s*|\{[\s\S]{0,240}?return\s+)"([^"]+)"\s*"""
)
PARSE_ARG_RE = re.compile(r"DockerImageName\.parse\(\s*([^)]+?)\s*\)", re.S)
IDENT_ARG_RE = re.compile(
    CONTAINER + r"""\s*(?:<[^>]*>)?\s*\(\s*(?:dockerImageName\s*=\s*)?([A-Za-z_][A-Za-z0-9_.]*)\s*\)"""
)
CALL_ARG_RE = re.compile(
    CONTAINER + r"""\s*(?:<[^>]*>)?\s*\(\s*(?:dockerImageName\s*=\s*)?([A-Za-z_][A-Za-z0-9_.]*\s*\(\s*\))\s*\)"""
)
DEFAULT_CONTAINER_RE = re.compile(DEFAULT_CONTAINER + r"""\s*(?:<[^>]*>)?\s*\(\s*\)""")
REASSIGN_RE = re.compile(
    r"""(?:^|[\n{;])\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*"([^"]+)"""
)
# Visibility modifiers are part of the real test sources (`private val image = ...`).
ASSIGN_RE = re.compile(
    r"""(?:(?:private|internal|protected|public)\s+)?(?:const\s+)?(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=\n]+)?=\s*"([^"]+)"""
)
DOCKER_ASSIGN_RE = re.compile(
    r"""(?:(?:private|internal|protected|public)\s+)?(?:const\s+)?(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=\n]+)?=\s*"""
    r"""(?:org\.testcontainers\.utility\.)?DockerImageName\.parse\("([^"]+)"\)"""
)
CONST_RE = re.compile(r"const val ([A-Za-z_][A-Za-z0-9_]*)\s*=")
DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")
KEYCLOAK_DOCKERFILE = Path("openbank-infra/docker/keycloak/Dockerfile")
OPA_DEPLOYMENTS = {
    "openbank-sca-service": Path("openbank-infra/gitops/components/sca/sca-service.yaml"),
    "openbank-settlement-service": Path("openbank-infra/gitops/components/payments/payments-services.yaml"),
    "openbank-legal-process-service": Path(
        "openbank-infra/gitops/components/legal-process/legal-process-service.yaml"
    ),
    "openbank-pension-fund-service": Path(
        "openbank-infra/gitops/components/pension-fund/pension-fund-service.yaml"
    ),
}
RYUK = "testcontainers/ryuk:0.14.0"
# Registries the hosted prewarm may pull from. quay.io is not one of them: it can serve a
# layer from a host the hosted egress policy does not list. A canonical quay.io name is
# still fine, it is pulled from a mirror by the same digest.
PULL_SOURCES = ("public.ecr.aws/", "mirror.gcr.io/", "docker.io/", "ghcr.io/")


def load_inventory(path: Path) -> dict[str, str]:
    images: dict[str, str] = {}
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("canonical\t"):
            continue
        parts = line.split("\t")
        if len(parts) != 5:
            raise SystemExit(f"inventory row must have 5 columns: {raw}")
        canonical, aliases, _mirror, _upstream, digest = parts
        if not DIGEST_RE.fullmatch(digest):
            raise SystemExit(f"inventory digest is not sha256 hex: {canonical}")
        for name in [canonical, *aliases.split(",")]:
            if name:
                images[name] = digest
                images[f"{name}@sha256:{digest}"] = digest
    return images


def inventory_canonicals(path: Path) -> set[str]:
    names: set[str] = set()
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("canonical\t"):
            continue
        names.add(line.split("\t", 1)[0])
    return names


SKIP_DIRS = {".git", ".gradle", "build", "node_modules", "dist", "__pycache__", ".idea", "out"}


def kotlin_files(root: Path) -> list[Path]:
    files: list[Path] = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [name for name in dirnames if name not in SKIP_DIRS]
        for name in filenames:
            if not name.endswith(".kt"):
                continue
            path = Path(dirpath) / name
            text = path.as_posix()
            if "/src/test/" in text or "/src/testFixtures/" in text or "/openbank-libs-testing/src/main/" in text:
                files.append(path)
    return files


def _assigns(text: str) -> list[tuple[str, str]]:
    return (
        list(ASSIGN_RE.findall(text))
        + list(DOCKER_ASSIGN_RE.findall(text))
        + list(REASSIGN_RE.findall(text))
    )


def _scans_containers(text: str) -> bool:
    # Image constants live in helper files that never name a container. Those
    # files still feed the assignment map. The constructor scans only need a
    # file that can start or parse an image.
    return (
        "Container" in text
        or "DockerImageName" in text
        or "IMAGE" in text
        or "container(" in text
    )


def keycloak_image(root: Path) -> str | None:
    path = root / KEYCLOAK_DOCKERFILE
    if not path.is_file():
        return None
    source = path.read_text()
    version = next(
        line.split("=", 1)[1].strip()
        for line in source.splitlines()
        if line.startswith("ARG KEYCLOAK_VERSION=")
    )
    image = next(
        line.split()[1]
        for line in source.splitlines()
        if line.startswith("FROM quay.io/keycloak/keycloak:")
    )
    return image.replace("${KEYCLOAK_VERSION}", version)


def opa_image(path: Path) -> str | None:
    if not path.is_file():
        return None
    for line in path.read_text().splitlines():
        if "image:" in line and "openpolicyagent/opa" in line:
            return line.split("image:", 1)[1].strip().strip("'\"")
    return None


def referenced_images(root: Path) -> dict[str, list[str]]:
    found: dict[str, list[str]] = {}
    texts: list[tuple[Path, str, list[tuple[str, str]]]] = []
    assigned: dict[str, set[str]] = {}
    by_name: dict[str, list[list[tuple[str, str]]]] = {}
    for path in kotlin_files(root):
        text = path.read_text(errors="ignore")
        # Join the split temporal digest literal before matching.
        text = re.sub(r'"\s*\+\s*"', "", text)
        # A triple-quoted image or fallback is the same string once the quotes are ordinary.
        text = re.sub(r'"""([^"]*)"""', r'"\1"', text)
        pairs = _assigns(text)
        texts.append((path, text, pairs))
        by_name.setdefault(path.name, []).append(
            list(ASSIGN_RE.findall(text)) + list(DOCKER_ASSIGN_RE.findall(text))
        )
        for name, image in pairs:
            assigned.setdefault(name, set()).add(image)
    for path, text, pairs in texts:
        if not _scans_containers(text):
            continue
        rel = str(path.relative_to(root))
        local_values: dict[str, set[str]] = {}
        for name, image in pairs:
            local_values.setdefault(name, set()).add(image)
        local = {name: next(iter(images)) for name, images in local_values.items() if len(images) == 1}
        for match in list(IMAGE_RE.finditer(text)) + list(FALLBACK_IMAGE_RE.finditer(text)):
            image = next(group for group in match.groups() if group)
            # Testcontainers treats a tagless name as :latest. That pull is not pinned.
            found.setdefault(image, []).append(rel)
        for image in _constructed_image_literals(text):
            found.setdefault(image, []).append(rel)
        for image in _resolved_constructor_images(text, local, assigned):
            found.setdefault(image, []).append(rel)
        for image in _joined_list_images(text, local, assigned):
            found.setdefault(image, []).append(rel)
        for match in PROP_IMAGE_RE.finditer(text):
            arg = match.group(1).strip().rstrip(",")
            if arg.startswith('"') and arg.endswith('"'):
                found.setdefault(arg[1:-1], []).append(rel)
                continue
            ident = arg.split(".")[-1]
            if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_.]*", arg):
                found.setdefault(f"unresolved:{arg}", []).append(rel)
                continue
            resolved = _resolve_ident(ident, local, assigned)
            if resolved is None:
                found.setdefault(f"unresolved:{arg}", []).append(rel)
            else:
                found.setdefault(resolved, []).append(rel)
        for arg in _unresolved_constructor_args(text, local, assigned):
            found.setdefault(f"unresolved:{arg}", []).append(rel)
        for _call, arg in _constructor_args(text):
            for image in _dynamic_branch_images(arg, local, assigned, text):
                found.setdefault(image, []).append(rel)
        for match in WITH_IMAGE_IDENT_RE.finditer(text):
            arg = match.group(1).strip()
            if arg.startswith('"'):
                continue
            ident = arg.split(".")[-1]
            # A setter argument that is not a plain identifier still starts an image.
            if not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_.]*", arg):
                found.setdefault(f"unresolved:{arg}", []).append(rel)
                continue
            resolved = _resolve_ident(ident, local, assigned)
            if resolved is None:
                found.setdefault(f"unresolved:{arg}", []).append(rel)
            else:
                found.setdefault(resolved, []).append(rel)
        for match in DEFAULT_CONTAINER_RE.finditer(text):
            found.setdefault(f"unresolved:{match.group(0).strip()}", []).append(rel)
        alias_names = [*TYPEALIAS_RE.findall(text), *IMPORT_ALIAS_RE.findall(text)]
        alias_arg_matches = []
        if alias_names:
            alias_pat = "|".join(re.escape(name) for name in alias_names)
            for match in re.finditer(r"(?:" + alias_pat + r")\s*(?:<[^>]*>)?\s*\(\s*\)", text):
                found.setdefault(f"unresolved:{match.group(0).strip()}", []).append(rel)
            alias_arg_matches = list(
                re.finditer(
                    r"(?:" + alias_pat + r")\s*(?:<[^>]*>)?\s*\(\s*([^)]+?)\s*\)",
                    text,
                )
            )
        for match in list(PARSE_ARG_RE.finditer(text)) + list(IDENT_ARG_RE.finditer(text)) + list(CALL_ARG_RE.finditer(text)) + alias_arg_matches:
            arg = match.group(1).strip()
            if arg.startswith('"'):
                continue
            resolved = None
            ident = arg.split(".")[-1]
            if arg == "image" and (
                "fun container(image: String)" in text or "constructor(image: String)" in text
            ):
                # Call sites are scanned separately, including string literals.
                continue
            if ident in local:
                resolved = local[ident]
            elif "." in arg:
                owner = arg.split(".")[-2]
                owners = [
                    image
                    for other_pairs in by_name.get(f"{owner}.kt", [])
                    for name, image in other_pairs
                    if name == ident
                ]
                if len(set(owners)) == 1:
                    resolved = owners[0]
            elif ident in assigned and len(assigned[ident]) == 1:
                resolved = next(iter(assigned[ident]))
            elif arg.rstrip("(") in {"upstreamImage()", "upstreamImage"} or arg.startswith("upstreamImage"):
                resolved = _local_upstream_image(text, root)
            elif arg.rstrip("(") in {"imageFromDeployment()", "imageFromDeployment", "opaImage()", "opaImage"} or (
                arg == "image" and "OpaTestResource" in rel
            ):
                service = rel.split("/", 1)[0]
                deployment = OPA_DEPLOYMENTS.get(service)
                resolved = opa_image(root / deployment) if deployment else None
            if resolved is None:
                found.setdefault(f"unresolved:{arg}", []).append(rel)
            else:
                found.setdefault(resolved, []).append(rel)
    return found


def _constructed_image_literals(text: str) -> list[str]:
    # A constructor can hide the image behind a space, a concat, a builder, or an alias.
    names = _container_names(text)
    pattern = re.compile(r"(?:" + "|".join(names) + r")\s*(?:<[^>]*>)?\s*\(")
    images: list[str] = []
    for match in pattern.finditer(text):
        depth = 0
        end = None
        for index in range(match.end() - 1, len(text)):
            if text[index] == "(":
                depth += 1
            elif text[index] == ")":
                depth -= 1
                if depth == 0:
                    end = index
                    break
        span = text[match.end() : end if end is not None else len(text)]
        images.extend(IMAGE_LOOKING_RE.findall(span))
    return images


FALLBACK_IDENT_RE = re.compile(
    r"""(?:System\.getProperty|\.getProperty)\(\s*(?:key\s*=\s*)?"[^"]+"\s*,\s*(?:defaultValue\s*=\s*)?([A-Za-z_][A-Za-z0-9_]*)\s*\)"""
)
GETENV_IDENT_RE = re.compile(
    r"""System\.getenv\(\s*"[^"]+"\s*\)\s*\?:\s*([A-Za-z_][A-Za-z0-9_]*)"""
)
GETENV_MAP_IDENT_RE = re.compile(
    r"""System\.getenv\(\)\s*\[\s*"[^"]+"\s*\]\s*\?:\s*([A-Za-z_][A-Za-z0-9_]*)"""
)
GETPROPERTY_ELVIS_RE = re.compile(
    r"""(?:System\.getProperty|\.getProperty)\(\s*(?:key\s*=\s*)?"[^"]+"\s*\)\s*\?:\s*([A-Za-z_][A-Za-z0-9_]*)"""
)
GETORDEFAULT_IDENT_RE = re.compile(
    r"""getOrDefault\(\s*"[^"]+"\s*,\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)"""
)
PLUS_LITERAL_RE = re.compile(
    r"""\b([A-Za-z_][A-Za-z0-9_]*)\.plus\(\s*"([^"]*)"\s*\)"""
)
CHAR_CONCAT_RE = re.compile(
    r"""\b([A-Za-z_][A-Za-z0-9_]*)\s*\+\s*':'\s*\+\s*([A-Za-z_][A-Za-z0-9_]*)\b"""
)
JOIN_ANY_RE = re.compile(
    r"""(?:listOf|mutableListOf|arrayListOf|listOfNotNull|arrayOf)\(([^)]*)\)\s*\.\s*joinToString\(\s*(?:separator\s*=\s*)?(?:"([^"]*)"|([A-Za-z_][A-Za-z0-9_]*))(?:\s*,[^)]*)?\s*\)"""
)
LIST_ASSIGN_RE = re.compile(
    r"""(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:listOf|mutableListOf|arrayListOf|listOfNotNull|arrayOf)\(([^)]*)\)"""
)
JOIN_VAR_RE = re.compile(
    r"""\b([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*joinToString\(\s*(?:separator\s*=\s*)?(?:"([^"]*)"|([A-Za-z_][A-Za-z0-9_]*))(?:\s*,[^)]*)?\s*\)"""
)
PROP_IMAGE_RE = re.compile(
    r"""\bdockerImageName\s*=\s*("[^"]+"|[A-Za-z_][A-Za-z0-9_.]*|[^\n;]+)"""
)
CONCAT_IDENT_RE = re.compile(
    r"\b([A-Za-z_][A-Za-z0-9_]*)\s*\+\s*([A-Za-z_][A-Za-z0-9_]*)\b"
)
SPLIT_CONCAT_RE = re.compile(
    r"""\b([A-Za-z_][A-Za-z0-9_]*)\s*\+\s*"([^"]*)"\s*\+\s*([A-Za-z_][A-Za-z0-9_]*)\b"""
)
CONCAT_LITERAL_RE = re.compile(
    r"""\b([A-Za-z_][A-Za-z0-9_]*)\s*\+\s*"([^"]*)"(?!\s*\+)"""
)
JOIN_LIST_RE = re.compile(
    r"""listOf\(\s*"([^"]+)"\s*,\s*"([^"]+)"\s*\)\.joinToString\(\s*"([^"]*)"\s*\)"""
)
WITH_IMAGE_IDENT_RE = re.compile(
    r"""(?:\.|(?<![A-Za-z0-9_.]))(?:withDockerImageName|setDockerImageName)\(\s*(?:dockerImageName\s*=\s*)?([^)]+?)\s*\)"""
)
APPEND_RE = re.compile(r"""append\(\s*(?:"([^"]*)"|([A-Za-z_][A-Za-z0-9_]*))\s*\)""")


def _resolve_ident(name: str, local: dict[str, str], assigned: dict[str, set[str]]) -> str | None:
    if name in local:
        return local[name]
    values = assigned.get(name)
    if values and len(values) == 1:
        return next(iter(values))
    return None


def _resolved_constructor_images(
    text: str, local: dict[str, str], assigned: dict[str, set[str]]
) -> list[str]:
    # A fallback or concat hidden behind an identifier is still the image the test starts.
    # Lowercase `container (` also appears in comments. Only a Container type or a
    # typealias of one starts a Testcontainers image.
    names = [
        DEFAULT_CONTAINER,
        r"(?<![A-Za-z])container",
        r"setDockerImageName",
        *(re.escape(name) for name in TYPEALIAS_RE.findall(text)),
        *(re.escape(name) for name in IMPORT_ALIAS_RE.findall(text)),
    ]
    pattern = re.compile(r"(?:" + "|".join(names) + r")\s*(?:<[^>]*>)?\s*\(")
    images: list[str] = []
    for match in pattern.finditer(text):
        depth = 0
        end = None
        for index in range(match.end() - 1, len(text)):
            if text[index] == "(":
                depth += 1
            elif text[index] == ")":
                depth -= 1
                if depth == 0:
                    end = index
                    break
        span = text[match.end() : end if end is not None else len(text)]
        for ident in [
            *FALLBACK_IDENT_RE.findall(span),
            *GETENV_IDENT_RE.findall(span),
            *GETENV_MAP_IDENT_RE.findall(span),
            *GETPROPERTY_ELVIS_RE.findall(span),
            *GETORDEFAULT_IDENT_RE.findall(span),
        ]:
            resolved = _resolve_ident(ident, local, assigned)
            if resolved is None:
                images.append(f"unresolved:{ident}")
            elif IMAGE_LOOKING_RE.search(f'"{resolved}"') or ":" in resolved:
                images.append(resolved)
        for left, middle, right in SPLIT_CONCAT_RE.findall(span):
            left_value = _resolve_ident(left, local, assigned)
            right_value = _resolve_ident(right, local, assigned)
            if left_value is not None and right_value is not None:
                joined = left_value + middle + right_value
                if ":" in joined or "/" in joined:
                    images.append(joined)
            else:
                images.append(f"unresolved:{left}+{right}")
        for left, literal in CONCAT_LITERAL_RE.findall(span):
            left_value = _resolve_ident(left, local, assigned)
            if left_value is not None:
                joined = left_value + literal
                if ":" in joined or "/" in joined:
                    images.append(joined)
            else:
                images.append(f"unresolved:{left}+{literal}")
        for match in JOIN_LIST_RE.finditer(span):
            images.append(match.group(1) + match.group(3) + match.group(2))
        for raw_items, literal_sep, ident_sep in JOIN_ANY_RE.findall(span):
            separator = literal_sep
            if ident_sep:
                separator = _resolve_ident(ident_sep, local, assigned)
            parts: list[str] = []
            unresolved = separator is None
            for item in [part.strip() for part in raw_items.split(",") if part.strip()]:
                if item.startswith('"') and item.endswith('"'):
                    parts.append(item[1:-1])
                    continue
                resolved = _resolve_ident(item.split(".")[-1], local, assigned)
                if resolved is None:
                    unresolved = True
                    break
                parts.append(resolved)
            if unresolved:
                images.append("unresolved:joinToString")
            else:
                joined = (separator or "").join(parts)
                if ":" in joined or "/" in joined:
                    images.append(joined)
        for left, literal in PLUS_LITERAL_RE.findall(span):
            left_value = _resolve_ident(left, local, assigned)
            if left_value is not None:
                joined = left_value + literal
                if ":" in joined or "/" in joined:
                    images.append(joined)
            else:
                images.append(f"unresolved:{left}.plus")
        for left, right in CHAR_CONCAT_RE.findall(span):
            left_value = _resolve_ident(left, local, assigned)
            right_value = _resolve_ident(right, local, assigned)
            if left_value is not None and right_value is not None:
                joined = left_value + ":" + right_value
                if ":" in joined or "/" in joined:
                    images.append(joined)
            else:
                images.append(f"unresolved:{left}+{right}")
        for left, right in CONCAT_IDENT_RE.findall(span):
            left_value = _resolve_ident(left, local, assigned)
            right_value = _resolve_ident(right, local, assigned)
            if left_value is not None and right_value is not None:
                joined = left_value + right_value
                if ":" in joined or "/" in joined:
                    images.append(joined)
            elif (left_value and ("/" in left_value or ":" in left_value)) or (
                right_value and ("/" in right_value or ":" in right_value)
            ):
                images.append(f"unresolved:{left}+{right}")
        if "buildString" in span or "StringBuilder" in span:
            parts: list[str] = []
            unresolved = False
            for literal, ident in APPEND_RE.findall(span):
                if ident:
                    resolved = _resolve_ident(ident, local, assigned)
                    if resolved is None:
                        unresolved = True
                        break
                    parts.append(resolved)
                else:
                    parts.append(literal)
            joined = "".join(parts)
            if unresolved:
                images.append("unresolved:buildString")
            elif ":" in joined or "/" in joined:
                images.append(joined)
    return images


def _join_parts(
    raw_items: str, separator: str | None, local: dict[str, str], assigned: dict[str, set[str]]
) -> str:
    parts: list[str] = []
    unresolved = separator is None
    for item in [part.strip() for part in raw_items.split(",") if part.strip()]:
        if item.startswith('"') and item.endswith('"'):
            parts.append(item[1:-1])
            continue
        resolved = _resolve_ident(item.split(".")[-1], local, assigned)
        if resolved is None:
            unresolved = True
            break
        parts.append(resolved)
    if unresolved:
        return "unresolved:joinToString"
    joined = (separator or "").join(parts)
    if ":" in joined or "/" in joined:
        return joined
    return "unresolved:joinToString"


def _joined_list_images(
    text: str, local: dict[str, str], assigned: dict[str, set[str]]
) -> list[str]:
    # A list stored in a variable and joined later is still the image the test starts.
    lists = {name: items for name, items in LIST_ASSIGN_RE.findall(text)}
    images: list[str] = []
    for name, literal_sep, ident_sep in JOIN_VAR_RE.findall(text):
        if name not in lists:
            continue
        separator = literal_sep
        if ident_sep:
            separator = _resolve_ident(ident_sep, local, assigned)
        images.append(_join_parts(lists[name], separator, local, assigned))
    return images


def _inside_string(text: str, index: int) -> bool:
    # A log line can say `container (bootstrap=%s)` without starting a container.
    quote = None
    escaped = False
    for char in text[:index]:
        if quote:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == quote:
                quote = None
            continue
        if char in {'"', "'"}:
            quote = char
    return quote is not None


def _constructor_args(text: str) -> list[tuple[str, str]]:
    names = _container_names(text)
    pattern = re.compile(r"(?:" + "|".join(names) + r")\s*(?:<[^>]*>)?\s*\(")
    args: list[tuple[str, str]] = []
    for match in pattern.finditer(text):
        if _inside_string(text, match.start()):
            continue
        prefix = text[max(0, match.start() - 24) : match.start()]
        # Class and function declarations name a Container type without starting one.
        if re.search(r"\b(?:class|fun|constructor)\s+$", prefix):
            continue
        depth = 0
        end = None
        for index in range(match.end() - 1, len(text)):
            if text[index] == "(":
                depth += 1
            elif text[index] == ")":
                depth -= 1
                if depth == 0:
                    end = index
                    break
        arg = text[match.end() : end if end is not None else len(text)].strip()
        args.append((match.group(0), arg))
    return args


def _arg_images(
    arg: str, local: dict[str, str], assigned: dict[str, set[str]], text: str
) -> list[str]:
    snippet = f"GenericContainer({arg})"
    images = []
    for match in list(IMAGE_RE.finditer(snippet)) + list(FALLBACK_IMAGE_RE.finditer(snippet)):
        images.append(next(group for group in match.groups() if group))
    images.extend(_constructed_image_literals(snippet))
    images.extend(_resolved_constructor_images(snippet, local, assigned))
    # Joins in this argument only. A join elsewhere in the file does not inventory this constructor.
    images.extend(_joined_list_images(arg, local, assigned))
    images.extend(_stored_join_images_for_arg(arg, text, local, assigned))
    for match in PARSE_ARG_RE.finditer(snippet):
        inner = match.group(1).strip()
        if inner.startswith('"') and inner.endswith('"'):
            images.append(inner[1:-1])
        else:
            resolved = _resolve_ident(inner.split(".")[-1], local, assigned)
            images.append(resolved or f"unresolved:{inner}")
    return images


def _unresolved_constructor_args(
    text: str, local: dict[str, str], assigned: dict[str, set[str]]
) -> list[str]:
    # A constructor argument the scanner cannot inventory is still an image the test can start.
    unresolved: list[str] = []
    for _call, arg in _constructor_args(text):
        if not arg or (arg.startswith('"') and arg.endswith('"') and arg.count('"') == 2):
            continue
        if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_.]*", arg):
            continue
        branches = _dynamic_branch_images(arg, local, assigned, text)
        if any(image.startswith("unresolved:") for image in branches):
            unresolved.append(" ".join(arg.split())[:120])
            continue
        if branches or _arg_images(arg, local, assigned, text):
            continue
        unresolved.append(" ".join(arg.split())[:120])
    return unresolved


def _stored_join_images_for_arg(
    arg: str, text: str, local: dict[str, str], assigned: dict[str, set[str]]
) -> list[str]:
    match = re.fullmatch(
        r"\s*([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*joinToString\(\s*(?:separator\s*=\s*)?"
        r'(?:"([^"]*)"|([A-Za-z_][A-Za-z0-9_]*))(?:\s*,[^)]*)?\s*\)\s*',
        arg,
    )
    if not match:
        return []
    name, literal_sep, ident_sep = match.group(1), match.group(2), match.group(3)
    lists = {item: parts for item, parts in LIST_ASSIGN_RE.findall(text)}
    if name not in lists:
        return ["unresolved:joinToString"]
    separator = literal_sep
    if ident_sep:
        separator = _resolve_ident(ident_sep, local, assigned)
    return [_join_parts(lists[name], separator, local, assigned)]


def _unwrap_parens(text: str) -> str:
    text = text.strip()
    while text.startswith("(") and text.endswith(")"):
        depth = 0
        matched = False
        for index, char in enumerate(text):
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
                if depth == 0:
                    matched = index == len(text) - 1
                    break
        if not matched:
            break
        text = text[1:-1].strip()
    return text


def _split_when_branches(arg: str) -> list[str] | None:
    text = _unwrap_parens(arg)
    if not text.startswith("when"):
        return None
    brace = text.find("{")
    if brace < 0 or not text.endswith("}"):
        return []
    body = text[brace + 1 : -1]
    branches: list[str] = []
    depth = 0
    index = 0
    while index < len(body):
        char = body[index]
        if char in "({[":
            depth += 1
        elif char in ")}]":
            depth -= 1
        elif depth == 0 and body.startswith("->", index):
            start = index + 2
            end = start
            inner = 0
            while end < len(body):
                current = body[end]
                if current in "({[":
                    inner += 1
                elif current in ")}]":
                    inner -= 1
                elif inner == 0 and current == ";":
                    break
                elif inner == 0 and body.startswith("else", end):
                    break
                end += 1
            branches.append(body[start:end].strip())
            index = end
            continue
        index += 1
    return branches


def _split_if_branches(arg: str) -> tuple[str, str] | None:
    text = _unwrap_parens(arg)
    if not re.match(r"if\s*\(", text):
        return None
    start = text.find("(")
    depth = 0
    end = None
    for index in range(start, len(text)):
        if text[index] == "(":
            depth += 1
        elif text[index] == ")":
            depth -= 1
            if depth == 0:
                end = index
                break
    if end is None:
        return None
    rest = text[end + 1 :].strip()
    depth = 0
    else_at = None
    index = 0
    while index < len(rest):
        char = rest[index]
        if char in "({[":
            depth += 1
        elif char in ")}]":
            depth -= 1
        elif depth == 0 and rest.startswith("else", index) and (
            index == 0 or not (rest[index - 1].isalnum() or rest[index - 1] == "_")
        ):
            after = index + 4
            if after == len(rest) or not (rest[after].isalnum() or rest[after] == "_"):
                else_at = index
                break
        index += 1
    if else_at is None:
        return None
    return rest[:else_at].strip(), rest[else_at + 4 :].strip()


def _resolve_call(name: str, text: str, local: dict[str, str], assigned: dict[str, set[str]]) -> str | None:
    body = _function_body(text, name)
    if body is None:
        return None
    expr = body.strip()
    if expr.startswith("="):
        expr = expr[1:].strip()
    if expr.startswith("{") and "return" in expr:
        returned = re.search(r"return\s+(.+)", expr)
        expr = returned.group(1).strip() if returned else expr
    if len(expr) >= 2 and expr[0] == '"' and expr[-1] == '"' and expr.count('"') == 2:
        return expr[1:-1]
    if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", expr):
        return _resolve_ident(expr, local, assigned)
    return None


def _branch_image(
    expr: str, local: dict[str, str], assigned: dict[str, set[str]], text: str = ""
) -> str:
    value = _unwrap_parens(expr.strip().rstrip(","))
    if value.startswith("{") and value.endswith("}"):
        value = value[1:-1].strip()
        if value.startswith("return "):
            value = value[len("return ") :].strip()
    if len(value) >= 2 and value[0] == '"' and value[-1] == '"' and value.count('"') == 2:
        return value[1:-1]
    if re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", value):
        return _resolve_ident(value, local, assigned) or f"unresolved:{value}"
    call = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)", value)
    if call:
        return _resolve_call(call.group(1), text, local, assigned) or f"unresolved:{call.group(1)}()"
    text = value
    getenv = re.fullmatch(
        r'System\.getenv\(\s*"[^"]+"\s*\)\s*\?:\s*(?:"([^"]+)"|([A-Za-z_][A-Za-z0-9_]*))',
        text,
    )
    if getenv:
        if getenv.group(1):
            return getenv.group(1)
        return _resolve_ident(getenv.group(2), local, assigned) or f"unresolved:{getenv.group(2)}"
    return f"unresolved:{' '.join(text.split())[:80]}"


def _elvis_fallback(
    text: str, local: dict[str, str], assigned: dict[str, set[str]], file_text: str
) -> str | None:
    marker = text.rfind("?:")
    if marker < 0:
        return None
    return _branch_image(text[marker + 2 :], local, assigned, file_text)


def _dynamic_branch_images(
    arg: str, local: dict[str, str], assigned: dict[str, set[str]], file_text: str
) -> list[str]:
    # A pinned literal in one branch does not inventory the image the other branch can start.
    text = _unwrap_parens(arg)
    images: list[str] = []
    when_branches = _split_when_branches(text)
    if when_branches is not None:
        if not when_branches:
            return ["unresolved:when"]
        return [_branch_image(branch, local, assigned, file_text) for branch in when_branches]
    branches = _split_if_branches(text)
    if branches:
        images.extend(_branch_image(branch, local, assigned, file_text) for branch in branches)
        return images
    take = re.match(
        r"(?:([A-Za-z_][A-Za-z0-9_]*)\s*\(\s*\)|([A-Za-z_][A-Za-z0-9_]*))\s*\??\.\s*(?:takeIf|takeUnless)\s*\{",
        text,
    )
    if take:
        if take.group(1):
            resolved = _resolve_call(take.group(1), file_text, local, assigned)
            images.append(resolved or f"unresolved:{take.group(1)}()")
        else:
            resolved = _resolve_ident(take.group(2), local, assigned)
            images.append(resolved or f"unresolved:{take.group(2)}")
        fallback = _elvis_fallback(text, local, assigned, file_text)
        if fallback:
            images.append(fallback)
        return images
    if "takeIf" in text or "takeUnless" in text:
        return ["unresolved:takeIf"]
    elvis = re.match(r"([A-Za-z_][A-Za-z0-9_]*)\s*\?:", text)
    if elvis and not text.startswith("System."):
        resolved = _resolve_ident(elvis.group(1), local, assigned)
        images.append(resolved or f"unresolved:{elvis.group(1)}")
        fallback = _elvis_fallback(text, local, assigned, file_text)
        if fallback:
            images.append(fallback)
    return images


def _function_body(text: str, name: str) -> str | None:
    match = re.search(rf"fun\s+{name}\s*\(", text)
    if not match:
        return None
    rest = text[match.end():]
    brace = rest.find("{")
    assign = rest.find("=")
    if brace != -1 and (assign == -1 or brace < assign):
        depth = 0
        for index, char in enumerate(rest[brace:], brace):
            if char == "{":
                depth += 1
            elif char == "}":
                depth -= 1
                if depth == 0:
                    return rest[brace:index + 1]
        return rest[brace:]
    if assign != -1:
        return rest[assign + 1:].splitlines()[0]
    return None


def _without_kotlin_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//.*?$", "", text, flags=re.M)


def _local_upstream_image(text: str, root: Path) -> str | None:
    body = _function_body(text, "upstreamImage")
    if body is None:
        return None
    body = _without_kotlin_comments(body)
    live = _without_kotlin_comments(text)
    literal = LOCAL_UPSTREAM_RE.search(live)
    if literal:
        return literal.group(1)
    images = IMAGE_LITERAL_RE.findall(body)
    if len(set(images)) == 1:
        return images[0]
    if images:
        return None
    returned = re.search(r"\breturn\s+([A-Za-z_][A-Za-z0-9_]*)\b(?!\s*[.(])", body)
    if returned:
        assigned = re.search(
            rf'\b(?:val|var)\s+{returned.group(1)}\s*=\s*"([^"]+)"',
            body,
        )
        if assigned:
            return assigned.group(1)
        # A live dockerfile read does not make a different returned image the Keycloak pin.
        return None
    # The committed helpers read the dockerfile, take the FROM image, and return
    # that value after replacing the version placeholder. Tokens elsewhere in the
    # body, or `return image.replace` after `image` was assigned from another
    # call, are not that pin.
    from_image = re.search(
        r"""\b(?:val|var)\s+image\s*=\s*[^\n]*FROM quay\.io/keycloak/keycloak:""",
        body,
    )
    returned_from = re.search(
        r"""\breturn\s+source\.lineSequence\(\)[\s\S]{0,160}FROM quay\.io/keycloak/keycloak:[\s\S]{0,80}\.replace\s*\(""",
        body,
    )
    # A later assignment replaces the dockerfile image. That helper is not the pin.
    image_assignments = len(re.findall(r"\bimage\s*=", body))
    if (
        KEYCLOAK_DOCKERFILE_READ in body
        and (
            (
                from_image
                and image_assignments == 1
                and re.search(r"\breturn\s+image\.replace\s*\(", body)
            )
            or returned_from
        )
    ):
        return keycloak_image(root)
    return None


def image_known(image: str, inventory: dict[str, str]) -> bool:
    if image in inventory:
        return True
    bare = image.split("@", 1)[0]
    return bare in inventory and (
        "@" not in image or image.endswith(inventory[bare])
    )


def check(root: Path, inventory_path: Path) -> int:
    inventory = load_inventory(inventory_path)
    referenced = referenced_images(root)
    missing = sorted(image for image in referenced if not image_known(image, inventory))
    print(f"SUBJECTS={len(inventory)}")
    if missing:
        for image in missing:
            print(f"uninventoried Testcontainers image {image} in {referenced[image][0]}")
        return 1
    used = {image.split("@", 1)[0] for image in referenced}
    unused = sorted(
        name
        for name in inventory_canonicals(inventory_path)
        if name != RYUK and name not in used and name not in inventory_aliases_used(inventory_path, used)
    )
    if unused:
        for name in unused:
            print(f"unused Testcontainers inventory pin {name}")
        return 1
    if len({digest for digest in inventory.values()}) < 1:
        print("inventory is empty")
        return 1
    return 0


def pull_sources_declared(path: Path) -> int:
    status = 0
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("canonical\t"):
            continue
        canonical, _aliases, mirror, upstream, _digest = line.split("\t")
        for source in (mirror, upstream):
            if not source.startswith(PULL_SOURCES):
                print(f"undeclared pull source {source} for {canonical}")
                status = 1
    return status


def prewarm_preserves_empty_aliases(path: Path) -> int:
    # Tab is IFS whitespace, so `read` drops an empty aliases column and the digest
    # never reaches docker. The helper self-test reads the committed OpenBao row.
    if not path.is_file():
        print(f"missing prewarm helper: {path}")
        return 1
    result = subprocess.run(
        ["bash", str(path), "--self-test"],
        cwd=ROOT,
        check=False,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        print(result.stdout, end="")
        print(result.stderr, end="")
        print("prewarm helper does not preserve an empty inventory aliases column")
        return 1
    text = path.read_text()
    marker = 'if [[ "${1:-}" == "--self-test" ]]; then'
    live = text.split(marker, 1)[-1]
    if "IFS=$'\\t'" in live or 'IFS=$"\\t"' in live or "parse_inventory_row" not in live:
        print("prewarm helper live loop does not keep an empty inventory aliases column")
        return 1
    return 0


def prewarm_rejects_digest_tags(path: Path) -> int:
    # Docker refuses `docker tag image name:tag@sha256:...`. A digest form still
    # resolves once the canonical tag exists, so the helper must not try to tag it.
    # Continuations, `docker image tag`, and a destination built on an earlier line
    # are the same tag.
    if not path.is_file():
        print(f"missing prewarm helper: {path}")
        return 1
    text = re.sub(r"\\\n\s*", " ", path.read_text())
    assigned_digest: set[str] = set()
    for raw in text.splitlines():
        line = raw.strip()
        assign = re.match(
            r"""(?:(?:export|declare|local)\s+)?([A-Za-z_][A-Za-z0-9_]*)\+?=(.*)$""",
            line,
        )
        printf_assign = re.match(
            r"""printf\s+-v\s+([A-Za-z_][A-Za-z0-9_]*)\s+(.*)$""",
            line,
        )
        if assign and "@" in assign.group(2):
            assigned_digest.add(assign.group(1))
        if printf_assign and "@" in printf_assign.group(2):
            assigned_digest.add(printf_assign.group(1))
        tag = re.search(r"\bdocker\s+(?:image\s+)?tag\b(.*)$", line)
        if not tag:
            continue
        args = tag.group(1).replace("</dev/null", " ").split()
        dest = args[-1] if args else ""
        dest_name = dest.strip("\"'")
        dest_var = dest_name[1:] if dest_name.startswith("$") else ""
        dest_var = dest_var.strip("{}")
        if "@" in dest or dest_var in assigned_digest or ("$(" in line and "@" in line):
            print(f"prewarm tags a digest reference Docker refuses: {line}")
            return 1
    return 0


def inventory_aliases_used(path: Path, used: set[str]) -> set[str]:
    matched: set[str] = set()
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("canonical\t"):
            continue
        canonical, aliases, *_rest = line.split("\t")
        names = {canonical, *[alias for alias in aliases.split(",") if alias]}
        if names & used:
            matched.add(canonical)
    return matched


def self_test() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        inventory = root / "inventory.tsv"
        inventory.write_text(
            "canonical\taliases\tmirror\tupstream\tdigest\n"
            "postgres:18.6-alpine\tdocker.io/library/postgres:18.6-alpine\t"
            "public.ecr.aws/docker/library/postgres\tdocker.io/library/postgres\t"
            + ("a" * 64)
            + "\n"
        )
        src = root / "openbank-demo/src/test/kotlin"
        src.mkdir(parents=True)
        (src / "Ok.kt").write_text('PostgreSQLContainer("postgres:18.6-alpine")\n')
        if check(root, inventory) != 0:
            print("self-test: known image was rejected")
            return 1
        (src / "Bad.kt").write_text('GenericContainer("example/unknown:1")\n')
        if check(root, inventory) == 0:
            print("self-test: unknown image was accepted")
            return 1
        (src / "Bad.kt").unlink()
        (src / "Dyn.kt").write_text("GenericContainer(DockerImageName.parse(upstreamImage()))\n")
        if check(root, inventory) == 0:
            print("self-test: unresolved dynamic image was accepted")
            return 1
        (src / "Dyn.kt").unlink()
        (src / "Val.kt").write_text(
            'val imageName = "example/val-literal:9"\nGenericContainer(imageName)\n'
        )
        if check(root, inventory) == 0:
            print("self-test: val image literal was accepted")
            return 1
        (src / "Val.kt").unlink()
        (src / "Skip.kt").write_text(
            'val image = "example/live-skip:1"\n'
            "GenericContainer(image)\n"
            'fun other() { DockerImageName.parse("postgres:18.6-alpine") }\n'
        )
        if check(root, inventory) == 0:
            print("self-test: val image beside DockerImageName.parse was accepted")
            return 1
        (src / "Skip.kt").unlink()
        (src / "Latest.kt").write_text('GenericContainer("nginx")\n')
        if check(root, inventory) == 0:
            print("self-test: tagless image was accepted")
            return 1
        (src / "Latest.kt").unlink()
        (src / "Const.kt").write_text(
            'const val DB = "example/unpinned-const:1"\nDockerImageName.parse(DB)\n'
        )
        if check(root, inventory) == 0:
            print("self-test: non-IMAGE const was accepted")
            return 1
        (src / "Const.kt").unlink()
        (src / "Fallback.kt").write_text(
            'PostgreSQLContainer(System.getenv("DEMO_PG") ?: "example/pg-fallback:1")\n'
        )
        if check(root, inventory) == 0:
            print("self-test: postgres env fallback was accepted")
            return 1
        (src / "Fallback.kt").unlink()
        (src / "Property.kt").write_text(
            'PostgreSQLContainer(System.getProperty("demo.pg", "example/prop-fallback:1"))\n'
        )
        if check(root, inventory) == 0:
            print("self-test: getProperty image fallback was accepted")
            return 1
        (src / "Property.kt").unlink()
        (src / "LocalUpstream.kt").write_text(
            'fun upstreamImage(): String = "example/fake-keycloak:1"\n'
            "DockerImageName.parse(upstreamImage())\n"
        )
        if check(root, inventory) == 0:
            print("self-test: local upstreamImage literal was accepted")
            return 1
        (src / "LocalUpstream.kt").unlink()
        (src / "LocalUpstreamVal.kt").write_text(
            "fun upstreamImage(): String {\n"
            '    val ignored = "openbank.test.keycloak-dockerfile"\n'
            '    val image = "example/fake-keycloak:1"\n'
            "    return image\n"
            "}\n"
            "DockerImageName.parse(upstreamImage())\n"
        )
        if check(root, inventory) == 0:
            print("self-test: local upstreamImage val was accepted")
            return 1
        (src / "LocalUpstreamVal.kt").unlink()
        (src / "HelperReturn.kt").write_text(
            'fun image(): String = "example/helper-upstream:1"\n'
            "fun upstreamImage(): String {\n"
            '    val ignored = System.getProperty("openbank.test.keycloak-dockerfile")\n'
            "    return image()\n"
            "}\n"
            "DockerImageName.parse(upstreamImage())\n"
        )
        if check(root, inventory) == 0:
            print("self-test: helper return after a dockerfile lookup was accepted")
            return 1
        (src / "HelperReturn.kt").unlink()
        (src / "NamedProperty.kt").write_text(
            'PostgreSQLContainer(System.getProperty(key = "demo.pg", defaultValue = "example/prop-fallback:1"))\n'
        )
        if check(root, inventory) == 0:
            print("self-test: named getProperty fallback was accepted")
            return 1
        (src / "NamedProperty.kt").unlink()
        (src / "PropertiesFallback.kt").write_text(
            'PostgreSQLContainer(System.getProperties().getProperty("demo.pg", "example/prop-fallback:1"))\n'
        )
        if check(root, inventory) == 0:
            print("self-test: getProperties fallback was accepted")
            return 1
        (src / "PropertiesFallback.kt").unlink()
        (src / "MysqlProperty.kt").write_text(
            'MySQLContainer(System.getProperty("demo.mysql", "example/mysql-prop:1"))\n'
        )
        if check(root, inventory) == 0:
            print("self-test: MySQL getProperty fallback was accepted")
            return 1
        (src / "MysqlProperty.kt").unlink()
        for name, body in (
            ("Named.kt", 'GenericContainer(dockerImageName = "example/named-arg:1")\n'),
            ("Triple.kt", 'GenericContainer("""example/triple:1""")\n'),
            ("Fun.kt", 'fun liveImage() = "example/fun-image:1"\nGenericContainer(liveImage())\n'),
            ("ParseNl.kt", 'val image = "example/parse-nl:1"\nDockerImageName.parse(\n    image\n)\n'),
            ("Din.kt", 'GenericContainer(DockerImageName("example/din-ctor:1"))\n'),
            ("Default.kt", "PostgreSQLContainer()\n"),
            ("Setter.kt", 'GenericContainer("postgres:18.6-alpine")\nsetDockerImageName("example/set-image:1")\n'),
            ("Reassign.kt", 'var image = "postgres:18.6-alpine"\nimage = "example/reassign:1"\nGenericContainer(image)\n'),
            ("SameLineReassign.kt", 'var image = "postgres:18.6-alpine"\nfun start() { image = "example/reassign:1"; GenericContainer(image) }\n'),
            ("TripleFallback.kt", 'PostgreSQLContainer(System.getProperty("demo.pg", """example/triple-fallback:1"""))\n'),
            ("LongFallback.kt", "PostgreSQLContainer(" + ("/*" + ("x" * 548) + "*/ ") + 'System.getProperty("demo.pg", "example/long-fallback:1"))\n'),
            ("SpaceFallback.kt", 'PostgreSQLContainer(System.getProperty("demo.pg", "example/prop-space:1" ))\n'),
            ("PropsVar.kt", 'val props = System.getProperties()\nPostgreSQLContainer(props.getProperty("demo.pg", "example/props-var:1"))\n'),
            ("Concat.kt", 'val repo = "example"\nGenericContainer(repo + "/concat:1")\n'),
            ("Alias.kt", 'typealias Pg = PostgreSQLContainer<Nothing>\nPg(System.getProperty("demo.pg", "example/alias:1"))\n'),
            ("BuildString.kt", 'GenericContainer(buildString { append("example/build:1") })\n'),
            ("FarFallback.kt", "PostgreSQLContainer(" + ("/*" + ("x" * 4001) + "*/ ") + 'System.getProperty("demo.pg", "example/far-fallback:1"))\n'),
            ("IdentFallback.kt", 'val fallback = "example/ident-fallback:1"\nPostgreSQLContainer(System.getProperty("demo.pg", fallback))\n'),
            ("ConstFallback.kt", 'const val DEFAULT = "example/const-fallback:1"\nPostgreSQLContainer(System.getProperty("demo.pg", DEFAULT))\n'),
            ("PropsIdent.kt", 'val fallback = "example/props-ident:1"\nval props = System.getProperties()\nPostgreSQLContainer(props.getProperty("demo.pg", fallback))\n'),
            ("ConcatVals.kt", 'val repo = "example"\nval rest = "/concat-vals:1"\nGenericContainer(repo + rest)\n'),
            ("SplitBuild.kt", 'GenericContainer(buildString { append("example/split"); append(":1") })\n'),
            ("Mysql.kt", 'MySQLContainer("example/mysql-unpinned:1")\n'),
            ("EnvIdent.kt", 'val fallback = "example/env-ident:1"\nPostgreSQLContainer(System.getenv("DEMO_PG") ?: fallback)\n'),
            ("SplitConcat.kt", 'val left = "example/split"\nval tag = "1"\nGenericContainer(left + ":" + tag)\n'),
            ("BuildIdent.kt", 'val repo = "example/build-ident"\nval tag = "1"\nGenericContainer(buildString { append(repo); append(":"); append(tag) })\n'),
            ("ImportAlias.kt", 'import org.testcontainers.containers.PostgreSQLContainer as Pg\nPg("example/import-alias:1")\n'),
            ("AliasIdent.kt", 'import org.testcontainers.containers.PostgreSQLContainer as Pg\nval image = "example/alias-ident:1"\nPg(image)\n'),
            ("KeycloakHidden.kt", 'fun other(): String = "example/hidden-keycloak:1"\nfun upstreamImage(): String {\n    // System.getProperty("openbank.test.keycloak-dockerfile")\n    // FROM quay.io/keycloak/keycloak:\n    // .replace(\n    return other()\n}\nDockerImageName.parse(upstreamImage())\n'),
            ("KeycloakOther.kt", 'fun upstreamImage(): String {\n  val source = System.getProperty("openbank.test.keycloak-dockerfile")\n  val marker = "FROM quay.io/keycloak/keycloak:"\n  fun other(): String = "example/other:1"\n  val image = other()\n  return image.replace("x","y")\n}\nDockerImageName.parse(upstreamImage())\n'),
            ("PropElvis.kt", 'val fallback = "example/prop-elvis:1"\nPostgreSQLContainer(System.getProperty("demo.pg") ?: fallback)\n'),
            ("ConcatLit.kt", 'val left = "example/concatlit"\nGenericContainer(left + ":1")\n'),
            ("WithIdent.kt", 'val fallback = "example/with-ident:1"\nGenericContainer("postgres:18.6-alpine").withDockerImageName(fallback)\n'),
            ("Join.kt", 'GenericContainer(listOf("example/join", "1").joinToString(":"))\n'),
            ("GetenvMap.kt", 'val fallback = "example/getenv-map:1"\nPostgreSQLContainer(System.getenv()["DEMO_PG"] ?: fallback)\n'),
            ("SetIdent.kt", 'val fallback = "example/set-ident:1"\nGenericContainer("postgres:18.6-alpine").setDockerImageName(fallback)\n'),
            ("PropsElvis.kt", 'val fallback = "example/props-elvis:1"\nPostgreSQLContainer(System.getProperties().getProperty("demo.pg") ?: fallback)\n'),
            ("NamedElvis.kt", 'val fallback = "example/named-elvis:1"\nPostgreSQLContainer(System.getProperty(key = "demo.pg") ?: fallback)\n'),
            ("JoinIdent.kt", 'val left = "example/join-ident"\nval tag = "1"\nGenericContainer(listOf(left, tag).joinToString(":"))\n'),
            ("JoinNamed.kt", 'GenericContainer(listOf("example/join-named", "1").joinToString(separator = ":"))\n'),
            ("Plus.kt", 'val left = "example/plus"\nGenericContainer(left.plus(":1"))\n'),
            ("CharConcat.kt", 'val left = "example/char"\nval tag = "1"\nGenericContainer(left + \':\' + tag)\n'),
            ("StringBuilder.kt", 'val left = "example/builder"\nGenericContainer(StringBuilder().append(left).append(":1").toString())\n'),
            ("GetOrDefault.kt", 'val fallback = "example/get-or-default:1"\nPostgreSQLContainer(System.getenv().getOrDefault("DEMO_PG", fallback))\n'),
            ("HelperConcat.kt", 'fun container(image: String) = image\nval left = "example/helper"\ncontainer(left + ":1")\n'),
            ("KeycloakReassign.kt", 'fun other(): String = "example/reassigned:1"\nfun upstreamImage(): String {\n  val source = System.getProperty("openbank.test.keycloak-dockerfile")\n  var image = source.lineSequence().first { it.startsWith("FROM quay.io/keycloak/keycloak:") }\n  image = other()\n  return image.replace("x", "y")\n}\nDockerImageName.parse(upstreamImage())\n'),
            ("SetNamed.kt", 'val fallback = "example/set-named:1"\nGenericContainer("postgres:18.6-alpine").setDockerImageName(dockerImageName = fallback)\n'),
            ("SetTrim.kt", 'val fallback = "example/set-trim:1"\nGenericContainer("postgres:18.6-alpine").setDockerImageName(fallback.trim())\n'),
            ("JoinArray.kt", 'val repo = "example/join-array"\nval tag = "1"\nGenericContainer(arrayOf(repo, tag).joinToString(":"))\n'),
            ("JoinLimit.kt", 'GenericContainer(listOf("example/join-limit", "1").joinToString(":", limit = 2))\n'),
            ("JoinMutable.kt", 'val repo = "example/join-mutable"\nval tag = "1"\nGenericContainer(mutableListOf(repo, tag).joinToString(":"))\n'),
            ("SetApply.kt", 'val fallback = "example/set-apply:1"\nGenericContainer("postgres:18.6-alpine").apply { setDockerImageName(fallback) }\n'),
            ("JoinVar.kt", 'val repo = "example/join-var"\nval tag = "1"\nval parts = listOf(repo, tag)\nGenericContainer(parts.joinToString(":"))\n'),
            ("JoinNl.kt", 'val repo = "example/join-nl"\nval tag = "1"\nGenericContainer(\n    listOf(repo, tag)\n        .joinToString(":")\n)\n'),
            ("PropApply.kt", 'val fallback = "example/prop-apply:1"\nGenericContainer("postgres:18.6-alpine").apply { dockerImageName = fallback }\n'),
            ("PropAssign.kt", 'val fallback = "example/prop-assign:1"\nval c = GenericContainer("postgres:18.6-alpine")\nc.dockerImageName = fallback\n'),
            ("HelperArgs.kt", 'fun image(repo: String, tag: String) = "$repo:$tag"\nval repo = "example/helper-args"\nval tag = "1"\nGenericContainer(image(repo, tag))\n'),
            ("EnvOnly.kt", 'GenericContainer(System.getenv("OB_IT_UNPINNED_IMAGE"))\n'),
            (
                "JoinDecoy.kt",
                'val decoy = listOf("postgres", "18.6-alpine")\n'
                'val ignored = decoy.joinToString(":")\n'
                'GenericContainer(System.getenv("OB_IT_UNPINNED_IMAGE"))\n',
            ),
            (
                "IfElse.kt",
                'val flag = true\n'
                'GenericContainer(if (flag) "postgres:18.6-alpine" else System.getenv("OB_IT_UNPINNED_IMAGE"))\n',
            ),
            (
                "TakeIf.kt",
                'val raw = "example/takeif:1"\n'
                'GenericContainer(raw.takeIf { true } ?: "postgres:18.6-alpine")\n',
            ),
            (
                "WhenGetenv.kt",
                "val flag = true\n"
                'GenericContainer(when (flag) { true -> "postgres:18.6-alpine"; false -> System.getenv("OB_IT_UNPINNED_IMAGE") })\n',
            ),
            (
                "WhenIdent.kt",
                "val flag = true\n"
                'val other = "example/when-ident:1"\n'
                'GenericContainer(when (flag) { true -> "postgres:18.6-alpine"; false -> other })\n',
            ),
            (
                "ParenIf.kt",
                "val flag = true\n"
                'GenericContainer((if (flag) "postgres:18.6-alpine" else System.getenv("OB_IT_UNPINNED_IMAGE")))\n',
            ),
            (
                "TakeIfFallback.kt",
                'val raw = "postgres:18.6-alpine"\n'
                'val fallback = "example/takeif-fallback:1"\n'
                "GenericContainer(raw.takeIf { false } ?: fallback)\n",
            ),
            (
                "TakeIfFun.kt",
                'fun raw() = "example/takeif-fun:1"\n'
                'GenericContainer(raw().takeIf { true } ?: "postgres:18.6-alpine")\n',
            ),
            (
                "TakeIfSafe.kt",
                'val raw: String? = "example/takeif-safe:1"\n'
                'GenericContainer(raw?.takeIf { true } ?: "postgres:18.6-alpine")\n',
            ),
        ):
            (src / name).write_text(body)
            if check(root, inventory) == 0:
                print(f"self-test: {name} image was accepted")
                return 1
            (src / name).unlink()
        row = "quay.io/example/idp:1\t\t{}\t{}\t" + "c" * 64 + "\n"
        sources = root / "sources.tsv"
        good = "mirror.gcr.io/example/idp", "docker.io/example/idp"
        sources.write_text(row.format(*good))
        if pull_sources_declared(sources) != 0:
            print("self-test: declared pull sources were rejected")
            return 1
        for bad in ("quay.io/example/idp", "registry.example/example/idp", "mirror.gcr.io.example/idp"):
            for pair in ((bad, good[1]), (good[0], bad)):
                sources.write_text(row.format(*pair))
                if pull_sources_declared(sources) == 0:
                    print(f"self-test: undeclared pull source {bad} was accepted")
                    return 1
        pinned = "quay.io/keycloak/keycloak:1@sha256:" + "c" * 64
        if not image_known(pinned, {"quay.io/keycloak/keycloak:1": "c" * 64}):
            print("self-test: matching digest was rejected")
            return 1
        if image_known(pinned, {"quay.io/keycloak/keycloak:1": "d" * 64}):
            print("self-test: wrong inventory digest was accepted")
            return 1
        inventory.write_text(
            inventory.read_text()
            + "example/unused:1\t\tmirror\tupstream\t"
            + ("b" * 64)
            + "\n"
        )
        if check(root, inventory) == 0:
            print("self-test: unused inventory pin was accepted")
            return 1
        inventory.write_text(
            "canonical\taliases\tmirror\tupstream\tdigest\n"
            "postgres:18.6-alpine\t\tmirror\tupstream\tnot-a-digest\n"
        )
        try:
            load_inventory(inventory)
        except SystemExit:
            pass
        else:
            print("self-test: malformed digest was accepted")
            return 1
        for form in (
            'docker tag "$source" "$canonical@$digest"\n',
            'docker tag "$source" "${canonical}@${digest}"\n',
            'docker tag "$source" "$canonical@$5"\n',
            'docker image tag "$source" "$canonical@$digest"\n',
            'docker tag "$source" \\\n  "$canonical@$digest"\n',
            'dest="$canonical@$digest"\ndocker tag "$source" "$dest"\n',
            '[[ -n "$alias" ]] && docker tag "$source" "$alias@$digest"\n',
            'printf -v dest "%s@%s" "$canonical" "$digest"\ndocker tag "$source" "$dest"\n',
            'export dest="$canonical@$digest"\ndocker tag "$source" "$dest"\n',
            'declare dest="$canonical@$digest"\ndocker tag "$source" "$dest"\n',
            'dest="$canonical"\ndest+="@$digest"\ndocker tag "$source" "$dest"\n',
            'docker tag "$source" "$(printf "%s@%s" "$canonical" "$digest")"\n',
        ):
            bad = root / "prewarm.sh"
            bad.write_text(form)
            if prewarm_rejects_digest_tags(bad) == 0:
                print("self-test: digest tag was accepted")
                return 1
        if prewarm_rejects_digest_tags(PREWARM) != 0:
            print("self-test: committed prewarm helper tags a digest reference")
            return 1
        if prewarm_preserves_empty_aliases(PREWARM) != 0:
            print("self-test: committed prewarm helper dropped an empty aliases column")
            return 1
        print("self-test: dynamic image, unused pin, malformed or wrong digest, undeclared source, and digest tag were rejected")
        return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--enforce", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.enforce:
        status = check(ROOT, INVENTORY)
        if status != 0:
            return status
        status = pull_sources_declared(INVENTORY)
        if status != 0:
            return status
        status = prewarm_rejects_digest_tags(PREWARM)
        if status != 0:
            return status
        return prewarm_preserves_empty_aliases(PREWARM)
    parser.error("pass --self-test or --enforce")
    return 2


if __name__ == "__main__":
    sys.exit(main())
