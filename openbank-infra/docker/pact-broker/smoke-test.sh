#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# Exercise the inherited broker entrypoint on an isolated network with a fresh
# PostgreSQL database. No published ports, external services or persistent data.
set -euo pipefail

image=${1:?pass the locally built Pact Broker image}
postgres=postgres:18.6-alpine@sha256:9ba53c7d41ea093baf5c1ba635ba5434c4f979880527d49bb7d9237d3193085b
network="pact-smoke-$(openssl rand -hex 8)"
db=
broker=
status=0
docker network create --internal "$network" >/dev/null
trap '
    status=$?
    if [[ -n "$broker" ]]; then docker rm -fv "$broker" >/dev/null || status=1; fi
    if [[ -n "$db" ]]; then docker rm -fv "$db" >/dev/null || status=1; fi
    docker network rm "$network" >/dev/null || status=1
    exit "$status"
' EXIT

export POSTGRES_PASSWORD
POSTGRES_PASSWORD="$(openssl rand -hex 24)"
db="$(docker run -d --network "$network" --network-alias db --tmpfs /var/lib/postgresql \
    -e POSTGRES_PASSWORD "$postgres")"
for _ in {1..60}; do
    if docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
    sleep 1
done
docker exec "$db" pg_isready -h 127.0.0.1 -U postgres

export PACT_BROKER_DATABASE_PASSWORD="$POSTGRES_PASSWORD"
broker="$(docker run -d --network "$network" --user 100 --cap-drop ALL --security-opt no-new-privileges \
    -e PACT_BROKER_DATABASE_ADAPTER=postgres -e PACT_BROKER_DATABASE_HOST=db \
    -e PACT_BROKER_DATABASE_NAME=postgres -e PACT_BROKER_DATABASE_USERNAME=postgres \
    -e PACT_BROKER_DATABASE_PASSWORD -e PACT_BROKER_SEED_EXAMPLE_DATA=false \
    -e PACT_BROKER_PUBLIC_HEARTBEAT=true -e PACT_BROKER_PORT=9292 "$image")"
for _ in {1..90}; do
    if [[ "$(docker inspect -f '{{.State.Running}}' "$broker")" != true ]]; then break; fi
    if docker exec "$broker" ruby -rnet/http -e '
      http = Net::HTTP.new("127.0.0.1", 9292, nil)
      http.open_timeout = http.read_timeout = 2
      exit(http.get("/diagnostic/status/heartbeat").code == "200" && http.get("/").code == "200")
    ' 2>/dev/null; then
        echo "Pact Broker responded to its heartbeat and API root"
        exit 0
    fi
    sleep 1
done

echo "Pact Broker did not become ready" >&2
exit 1
