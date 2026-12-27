# syntax=docker/dockerfile:1
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Apicurio Registry 3.4.1 with four current Java libraries: kafka-clients, guava,
# failureaccess and org.json. This deployment uses SQL storage, so the Kafka client
# is on the class path but not used.
#
# guava, failureaccess and org.json keep the upstream file names, because the Quarkus
# class index refers to them; the version inside each jar is the real one.
# kafka-clients adds packages, so its index entry is rewritten (rewrite_index.py).
#
# Bump = change APICURIO_VERSION, the tag and the digest together, then drop each
# replacement that upstream has caught up with. The build fails when a file it
# replaces is no longer there.

ARG APICURIO_VERSION=3.4.1

FROM docker.io/apicurio/apicurio-registry:3.4.1@sha256:b60915d376d026340cb677286017e4f1df9351a3e4f95acbe63e0d43ab7dd962 AS upstream

FROM docker.io/library/python:3.12-alpine@sha256:3ed2b2d6f92e4b4fce1ae0ea0e6759f05799626387ec288962e947565ab7d3dc AS libraries
RUN set -eu; \
    mkdir /new; \
    fetch() { wget -q -O "/new/$3" "https://repo1.maven.org/maven2/$2"; echo "$1  /new/$3" | sha256sum -c -; }; \
    fetch edaf0818414a61a98d1d2e58d6966be8c9f780cef6ded2ffbab10dd841b2bfb8 \
      org/apache/kafka/kafka-clients/4.3.2/kafka-clients-4.3.2.jar \
      org.apache.kafka.kafka-clients-4.3.2.jar; \
    fetch b530942257fb935f8b2cfaa5f8eb5bd59c555fd8e8d01b8ce98912e077ea606c \
      com/google/guava/guava/33.7.2-jre/guava-33.7.2-jre.jar \
      com.google.guava.guava-33.5.0-jre.jar; \
    fetch cbfc3906b19b8f55dd7cfd6dfe0aa4532e834250d7f080bd8d211a3e246b59cb \
      com/google/guava/failureaccess/1.0.3/failureaccess-1.0.3.jar \
      com.google.guava.failureaccess-1.0.1.jar; \
    fetch c243f45f9590c12694a4142ed3f07fc70dfb71e4daebd05ae234bf92a2da92a6 \
      org/json/json/20260719/json-20260719.jar \
      org.json.json-20250517.jar
COPY rewrite_index.py /tmp/
COPY --from=upstream /deployments/ /deployments/
RUN set -eu; \
    cd /deployments/lib/main; \
    for jar in com.google.guava.guava-33.5.0-jre.jar com.google.guava.failureaccess-1.0.1.jar org.json.json-20250517.jar; do \
      test -e "$jar"; cp "/new/$jar" "$jar"; \
    done; \
    rm org.apache.kafka.kafka-clients-3.9.2.jar; \
    cp /new/org.apache.kafka.kafka-clients-4.3.2.jar .; \
    cd /deployments; \
    python /tmp/rewrite_index.py quarkus/quarkus-application.dat \
      lib/main/org.apache.kafka.kafka-clients-3.9.2.jar lib/main/org.apache.kafka.kafka-clients-4.3.2.jar \
      lib/main/org.apache.kafka.kafka-clients-4.3.2.jar /tmp/index; \
    cp /tmp/index quarkus/quarkus-application.dat; \
    sed -i 's/^org.apache.kafka:kafka-clients::jar:3.9.2$/org.apache.kafka:kafka-clients::jar:4.3.2/' quarkus-app-dependencies.txt; \
    if grep -a -l 'kafka-clients.*3\.9\.2' quarkus/quarkus-application.dat quarkus-app-dependencies.txt; then exit 1; fi; \
    chmod -R ug=rwX /deployments

FROM docker.io/apicurio/apicurio-registry:3.4.1@sha256:b60915d376d026340cb677286017e4f1df9351a3e4f95acbe63e0d43ab7dd962
USER 0
RUN rm -rf /deployments
COPY --from=libraries --chown=1001:0 /deployments/ /deployments/
USER 1001
# Start the registry on its embedded database, so a wrong class index fails the build
# and not a rollout.
RUN set -eu; \
    APICURIO_STORAGE_KIND=sql APICURIO_STORAGE_SQL_KIND=h2 \
      java -jar /deployments/quarkus-run.jar >/tmp/registry.log 2>&1 & \
    registry=$!; ok=0; \
    for _ in $(seq 1 60); do \
      if curl -fsS http://localhost:9000/health/ready >/dev/null 2>&1 \
        && curl -fsS http://localhost:8080/apis/registry/v3/system/info; then ok=1; break; fi; \
      sleep 2; \
    done; \
    kill "$registry" || true; wait "$registry" || true; \
    if [ "$ok" != 1 ]; then tail -80 /tmp/registry.log; exit 1; fi; \
    if grep -E 'ClassNotFoundException|NoClassDefFoundError' /tmp/registry.log; then exit 1; fi; \
    rm -f /tmp/registry.log
