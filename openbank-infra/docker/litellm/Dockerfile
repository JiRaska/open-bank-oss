# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# LiteLLM gateway image for the ai-platform namespace (ADR-0174/0175), built for a pod that
# runs as uid 1000 under PodSecurity `restricted` with a read-only root filesystem.
#
# HISTORY (#11265). v1.83 upstream kept the generated Prisma client and every engine under
# /root/.cache (mode 0700), so at uid 1000 the proxy died before reading its config, and this
# file moved the Prisma home and regenerated the client. From v1.99 upstream fixed that itself:
# engines live in /opt/prisma (0755, root-owned) and the client no longer references /root.
# Measured on v1.99.4, 2026-09-28 (again on v1.104.0, 2026-10-04, and v1.114.2, 2026-12-31): the arm64 schema-engine is readable as uid 1000 and is an
# aarch64 ELF. What remains here is a GUARD, not a workaround: the build fails if a future
# upstream again ships an engine for the wrong architecture or out of reach of uid 1000.
#
# Bump = change LITELLM_VERSION and the digest together. Upstream stopped `-stable` tags after
# v1.83; use the newest release tag. NEVER 1.82.7 or 1.82.8 (the compromised PyPI releases).
# CI (platform-images.yml) builds, scans, signs and pushes it, and opens the gitops PR.

ARG LITELLM_VERSION=v1.114.2

FROM ghcr.io/berriai/litellm:${LITELLM_VERSION}@sha256:bbd6a42197374609fba9da8ca2e4a48d96cae2c60662d94ecd4627fe3481bec3

# From v1.114 upstream ends as uid 65532, which cannot update system packages.
# Build steps only; the image ends as the unprivileged user 1000 below, and the last step checks it.
# nosemgrep: dockerfile-root-user
USER root

# Distribution packages: upstream does not rebuild a released version, so take the current ones.
# The base is Wolfi, a rolling distribution: an upgrade can move a library's major version, which
# is why guard 2 below runs the Prisma engine instead of only looking at it.
#
# `apk upgrade` does not move a package the base pins by exact version in /etc/apk/world. Drop
# the version (not the package) for the CA bundle and the four glibc packages, which upstream
# pins together and which must move together. Leave the other exact pins (openssl, busybox) alone.
# The floors are what v1.114.2 ran with when this was written: a rebuild may only be newer.
# After `--no-cache`, `apk info -v` prints an empty version, so the guard reads the installed db.
RUN sed -i -E 's/^(ca-certificates-bundle|glibc-2\.44|glibc-2\.44-locale-posix|ld-linux-2\.44|libcrypt1-2\.44)=.*/\1/' /etc/apk/world \
    && apk upgrade --no-cache
RUN python3 - <<'PY'
import re
floor = {
    "ca-certificates-bundle": "20261118-r0",
    "glibc-2.44": "2.44-r39",
    "glibc-2.44-locale-posix": "2.44-r39",
    "ld-linux-2.44": "2.44-r39",
    "libcrypt1-2.44": "2.44-r39",
}
have = {}
for block in open("/lib/apk/db/installed").read().split("\n\n"):
    fields = dict(line.split(":", 1) for line in block.splitlines() if line[:2] in ("P:", "V:"))
    if "P" in fields:
        have[fields["P"]] = fields["V"]
key = lambda version: [[int(n) for n in re.findall(r"\d+", part)] for part in version.rsplit("-r", 1)]
for name, least in floor.items():
    assert name in have and key(have[name]) >= key(least), f"{name}: {have.get(name)} < {least}"
    print("ok", name, have[name])
assert len({have[n] for n in floor if n != "ca-certificates-bundle"}) == 1, "glibc packages differ"
PY

# Python packages. The proxy (/app/.venv) already ships the versions we need. The bundled admin
# agent has its own environment (/opt/liteadmin) with older PyJWT and opentelemetry-api; replace
# those two by hash with that environment's own pip, and remove pip again so the runtime image
# does not gain a package manager.
RUN /opt/liteadmin/bin/python3 -m ensurepip --default-pip \
    && printf '%s\n' \
         'PyJWT==2.15.0 --hash=sha256:7a3742debf6b879e912dbb9819ceec1594be812452b78c5f2e2dfc56564954f8' \
         'opentelemetry-api==1.45.2 --hash=sha256:2cbd737377e710ee740d261c94e93fa0f08e6d037c18f17513cc0a2d94479a34' \
         > /tmp/requirements.txt \
    && /opt/liteadmin/bin/python3 -m pip install --no-cache-dir --no-deps --only-binary=:all: --require-hashes -r /tmp/requirements.txt \
    && /opt/liteadmin/bin/python3 -m pip uninstall -y pip \
    && rm /tmp/requirements.txt

# Floors for both environments, so a future base cannot silently regress below a fix. Exactly one
# installed copy each: a leftover old copy would be found first or reported by the scanner.
RUN for py in /app/.venv/bin/python3 /opt/liteadmin/bin/python3; do "$py" - <<'PY' || exit 1; done
import sys
from importlib.metadata import distributions
floor = {"pyjwt": (2, 15, 0), "opentelemetry-api": (1, 45, 2), "certifi": (2026, 10, 18)}
for name, least in floor.items():
    found = [d.version for d in distributions() if d.metadata["Name"].lower().replace("_", "-") == name]
    assert len(found) == 1, f"{sys.prefix}: {name}: {found}"
    assert tuple(int(n) for n in found[0].split(".")) >= least, f"{sys.prefix}: {name} {found[0]}"
    print("ok", sys.prefix, name, found[0])
import jwt, opentelemetry.trace, certifi
PY

# The Prisma home for every process in this image. Root-owned and read-only to the runtime uid
# on purpose: the engines are code, and a writable engine directory in the one pod with
# 0.0.0.0/0:443 egress (ADR-0175 section 4) would be a place to swap one.
# HOME must be writable-free at runtime: point it at a path the pod mounts as an emptyDir (/tmp).
ENV HOME=/tmp \
    CHECKPOINT_DISABLE=1 \
    PRISMA_HIDE_UPDATE_MESSAGE=1
RUN python3 - <<'PY'
import pathlib, platform
want = {"aarch64": (0xB7, "arm64"), "x86_64": (0x3E, "")}[platform.machine()]
root = pathlib.Path("/opt/prisma/.cache")
found = 0
for p in root.rglob("schema-engine*"):
    if not p.is_file() or p.suffix in (".sha256", ".gz"):
        continue
    if want[1] and want[1] not in str(p):
        continue
    if not want[1] and "arm64" in str(p):
        continue
    head = p.read_bytes()[:20]
    machine = int.from_bytes(head[18:20], "little")
    assert head[:4] == b"\x7fELF" and machine == want[0], f"{p}: e_machine {machine:#x}"
    print(f"ok {p}")
    found += 1
assert found, f"no {platform.machine()} schema-engine under {root}"
PY

USER 1000:1000
# Guard 2: the engine must be readable by the runtime user and start on the upgraded libraries.
RUN set -eux; for f in /opt/prisma/.cache/prisma/master/*/linux-*/schema-engine; do test -r "$f"; "$f" --version; done
# Guard 3: the image ends as the unprivileged user. Keep this the last instruction.
RUN test "$(id -u):$(id -g)" = "1000:1000"
