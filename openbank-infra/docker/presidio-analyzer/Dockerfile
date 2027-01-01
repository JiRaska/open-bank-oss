# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Presidio analyzer with current Debian packages and library versions, and without build and
# packaging tools. Application code and models are upstream's, unchanged; 2.2.362 is the newest release in the upstream registry.
#
# Bump = change PRESIDIO_VERSION and the digest together, then delete every line of
# requirements.txt that the new base already satisfies.

ARG PRESIDIO_VERSION=2.2.362

FROM mcr.microsoft.com/presidio-analyzer:${PRESIDIO_VERSION}@sha256:286e3fa7f3a7426e775e8564fe1870f1ba8f999d3ab8bbb8cc46a44355d9d6e9

# Build steps only; the image ends as the unprivileged user below.
# nosemgrep: dockerfile-root-user
USER root
COPY requirements.txt /tmp/requirements.txt
# Poetry and virtualenv only installed the application; pip goes once it has done its work.
RUN set -eu; \
    apt-get update; \
    apt-get -y upgrade; \
    rm -rf /var/lib/apt/lists/* /var/cache/apt/*; \
    python -m pip uninstall -y --root-user-action=ignore poetry virtualenv; \
    python -m pip install -q --root-user-action=ignore --no-cache-dir --no-deps \
      --only-binary=:all: --require-hashes -r /tmp/requirements.txt; \
    python -m pip check; \
    python -m pip uninstall -y --root-user-action=ignore pip; \
    rm /tmp/requirements.txt

# Upstream starts gunicorn through Poetry. Start it directly; everything else on the line stays.
RUN sed -i 's/^exec poetry run gunicorn /exec gunicorn /' /app/entrypoint.sh \
    && grep -qxF 'exec gunicorn -w "$WORKERS" -b "0.0.0.0:$PORT" "app:create_app()"' /app/entrypoint.sh \
    && test -x /app/entrypoint.sh

# Guard: minimum versions of the main Debian libraries. A rebuild may only be newer. This runs
# before the package tools are removed, because it needs dpkg to compare versions.
RUN <<'SH'
set -eu
while read -r name least; do
  have=$(dpkg-query -W -f='${Version}' "$name")
  dpkg --compare-versions "$have" ge "$least" || { echo "$name: $have is older than $least" >&2; exit 1; }
  echo "ok $name $have"
done <<'FLOORS'
ca-certificates 20250419+deb13u1
libc6 2.41-12+deb13u6
libsqlite3-0 3.46.1-7+deb13u2
libssl3t64 3.5.10-1~deb13u1
openssl 3.5.10-1~deb13u1
FLOORS
SH

# The runtime needs no package manager, perl or tar. dpkg refuses to start without a tar on PATH,
# so it gets a temporary copy while it removes itself. The package database stays for scanners.
RUN set -eu; \
    dpkg --purge --force-depends --force-remove-essential perl-base; \
    dpkg --purge --force-depends apt; \
    mkdir /tmp/tools; \
    cp /usr/bin/tar /tmp/tools/tar; \
    dpkg --purge --force-depends --force-remove-essential tar; \
    PATH="/tmp/tools:$PATH" dpkg --purge --force-depends --force-remove-essential dpkg; \
    rm -rf /tmp/tools

# Guard: minimum versions of the Python libraries, exactly one copy of each, and none of the
# removed tools left over.
RUN python - <<'PY'
import re, shutil
from importlib.metadata import distributions
floor = {
    "anyio": "4.14.2",
    "certifi": "2026.10.18",
    "cryptography": "50.0.0",
    "pyasn1": "0.6.5",
    "pyjwt": "2.15.0",
    "urllib3": "2.8.0",
    "dulwich": "1.2.9",
    "filelock": "4.3.0",
    "idna": "3.15",
    "msgpack": "1.2.3",
    "requests": "2.33.0",
    "setuptools": "83.0.0",
    "werkzeug": "3.1.9",
}
have = {}
for d in distributions():
    have.setdefault(re.sub(r"[-_.]+", "-", d.metadata["Name"]).lower(), []).append(d.version)
key = lambda version: [int(n) for n in version.split(".")]
for name, least in floor.items():
    found = have.get(name, [])
    assert len(found) == 1 and key(found[0]) >= key(least), f"{name}: {found}, need {least}"
    print("ok", name, found[0])
for name in ("pip", "poetry", "virtualenv"):
    assert name not in have, f"{name} is still installed"
for tool in ("apt", "apt-get", "dpkg", "perl", "pip", "poetry", "tar", "virtualenv"):
    assert shutil.which(tool) is None, f"{tool} is still on PATH"
status = open("/var/lib/dpkg/status").read()
installed = re.findall(r"^Package: (\S+)$", status, re.M)
assert len(installed) > 50, "the package database is gone"
for name in ("apt", "dpkg", "perl-base", "tar"):
    assert name not in installed, f"{name} is still in the package database"
PY

USER 1001
# Guard: the language model loads and recognition works with these libraries.
RUN python -c 'from presidio_analyzer import AnalyzerEngine; r = AnalyzerEngine().analyze("John Smith wrote from Berlin", language="en"); assert any(x.entity_type == "PERSON" for x in r), r'
# Guard: the web application itself loads, as the runtime user, through the same gunicorn.
RUN gunicorn --check-config "app:create_app()"
