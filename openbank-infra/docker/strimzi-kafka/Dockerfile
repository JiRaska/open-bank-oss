# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Kafka broker image for the Strimzi operator, based on the upstream image:
#   - without Cruise Control: no Kafka resource here declares `spec.cruiseControl`.
#     A cluster that needs it must use the upstream image;
#   - with kafka_exporter rebuilt on a current Go toolchain and current modules;
#   - with current guava, and Sova on the same snappy and lz4 builds as the broker;
#   - without operating system packages that no process in this image uses.
#
# The tag names both versions because Strimzi publishes one image per pair, and the
# operator only runs broker images of its own release.
#
# Bump = change STRIMZI_KAFKA_VERSION, the upstream tag and the digest together, then
# drop each replacement below that upstream has caught up with. The checks fail when a
# file they replace is no longer there.

ARG STRIMZI_KAFKA_VERSION=1.4.0-kafka-4.3.2

FROM docker.io/library/golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS exporter
ARG EXPORTER_VERSION=1.12.0
ENV CGO_ENABLED=0 GOFLAGS=-mod=mod
WORKDIR /src
# The module proxy and checksum database authenticate the source and every module.
RUN set -eu; \
    go mod download "github.com/danielqsj/kafka_exporter@v${EXPORTER_VERSION}"; \
    cp -r "$(go env GOMODCACHE)/github.com/danielqsj/kafka_exporter@v${EXPORTER_VERSION}/." .; \
    chmod -R u+w .; \
    go get github.com/IBM/sarama@v1.61.0 golang.org/x/net@v0.64.0 github.com/klauspost/compress@v1.20.2; \
    go build -trimpath -tags netgo -ldflags "-s -w -X main.version=${EXPORTER_VERSION}" -o /out/kafka_exporter .; \
    go version -m /out/kafka_exporter | grep -E 'go1\.27\.5|x/net|klauspost/compress|sarama'

FROM docker.io/library/golang:1.27.5-alpine@sha256:8a75a689dd0c842764e6df05ff6d8a06fd2c2824f3668352f747bef28e6b39fa AS jars
RUN set -eu; \
    mkdir /jars; cd /jars; \
    wget -q https://repo1.maven.org/maven2/com/google/guava/guava/33.7.2-jre/guava-33.7.2-jre.jar; \
    echo "b530942257fb935f8b2cfaa5f8eb5bd59c555fd8e8d01b8ce98912e077ea606c  guava-33.7.2-jre.jar" | sha256sum -c -; \
    chmod 0644 guava-33.7.2-jre.jar

# The upstream image has no working rpm, so its file system is edited from a UBI stage
# of the same release and copied out whole.
FROM quay.io/strimzi/kafka:1.4.0-kafka-4.3.2@sha256:a6510260e8b84b20c240a6bf5c3f0c16649b1234623aa7b7b7d14a1e0b3f97c3 AS upstream

FROM registry.access.redhat.com/ubi9/ubi-minimal:9.9@sha256:66d1fdeeb28ccb47a769750494fddba2b23ddbca7dc3958f67ede3ff1d501b3d AS rootfs
ARG STRIMZI_KAFKA_VERSION
COPY --from=upstream / /rootfs/
COPY --from=jars /jars/guava-33.7.2-jre.jar /rootfs/opt/kafka/libs/
COPY --from=exporter --chmod=0755 /out/kafka_exporter /rootfs/opt/kafka-exporter/kafka_exporter
SHELL ["/bin/bash", "-euo", "pipefail", "-c"]
RUN cd /rootfs/opt; \
    rm -r cruise-control; \
    rm kafka/libs/guava-33.5.0-android.jar; \
    rm sova/libs/org.xerial.snappy.snappy-java-1.1.10.7.jar sova/libs/at.yawk.lz4.lz4-java-1.11.2.jar; \
    cp kafka/libs/snappy-java-1.1.10.11.jar sova/libs/org.xerial.snappy.snappy-java-1.1.10.11.jar; \
    cp kafka/libs/lz4-java-1.11.4.jar sova/libs/at.yawk.lz4.lz4-java-1.11.4.jar; \
    test -e "kafka/libs/kafka-clients-${STRIMZI_KAFKA_VERSION##*-}.jar"
# The upstream image lags behind the UBI repositories, so its packages are brought up to
# date here. The second run fails the build if an update was left out.
RUN update() { microdnf -y --installroot=/rootfs --releasever=9 --config=/etc/dnf/dnf.conf --noplugins \
      --setopt=reposdir=/etc/yum.repos.d --setopt=varsdir=/etc/dnf/vars --setopt=cachedir=/tmp/dnf --setopt=install_weak_deps=0 \
      --setopt=tsflags=nodocs update; }; \
    test -n "$(rpm --root /rootfs -q --qf '%{VERSION}' glibc)"; \
    update; \
    update | tee /tmp/second; \
    grep -q 'Nothing to do' /tmp/second; \
    rpm --root /rootfs -q glibc expat shadow-utils krb5-libs openssl-libs; \
    rm -rf /tmp/dnf /rootfs/var/cache/dnf /rootfs/var/cache/yum
RUN rpm --root /rootfs -qa --qf '%{NAME}\n' | sort -u > /tmp/before; \
    test "$(wc -l < /tmp/before)" -gt 50; \
    printf '%s\n' tar cracklib cracklib-dicts dbus dbus-broker dbus-common dbus-libs \
      systemd systemd-libs systemd-pam systemd-rpm-macros pam \
      util-linux util-linux-core libsmartcols libmount libblkid libfdisk libuuid \
      cups-libs avahi-libs alsa-lib | sort > /tmp/unused; \
    comm -12 /tmp/before /tmp/unused > /tmp/remove; \
    test -s /tmp/remove; \
    echo "removing: $(tr '\n' ' ' < /tmp/remove)"; \
    xargs rpm --root /rootfs -e --nodeps --noscripts < /tmp/remove; \
    rpm --root /rootfs -qa --qf '%{NAME}\n' | sort -u > /tmp/after; \
    test -z "$(comm -12 /tmp/after /tmp/unused)"; \
    test ! -e /rootfs/usr/bin/tar; \
    echo "remaining: $(tr '\n' ' ' < /tmp/after)"

FROM scratch
COPY --from=rootfs /rootfs/ /
# The environment of the upstream image, which a copied file system does not carry.
ENV PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    JAVA_HOME=/usr/lib/jvm/jre-25 \
    KAFKA_HOME=/opt/kafka \
    KAFKA_VERSION=4.3.2 \
    STRIMZI_VERSION=1.4.0 \
    KAFKA_EXPORTER_HOME=/opt/kafka-exporter \
    SOVA_HOME=/opt/sova \
    JMX_EXPORTER_HOME=/opt/prometheus-jmx-exporter
WORKDIR /opt/kafka
CMD ["/bin/sh"]
ARG STRIMZI_KAFKA_VERSION
RUN test "${STRIMZI_KAFKA_VERSION}" = "${STRIMZI_VERSION}-kafka-${KAFKA_VERSION}"
USER 1001
# The runtime user must still be able to start every program this image is used for.
RUN set -eu; \
    java -version; \
    /opt/kafka/bin/kafka-topics.sh --version; \
    /opt/kafka-exporter/kafka_exporter --version; \
    /usr/bin/tini --version; \
    export LOG_DIR=/tmp/check; \
    sed 's#^log.dirs=.*#log.dirs=/tmp/check/data#' /opt/kafka/config/server.properties > /tmp/check.properties; \
    /opt/kafka/bin/kafka-storage.sh format --standalone -t "$(/opt/kafka/bin/kafka-storage.sh random-uuid)" -c /tmp/check.properties; \
    /opt/kafka/bin/kafka-server-start.sh /tmp/check.properties >/tmp/check.log 2>&1 & \
    broker=$!; ok=0; \
    for _ in $(seq 1 30); do \
      if /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --create --if-not-exists --topic check; then ok=1; break; fi; \
      sleep 2; \
    done; \
    kill "$broker" || true; wait "$broker" || true; \
    if [ "$ok" != 1 ]; then tail -50 /tmp/check.log; exit 1; fi; \
    rm -rf /tmp/check /tmp/check.properties /tmp/check.log
