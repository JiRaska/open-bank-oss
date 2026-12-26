# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Kafka broker image for the Strimzi operator: the upstream image without Cruise
# Control. No Kafka resource here declares `spec.cruiseControl`, so the image does
# not carry it. A cluster that needs Cruise Control must use the upstream image.
#
# The tag names both versions because Strimzi publishes one image per pair, and the
# operator only runs broker images of its own release.
#
# Bump = change STRIMZI_KAFKA_VERSION, the tag and the digest together.

ARG STRIMZI_KAFKA_VERSION=1.4.0-kafka-4.3.2

FROM quay.io/strimzi/kafka:1.4.0-kafka-4.3.2@sha256:a6510260e8b84b20c240a6bf5c3f0c16649b1234623aa7b7b7d14a1e0b3f97c3
ARG STRIMZI_KAFKA_VERSION
USER 0
# The checks hold the ARG to the real content.
RUN set -eu; \
    rm -rf /opt/cruise-control; \
    test "${STRIMZI_KAFKA_VERSION}" = "${STRIMZI_VERSION}-kafka-${KAFKA_VERSION}"; \
    test -e "/opt/kafka/libs/kafka-clients-${KAFKA_VERSION}.jar"; \
    set -- /opt/kafka/libs/kafka-clients-*.jar; \
    test "$#" -eq 1
USER 1001
