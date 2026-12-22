# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Presidio anonymizer with current Debian packages and library versions. Application code and
# models are upstream's, unchanged; 2.2.362 is the newest release in the upstream registry.
#
# Bump = change PRESIDIO_VERSION and the digest together, then delete every line of
# requirements.txt that the new base already satisfies.

ARG PRESIDIO_VERSION=2.2.362

FROM mcr.microsoft.com/presidio-anonymizer:${PRESIDIO_VERSION}@sha256:a10a12a2a613d13cf29d3ad3641e3258444dd8c90403dd644a0a114c472c2483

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
# Guard: an anonymization runs with these libraries.
RUN python -c 'from presidio_anonymizer import AnonymizerEngine; from presidio_anonymizer.entities import RecognizerResult as R; t = AnonymizerEngine().anonymize("John wrote", [R("PERSON", 0, 4, 1.0)]).text; assert t == "<PERSON> wrote", t'
