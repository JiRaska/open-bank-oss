# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Pyrra v0.10.2, the newest upstream release, rebuilt with a current Go toolchain, current Go
# modules and current Alpine packages.
#
# Application source is the upstream tag archive, vendored and checksum-pinned so the
# image build does not depend on GitHub being reachable. go.mod and go.sum next to this file
# replace the ones in the archive. The source has one mechanical change, made in the build stage:
# the Prometheus library moved two parser functions onto a parser object. The UI is rebuilt from
# that tree because the binary embeds ui/build.
#
# Bump = change PYRRA_VERSION, the vendored archive, and the checksum together, then take
# go.mod and go.sum from the new archive and raise what is still older than the floors below.

ARG PYRRA_VERSION=v0.10.2

FROM docker.io/library/node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400 AS ui
ARG PYRRA_VERSION
WORKDIR /src
COPY pyrra-v0.10.2.tar.gz /tmp/pyrra.tar.gz
RUN echo "b7759f5ca7c8759e7877a09e9b46df8b2f80463170098702b58764f596fb37d5  /tmp/pyrra.tar.gz" | sha256sum -c - \
 && tar -xzf /tmp/pyrra.tar.gz -C /src --strip-components=1 \
 && rm /tmp/pyrra.tar.gz
WORKDIR /src/ui
RUN npm ci && npm run build

FROM docker.io/library/golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS build
ARG PYRRA_VERSION
WORKDIR /src
COPY --from=ui /src /src
COPY go.mod go.sum /src/
# Prometheus 0.311 removed the package functions ParseExpr and ParseMetricSelector. Call the same
# functions on a parser with default options. The count fails the build when a new archive has more
# or fewer calls, so a bump gets a fresh look here.
RUN set -eu; \
    find . -name '*.go' | xargs sed -i -E \
      's/([^.A-Za-z0-9_])parser\.(ParseExpr|ParseMetricSelector)\(/\1parser.NewParser(parser.Options{}).\2(/g'; \
    calls=$(find . -name '*.go' | xargs cat | grep -c 'parser\.NewParser(parser\.Options{})\.'); \
    [ "$calls" = 65 ] || { echo "expected 65 parser calls, found $calls" >&2; exit 1; }
RUN CGO_ENABLED=0 GOTOOLCHAIN=local go build -mod=readonly -trimpath \
      -ldflags "-s -w -X main.version=${PYRRA_VERSION}" \
      -o /out/pyrra
# Guard: minimum versions of the toolchain and modules, read from the built binary. A rebuild may
# only be newer. A module that is missing from the binary fails too.
RUN <<'SH'
set -eu
go version -m /out/pyrra > /tmp/built
awk 'NR == 1 { sub(/^go/, "", $NF); print "go", $NF } $1 == "dep" { print $2, substr($3, 2) }' /tmp/built > /tmp/have
while read -r name least; do
  have=$(awk -v n="$name" '$1 == n { print $2 }' /tmp/have)
  if [ -z "$have" ] || [ "$(printf '%s\n%s\n' "$least" "$have" | sort -V | head -n 1)" != "$least" ]; then
    echo "$name: '$have' is older than $least" >&2
    exit 1
  fi
  echo "ok $name $have"
done <<'FLOORS'
go 1.27.5
github.com/go-chi/chi/v5 5.4.0
github.com/go-openapi/swag/yamlutils 0.27.1
github.com/prometheus/prometheus 0.311.3
go.opentelemetry.io/otel 1.47.0
go.opentelemetry.io/otel/trace 1.47.0
golang.org/x/net 0.64.0
golang.org/x/text 0.44.0
FLOORS
SH

FROM docker.io/library/alpine:3.23.8@sha256:469c9ea410b9215eaee7976ba6c0639039b444be8e5d638f7abbada189971eb2
RUN apk upgrade --no-cache
# Guard: the same rule for the Alpine packages, read from the installed database.
RUN <<'SH'
set -eu
while read -r name least; do
  have=$(awk -v n="$name" '/^P:/ { p = substr($0, 3) } /^V:/ && p == n { print substr($0, 3) }' /lib/apk/db/installed)
  if [ -z "$have" ] || [ "$(printf '%s\n%s\n' "$least" "$have" | sort -V | head -n 1)" != "$least" ]; then
    echo "$name: '$have' is older than $least" >&2
    exit 1
  fi
  echo "ok $name $have"
done <<'FLOORS'
apk-tools 3.0.15-r0
libapk 3.0.15-r0
busybox 1.37.0-r34
ca-certificates-bundle 20261020-r0
libcrypto3 3.5.10-r0
libssl3 3.5.10-r0
musl 1.2.5-r25
musl-utils 1.2.5-r25
zlib 1.4-r0
FLOORS
SH
COPY --from=build /out/pyrra /usr/bin/pyrra
USER 65533
# Guard: the binary runs as the same uid the GitOps pods use.
RUN /usr/bin/pyrra --help >/dev/null
ENTRYPOINT ["/usr/bin/pyrra"]
