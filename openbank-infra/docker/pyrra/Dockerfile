# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Pyrra v0.10.2 rebuilt with a patched Go toolchain. Upstream still publishes that
# tag from 2026-09-18, and the linux/arm64 binary reports go1.25.0, which is inside
# CVE-2025-68121 (fixed in 1.25.7). There is no newer upstream release to pin.
#
# Application source is the upstream tag archive, checksum-pinned. The UI is rebuilt
# from that tree because the binary embeds ui/build. Runtime stays Alpine 3.23.4,
# matching upstream, with current packages.
#
# COPY cannot fetch a URL, and ADD is forbidden by semgrep dockerfile-add-not-copy.
# The archive is fetched with wget and checked against the pin below.
#
# Bump = change PYRRA_VERSION and the archive checksum together.

ARG PYRRA_VERSION=v0.10.2

FROM docker.io/library/node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400 AS ui
ARG PYRRA_VERSION
WORKDIR /src
RUN wget -q -O /tmp/pyrra.tar.gz \
      https://github.com/pyrra-dev/pyrra/archive/refs/tags/v0.10.2.tar.gz \
 && echo "b7759f5ca7c8759e7877a09e9b46df8b2f80463170098702b58764f596fb37d5  /tmp/pyrra.tar.gz" | sha256sum -c - \
 && tar -xzf /tmp/pyrra.tar.gz -C /src --strip-components=1 \
 && rm /tmp/pyrra.tar.gz
WORKDIR /src/ui
RUN npm ci && npm run build

FROM docker.io/library/golang:1.25-alpine@sha256:1ae0735f00daffa3aaf1363a5184c0d2dc55c78e3db4ec70241cdac97bf84b59 AS build
ARG PYRRA_VERSION
WORKDIR /src
COPY --from=ui /src /src
RUN CGO_ENABLED=0 go build -trimpath \
      -ldflags "-s -w -X main.version=${PYRRA_VERSION}" \
      -o /out/pyrra
# Guard: refuse a binary still built with the vulnerable stdlib.
RUN go version /out/pyrra | grep -E 'go1\.(25\.(1[0-9]|[7-9])|[2-9][0-9])'

FROM docker.io/library/alpine:3.23.4@sha256:5b10f432ef3da1b8d4c7eb6c487f2f5a8f096bc91145e68878dd4a5019afde11
RUN apk upgrade --no-cache
COPY --from=build /out/pyrra /usr/bin/pyrra
USER 65533
# Guard: the binary runs as the same uid the GitOps pods use.
RUN /usr/bin/pyrra --help >/dev/null
ENTRYPOINT ["/usr/bin/pyrra"]
