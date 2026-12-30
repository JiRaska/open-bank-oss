# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# GlitchTip (ADR-0075) with current Debian packages and library versions. Application code is
# upstream's, unchanged. Upstream publishes no rebuilds of a released version, so the libraries
# it froze are refreshed here.
#
# Bump = change GLITCHTIP_VERSION and the digest together, then delete every line of
# requirements.txt that the new base already satisfies. 6.2.5+ and 7.x migrate the database: that is a
# separate, planned change, not a bump of this file.
#
# uWSGI and libxml2 are removed. The pod runs Granian (bin/run-all-in-one.sh), nothing else in the
# image links libxml2, and a package that is not there needs no patching.

ARG GLITCHTIP_VERSION=6.2.3

FROM docker.io/glitchtip/glitchtip:${GLITCHTIP_VERSION}@sha256:95e0e2d6b1bc18446902ae0cb47910cc55d7c0d6756ee901b0cd8dce9f8ef5a9

# Build steps only; the image ends as the unprivileged user below.
# nosemgrep: dockerfile-root-user
USER root
COPY requirements.txt /tmp/requirements.txt
RUN set -eu; \
    apt-get update; \
    apt-get -y upgrade; \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends tzdata; \
    python -m pip uninstall -q -y --root-user-action=ignore uWSGI; \
    apt-get -y purge libxml2; \
    rm -rf /var/lib/apt/lists/* /var/cache/apt/*; \
    python -m pip install -q --root-user-action=ignore --no-cache-dir --no-deps \
      --only-binary=:all: --require-hashes -r /tmp/requirements.txt; \
    python -m pip check; \
    python -m pip uninstall -q -y --root-user-action=ignore pip; \
    rm /tmp/requirements.txt

USER app:app
# Guard: the application starts with these libraries, and no binary lost a shared library.
RUN set -eu; \
    python -c 'from zoneinfo import ZoneInfo; ZoneInfo("UTC")'; \
    SECRET_KEY=build python -c 'import os, django; os.environ["DJANGO_SETTINGS_MODULE"] = "glitchtip.settings"; django.setup(); import glitchtip.asgi'; \
    find /usr/local/lib/python3.14/site-packages -name '*.so' -exec ldd {} + 2>/dev/null > /tmp/ldd; \
    if grep 'not found' /tmp/ldd; then exit 1; fi; \
    rm /tmp/ldd
