# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# ingress-nginx controller with current Alpine packages. The upstream project is archived
# (ADR-0324), so its image never takes a package update again; this rebuild does, until the last
# host moves to Envoy Gateway and the controller is removed. Only distribution packages change:
# the controller, the nginx build and its modules are upstream's, byte for byte.

ARG INGRESS_NGINX_VERSION=v1.15.1

FROM registry.k8s.io/ingress-nginx/controller:${INGRESS_NGINX_VERSION}@sha256:594ceea76b01c592858f803f9ff4d2cb40542cae2060410b2c95f75907d659e1

# Build steps only; the image ends as the unprivileged user below.
# nosemgrep: dockerfile-root-user
USER root
RUN apk upgrade --no-cache

# Guard: a package update must not leave nginx or a dynamic module with an unresolved library.
# ldd exits 0 for a module whose nginx symbols are missing by design, so match the library line.
RUN set -eu; \
    /usr/bin/nginx -V 2>&1 | head -n 1; \
    find /etc/nginx/modules /usr/local/lib -name '*.so*' -type f > /tmp/libs; \
    test -s /tmp/libs; \
    while read -r f; do \
      if ldd "$f" 2>&1 | grep -E 'Error loading shared library'; then echo "broken: $f"; exit 1; fi; \
    done < /tmp/libs; \
    rm /tmp/libs

USER www-data
