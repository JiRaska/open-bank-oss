# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Presidio analyzer with current Debian packages and library versions. Application code and
# models are upstream's, unchanged; 2.2.362 is the newest release in the upstream registry.
#
# Bump = change PRESIDIO_VERSION and the digest together, then delete every line of
# requirements.txt that the new base already satisfies.

ARG PRESIDIO_VERSION=2.2.362

FROM mcr.microsoft.com/presidio-analyzer:${PRESIDIO_VERSION}@sha256:286e3fa7f3a7426e775e8564fe1870f1ba8f999d3ab8bbb8cc46a44355d9d6e9

# Build steps only; the image ends as the unprivileged user below.
# nosemgrep: dockerfile-root-user
USER root
COPY requirements.txt /tmp/requirements.txt
RUN set -eu; \
    apt-get update; \
    apt-get -y upgrade; \
    rm -rf /var/lib/apt/lists/* /var/cache/apt/*; \
    python -m pip install -q --root-user-action=ignore --no-cache-dir --no-deps \
      --only-binary=:all: --require-hashes -r /tmp/requirements.txt; \
    python -m pip check; \
    rm /tmp/requirements.txt

USER 1001
# Guard: the language model loads and recognition works with these libraries.
RUN python -c 'from presidio_analyzer import AnalyzerEngine; r = AnalyzerEngine().analyze("John Smith wrote from Berlin", language="en"); assert any(x.entity_type == "PERSON" for x in r), r'
