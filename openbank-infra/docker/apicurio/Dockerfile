# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Apicurio Registry 2.6.2.Final with the OS packages and the three Java libraries the
# stock image still ships vulnerable. Upstream 2.6.13.Final updates libgcc but still
# carries brotli-1.0.6-3.el8, netty 4.1.108.Final, avro 1.11.3 and kafka-clients
# 3.5.1 (CVE-2026-111108, CVE-2026-111115; fixed only in 4.2.2/4.3.2), so a tag bump
# is not the fix. The application stays 2.6.2.Final: 3.x reads a different
# configuration surface. The SQL-storage runner never loads the Kafka storage classes,
# so the 3.5.1 -> 4.3.2 client swap (Java 11 bytecode, image runs Java 17) only moves
# the bytes a scanner sees, not a code path this deployment executes.
#
# Bump = change APICURIO_VERSION and the digest together, then refresh jars.sha256
# if the replacement libraries move.

ARG APICURIO_VERSION=2.6.2.Final

FROM docker.io/apicurio/apicurio-registry-sql:2.6.2.Final@sha256:70c9cfd2dfbcb3899f2d754d0cbe1797a82fe0959ec0de8f7c0374e961b02ec5 AS upstream

FROM docker.io/library/python:3.12-alpine@sha256:3ed2b2d6f92e4b4fce1ae0ea0e6759f05799626387ec288962e947565ab7d3dc AS rewrite
COPY jars.sha256 fetch_jars.py rewrite_manifest.py /tmp/
COPY --from=upstream /deployments/apicurio-registry-storage-sql-2.6.2.Final-runner.jar /tmp/runner.jar
RUN set -eu; \
    python /tmp/fetch_jars.py /tmp/jars.sha256 /tmp/lib; \
    python /tmp/rewrite_manifest.py /tmp/runner.jar /tmp/runner-patched.jar

FROM docker.io/apicurio/apicurio-registry-sql:2.6.2.Final@sha256:70c9cfd2dfbcb3899f2d754d0cbe1797a82fe0959ec0de8f7c0374e961b02ec5
USER 0
COPY --from=rewrite /tmp/lib/ /tmp/patched-lib/
COPY --from=rewrite /tmp/runner-patched.jar /deployments/apicurio-registry-storage-sql-2.6.2.Final-runner.jar
RUN set -eu; \
    rm -f /deployments/lib/io.netty.netty-*-4.1.108.Final.jar /deployments/lib/org.apache.avro.avro-1.11.3.jar \
      /deployments/lib/org.apache.kafka.kafka-clients-3.5.1.jar; \
    for jar in /tmp/patched-lib/netty-*.jar; do \
      cp "$jar" "/deployments/lib/io.netty.$(basename "$jar")"; \
    done; \
    cp /tmp/patched-lib/avro-1.11.4.jar /deployments/lib/org.apache.avro.avro-1.11.4.jar; \
    cp /tmp/patched-lib/kafka-clients-4.3.2.jar /deployments/lib/org.apache.kafka.kafka-clients-4.3.2.jar; \
    rm -rf /tmp/patched-lib; \
    microdnf -y update; \
    microdnf clean all; \
    rpm -q brotli libgcc libstdc++; \
    test ! -e /deployments/lib/io.netty.netty-handler-4.1.108.Final.jar; \
    test -e /deployments/lib/io.netty.netty-handler-4.1.137.Final.jar; \
    test -e /deployments/lib/org.apache.avro.avro-1.11.4.jar; \
    test ! -e /deployments/lib/org.apache.kafka.kafka-clients-3.5.1.jar; \
    test -e /deployments/lib/org.apache.kafka.kafka-clients-4.3.2.jar
USER 1001
