# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Pyrra built from its release commit with a current Go toolchain and module versions. Upstream
# builds a release once; a Go binary only gets a newer standard library by being rebuilt.
#
# Bump = change PYRRA_VERSION and PYRRA_COMMIT together, then drop every module below that the
# new release already requires at that version or newer. github.com/prometheus/prometheus stays at
# upstream's version: v0.311 removed a parser function this release calls.

ARG PYRRA_VERSION=v0.10.2

FROM docker.io/library/node:24.24.0-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f AS source
ARG PYRRA_COMMIT=62d8d856165f83fadd19b0d6f953290f0940803a
RUN apk add --no-cache git
WORKDIR /src
RUN git init -q && git fetch -q --depth 1 https://github.com/pyrra-dev/pyrra.git "$PYRRA_COMMIT" \
 && git checkout -q FETCH_HEAD && test "$(git rev-parse HEAD)" = "$PYRRA_COMMIT"
RUN cd ui && npm ci --ignore-scripts --no-audit --no-fund && npm run build

FROM docker.io/library/golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
ARG PYRRA_VERSION
COPY --from=source /src /src
WORKDIR /src
RUN go get github.com/go-chi/chi/v5@v5.3.0 github.com/go-openapi/swag/yamlutils@v0.27.1 \
      go.opentelemetry.io/otel@v1.42.0 golang.org/x/net@v0.60.0 golang.org/x/text@v0.42.0 \
 && go mod tidy \
 && CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X main.version=${PYRRA_VERSION#v}" -o /pyrra .

FROM docker.io/library/alpine:3.23@sha256:469c9ea410b9215eaee7976ba6c0639039b444be8e5d638f7abbada189971eb2
RUN apk upgrade --no-cache
COPY --from=build /pyrra /usr/bin/pyrra
USER 65533
# Guard: the binary runs on this base.
RUN /usr/bin/pyrra --help > /dev/null
ENTRYPOINT ["/usr/bin/pyrra"]
