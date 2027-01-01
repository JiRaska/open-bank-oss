# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

# MobSF copies a precompiled iOS icon converter into its Python image. The Go
# standard library is linked into that helper, so rebuild it from source.
ARG MOBSF_VERSION=v4.7.1

FROM --platform=$BUILDPLATFORM docker.io/library/golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS converter
ARG TARGETARCH
ARG CGBI_REVISION=8ad4fb5c23e46a200ae1b06793528969dd43abef
WORKDIR /src
ADD --checksum=sha256:42afe5a759794ff390e7eeef6537d5c7b528b80d38166c0a4ab709ee90aec250 https://codeload.github.com/poolqa/CgbiPngFix/tar.gz/${CGBI_REVISION} /tmp/cgbi.tar.gz
RUN <<'SH'
set -eu
tar -xzf /tmp/cgbi.tar.gz --strip-components=1
mkdir /out
binary="/out/CgbiPngFix_${TARGETARCH}"
CGO_ENABLED=0 GOOS=linux GOARCH="$TARGETARCH" GOTOOLCHAIN=local \
    go build -mod=readonly -trimpath -o "$binary" .
cp LICENSE /out/LICENSE
version=$(go version -m "$binary" | awk 'NR == 1 {sub(/^go/, "", $2); print $2}')
case "$version" in
    *[!0-9.]*|'') echo "Expected a stable Go toolchain, got: $version" >&2; exit 1 ;;
esac
test "$(printf '%s\n' 1.25.7 "$version" | sort -V | head -n1)" = 1.25.7
SH

FROM docker.io/opensecurity/mobile-security-framework-mobsf:${MOBSF_VERSION}@sha256:1b45341273da0e3e520a979903b5c75a5814d165e31e3093fe20540ae70dec96
ARG TARGETARCH
# MobSF's StaticAnalyzer/views/ios/icon_analysis.py selects the suffix by platform.
# Keep the native Linux helper and its BSD license. The other targets are unused here.
# nosemgrep: dockerfile-root-user
USER root
RUN --mount=from=converter,source=/out,target=/out <<'SH'
set -eu
cd /home/mobsf/Mobile-Security-Framework-MobSF/mobsf/StaticAnalyzer/tools/ios/CgbiPngFix
test -f "CgbiPngFix_${TARGETARCH}"
rm CgbiPngFix.exe CgbiPngFix_amd64 CgbiPngFix_arm64
install -m 0755 "/out/CgbiPngFix_${TARGETARCH}" .
install -m 0644 /out/LICENSE .
SH
USER mobsf
RUN --mount=type=bind,source=test-icon.py,target=/tmp/test-icon.py python3 /tmp/test-icon.py
