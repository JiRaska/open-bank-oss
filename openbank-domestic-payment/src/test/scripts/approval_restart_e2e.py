# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Run the domestic-payment restart proof against disposable local infrastructure.

Manual harness: no CI job runs it, so a green build is not evidence of restart or failover.
"""

import argparse
import base64
import contextlib
import datetime
import json
import os
import re
import select
import shutil
import signal
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import yaml
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

IMAGES = {
    "postgres": "postgres@sha256:9ba53c7d41ea093baf5c1ba635ba5434c4f979880527d49bb7d9237d3193085b",
    "valkey": "valkey/valkey@sha256:0fb712c464b1bc0182228ea27a0b17e72c6ee858ddf2bdfbc198a603f4782698",
    "kafka": "redpandadata/redpanda@sha256:da0e105339d4f0ae6b493f1e027843ea6dea199183a444235555efc2b816f941",
    "temporal": "temporalio/temporal@sha256:cf86707827fac99e4d1c4a47dc11b105382d796199c7bd41fb3213fb0471628e",
}
ROOT = Path(__file__).resolve().parents[4]
RUNNER = ROOT / "openbank-domestic-payment/build/quarkus-app/quarkus-run.jar"
BUNDLE = ROOT / "openbank-infra/gitops/components/payments/domestic-payment-opa-bundle.yaml"
ISSUER = "https://synthetic.example.invalid/domestic-restart-proof"
AUDIENCE = "domestic-restart-proof"
NS = "openbank-payments"
DB = "domestic_proof"
PAYMENTS = "/api/v1/domestic-payments"
CREATED = "domestic.payment.created"
STATUS_CHANGED = "domestic.payment.status-changed"


def local_docker():
    endpoint = os.environ.get("DOCKER_HOST") or subprocess.check_output(
        ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], text=True
    ).strip()
    if not endpoint.startswith("unix:///") or "\n" in endpoint:
        raise RuntimeError("The restart proof requires a local Unix Docker endpoint")
    return ["docker", "--host", endpoint], {
        key: value for key, value in os.environ.items() if key not in {"DOCKER_CONTEXT", "DOCKER_HOST"}
    }


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def stop(child):
    if child.poll() is not None:
        return
    child.terminate()
    try:
        child.wait(timeout=45)
    except subprocess.TimeoutExpired:
        child.kill()
        child.wait(timeout=10)


def await_ready(name, predicate, child=None):
    until = time.monotonic() + 120
    while time.monotonic() < until and (child is None or child.poll() is None):
        try:
            if predicate():
                return
        except (AssertionError, OSError, subprocess.CalledProcessError):
            pass
        time.sleep(0.5)
    raise RuntimeError(f"{name} did not become ready")


def http(base, method, path, *, token=None, body=None, headers=None, status=200):
    headers = dict(headers or {})
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
    request = Request(base + path, None if body is None else json.dumps(body).encode(), headers, method=method)
    try:
        response = urlopen(request, timeout=12)
    except HTTPError as error:
        response = error
    with response:
        payload = response.read()
        if response.status != status:
            raise AssertionError(f"{method} {path}: expected {status}, got {response.status}: {payload!r}")
        return json.loads(payload) if payload else None, response.headers


def bearer(key, actor, client="openbank-admin-ui", roles=("ROLE_PAYMENTS",)):
    def b64(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

    now = int(time.time())
    claims = {
        "iss": ISSUER, "aud": AUDIENCE, "sub": actor, "preferred_username": actor,
        "azp": client, "person_id": f"person-{actor}", "amr": ["pwd", "otp"],
        "groups": list(roles), "iat": now, "exp": now + 1200,
    }
    prefix = b64(b'{"alg":"RS256","typ":"JWT"}')
    unsigned = f"{prefix}.{b64(json.dumps(claims).encode())}"
    signature = key.sign(unsigned.encode(), padding.PKCS1v15(), hashes.SHA256())
    return f"{unsigned}.{b64(signature)}"


def unpack_policy(directory, bundle=BUNDLE):
    data = yaml.safe_load(bundle.read_text())["data"]
    mounts = {"rules-data.yaml": "rules/data.yaml", "agents-data.yaml": "agents/data.yaml", "manifest.json": ".manifest"}
    for key in data:
        if key.endswith(".rego") or key in mounts:
            path = directory / mounts.get(key, key)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(data[key])


class PostgresRelay(socketserver.ThreadingTCPServer):
    """Provide one loopback address while the drill explicitly switches writers."""

    daemon_threads = True

    def __init__(self, target_port):
        super().__init__(("127.0.0.1", 0), PostgresRelayHandler)
        self.target_port = target_port


class PostgresRelayHandler(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            with socket.create_connection(("127.0.0.1", self.server.target_port), timeout=3) as upstream:
                upstream.settimeout(None)
                peers = {self.request: upstream, upstream: self.request}
                while True:
                    readable, _, _ = select.select(list(peers), [], [], 30)
                    for source in readable:
                        data = source.recv(65536)
                        if not data:
                            return
                        peers[source].sendall(data)
        except OSError:
            # Killing the primary breaks existing pooled connections. The next connection targets the promoted writer.
            return


CNPG_NAMESPACE = "payments"
CNPG_PROOF_LABEL = "open-bank.tech/disposable-cnpg-proof"
CNPG_CLUSTER = "domestic-payment-db"
CNPG_NODE_PORT = 30432
CNPG_CONTEXT_PATTERN = r"kind-openbank-cnpg-[a-z0-9]+"
CNPG_SERVICE = "domestic-payment-db-proof-rw"


def cnpg_fixture():
    source = ROOT / "openbank-infra/gitops/components/payments/postgres.yaml"
    cluster = next(
        item for item in yaml.safe_load_all(source.read_text())
        if item and item.get("kind") == "Cluster" and item["metadata"]["name"] == CNPG_CLUSTER
    )
    spec = cluster["spec"]
    spec.pop("backup")
    spec.pop("monitoring", None)
    spec["storage"]["storageClass"] = "standard"
    spec["managed"] = {"services": {"additional": [{
        "selectorType": "rw",
        "serviceTemplate": {"metadata": {"name": CNPG_SERVICE}, "spec": {
            "type": "NodePort", "ports": [{"port": 5432, "nodePort": CNPG_NODE_PORT}],
        }},
    }]}}
    namespace = {"apiVersion": "v1", "kind": "Namespace", "metadata": {
        "name": CNPG_NAMESPACE, "labels": {CNPG_PROOF_LABEL: "true"},
    }}
    return yaml.safe_dump_all((namespace, cluster), sort_keys=False)


class ManagedPostgres:
    """Attach the proof to an explicitly prepared, disposable KIND cluster."""

    def __init__(self, path, docker_cli):
        self.docker_cli = docker_cli
        self.kubectl = ["kubectl", "--kubeconfig", str(path.resolve())]
        config = self.kube("config", "view", "--minify", "-o", "json")
        context = config["current-context"]
        if not re.fullmatch(CNPG_CONTEXT_PATTERN, context):
            raise ValueError("CNPG proof requires a dedicated kind-openbank-cnpg-* context")
        self.name = context.removeprefix("kind-")
        self.kubectl += ["--context", context]
        binding = self.owned_node(f"{self.name}-control-plane")["NetworkSettings"]["Ports"]
        api_port = self.loopback_port(binding, 6443)
        connection = config["clusters"][0]["cluster"]
        if connection.get("proxy-url") or connection["server"] != f"https://127.0.0.1:{api_port}":
            raise ValueError("Kubeconfig API does not match the owned KIND node's loopback binding")
        self.port = self.loopback_port(binding, CNPG_NODE_PORT)
        operators = self.kube("get", "pods", "-n", "cnpg-system", "-l",
                              "app.kubernetes.io/name=cloudnative-pg", "-o", "json")["items"]
        if not any(pod["spec"].get("nodeName") == f"{self.name}-control-plane"
                   and any(c["type"] == "Ready" and c["status"] == "True"
                           for c in pod["status"].get("conditions", ()))
                   for pod in operators):
            raise ValueError("The CNPG operator must be ready on the dedicated control-plane node")
        namespace = self.kube("get", "namespace", CNPG_NAMESPACE, "-o", "json")
        if namespace["metadata"].get("labels", {}).get(CNPG_PROOF_LABEL) != "true":
            raise ValueError("The CNPG proof namespace has not opted in to destructive testing")
        self.kubectl += ["-n", CNPG_NAMESPACE]
        cluster = self.cluster()
        if cluster["spec"]["instances"] != 2 or cluster["status"].get("readyInstances") != 2:
            raise ValueError("CNPG proof requires two healthy instances before starting")
        self.database = cluster["spec"]["bootstrap"]["initdb"]["database"]
        self.user = cluster["spec"]["bootstrap"]["initdb"]["owner"]
        if (self.user, self.database) != ("openbank", "openbank_domestic_payment"):
            raise ValueError("CNPG proof requires the supplied fixture's application database and owner")
        self.services = (f"{CNPG_CLUSTER}-rw", CNPG_SERVICE)
        primary = self.primary()
        self.service_uids = self.service_identities()
        if any(self.service_targets(service) != {primary} for service in self.services):
            raise ValueError("Both CNPG services must initially select the same ready primary")
        if self.sql("select count(*) from pg_tables where schemaname = 'public'") != "0":
            raise ValueError("CNPG proof requires a fresh disposable database")
        secret = self.kube("get", "secret", f"{CNPG_CLUSTER}-app", "-o", "json")
        self.password = base64.b64decode(secret["data"]["password"]).decode()

    def kube(self, *args):
        raw = subprocess.check_output(self.kubectl + list(args), text=True, timeout=16, stderr=subprocess.DEVNULL).strip()
        return json.loads(raw) if args[-2:] == ("-o", "json") else raw

    def owned_node(self, name):
        node = json.loads(self.docker_cli("inspect", name))[0]
        if node["Config"]["Labels"].get("io.x-k8s.kind.cluster") != self.name:
            raise ValueError("Fault injection target is not a Docker node of the owned KIND cluster")
        return node

    @staticmethod
    def loopback_port(bindings, container_port):
        ports = bindings.get(f"{container_port}/tcp") or []
        if len(ports) != 1 or ports[0]["HostIp"] != "127.0.0.1":
            raise ValueError(f"KIND port {container_port} must have exactly one loopback binding")
        return int(ports[0]["HostPort"])

    def cluster(self):
        return self.kube("get", "cluster", CNPG_CLUSTER, "-o", "json")

    def primary(self):
        return self.cluster()["status"].get("currentPrimary")

    def service_identities(self):
        services = [self.kube("get", "service", n, "-o", "json") for n in self.services]
        uid = self.cluster()["metadata"]["uid"]
        if any(not any(ref["uid"] == uid for ref in service["metadata"].get("ownerReferences", ()))
               for service in services):
            raise ValueError("The writer Services must be owned by this CNPG cluster")
        ports = services[1]["spec"]["ports"]
        if len(ports) != 1 or ports[0].get("nodePort") != CNPG_NODE_PORT:
            raise ValueError("CNPG NodePort does not match the host mapping")
        return [(service["metadata"]["uid"], service["spec"]["clusterIP"]) for service in services]

    def service_targets(self, service):
        endpoints = self.kube("get", "endpointslices", "-l", f"kubernetes.io/service-name={service}", "-o", "json")
        return {target["targetRef"]["name"] for item in endpoints["items"] for target in (item.get("endpoints") or ())
                if target["conditions"].get("ready") and target.get("targetRef", {}).get("kind") == "Pod"}

    def sql(self, query, database=None, pod=None):
        return self.kube("exec", pod or self.primary(), "--", "psql", "-XAt", "-U", "postgres",
                         "-d", database or self.database, "-v", "ON_ERROR_STOP=1", "-c", query)

    def promote(self, approval_id, payment_id):
        primary = self.primary()
        pods = self.kube("get", "pod", "-l", f"cnpg.io/cluster={CNPG_CLUSTER}", "-o", "json")["items"]
        nodes = {pod["metadata"]["name"]: pod["spec"]["nodeName"] for pod in pods
                 if pod["metadata"]["labels"].get("cnpg.io/podRole") == "instance"}
        if len(nodes) != 2 or set(nodes.values()) != {f"{self.name}-worker", f"{self.name}-worker2"}:
            raise ValueError("CNPG instances must occupy the two dedicated KIND workers")
        standby = next(name for name in nodes if name != primary)
        cutoff = self.sql("select pg_current_wal_flush_lsn()")
        await_ready("CNPG standby replays committed WAL", lambda: self.sql(
            f"select pg_last_wal_replay_lsn() >= '{cutoff}'::pg_lsn", pod=standby,
        ) == "t")
        approval = f"select status from domestic_operator_approvals where id='{approval_id}'"
        payment = f"select status from domestic_payments where payment_id='{payment_id}'"
        assert self.sql(approval, pod=standby) == "PENDING"
        assert self.sql(payment, pod=standby) == "RECEIVED"
        self.owned_node(nodes[primary])
        started = time.monotonic()
        self.docker_cli("stop", "--timeout", "0", nodes[primary])
        await_ready("CNPG elects the standby and reroutes both writer Services", lambda: (
            self.primary() == standby and self.sql("select pg_is_in_recovery()", pod=standby) == "f"
            and all(self.service_targets(service) == {standby} for service in self.services)
        ))
        duration = round(time.monotonic() - started, 3)
        assert self.service_identities() == self.service_uids
        assert self.sql(approval) == "PENDING"
        return {"automaticCnpgFailover": True, "cnpgReroutingSeconds": duration,
                "preCrashApproval": "PENDING", "postPromotionApproval": "PENDING"}


def run(directory, with_ledger=False, with_failover=False, cnpg_kubeconfig=None):
    docker, docker_env = local_docker()
    for image in IMAGES.values():
        subprocess.run(docker + ["image", "inspect", image], env=docker_env, stdout=subprocess.DEVNULL, check=True)

    def cli(*args, env=docker_env, quiet=False):
        stderr = subprocess.DEVNULL if quiet else None
        return subprocess.check_output(docker + list(args), env=env, stderr=stderr, text=True).strip()

    managed = ManagedPostgres(cnpg_kubeconfig, cli) if cnpg_kubeconfig else None
    with contextlib.ExitStack() as cleanup:
        suffix = uuid.uuid4().hex[:8]

        def launch(name, command, env=None):
            with (directory / f"{name}.log").open("w") as log:
                child = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
            cleanup.callback(stop, child)
            return child

        def container(kind, external, internal, *, options=(), arguments=(), env=docker_env, standby=False):
            name = f"openbank-domestic-restart-{suffix}-{kind}" + ("-standby" if standby else "")
            auto_remove = () if standby else ("--rm",)
            cli("run", "--pull=never", *auto_remove, "-d", "--name", name, "-p", f"127.0.0.1:{external}:{internal}",
                *options, IMAGES[kind], *arguments, env=env)
            cleanup.callback(subprocess.run, docker + ["rm", "-f", name], env=docker_env,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
            return name

        pg_port, redis_port, kafka_port, temporal_port, opa_port = (port() for _ in range(5))
        database, user = DB, DB
        pg = None
        if managed:
            pg_port, database, user, password = managed.port, managed.database, managed.user, managed.password
        else:
            password = uuid.uuid4().hex
            pg_network = ()
            if with_failover:
                network = f"openbank-domestic-repl-{suffix}"
                cli("network", "create", network)
                cleanup.callback(subprocess.run, docker + ["network", "rm", network], env=docker_env,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
                pg_network = ("--network", network)
            pg = container("postgres", pg_port, 5432, env={**docker_env, "POSTGRES_PASSWORD": password}, options=[
                *pg_network, "-e", f"POSTGRES_USER={DB}", "-e", "POSTGRES_PASSWORD", "-e", f"POSTGRES_DB={DB}",
            ])
        container("valkey", redis_port, 6379)
        kafka = container("kafka", kafka_port, 9092, arguments=[
            "redpanda", "start", "--overprovisioned", "--smp", "1", "--memory", "512M", "--reserve-memory", "0M",
            "--check=false", "--kafka-addr=external://0.0.0.0:9092,internal://127.0.0.1:19092",
            f"--advertise-kafka-addr=external://127.0.0.1:{kafka_port},internal://127.0.0.1:19092",
        ])
        temporal = container("temporal", temporal_port, 7233, arguments=[
            "server", "start-dev", "--ip", "0.0.0.0", "--headless", "--namespace", NS,
        ])

        writer = pg

        def dbsql(node, query, database=DB, quiet=False):
            return cli("exec", node, "psql", "-XAt", "-U", DB, "-d", database, "-v", "ON_ERROR_STOP=1",
                       "-c", query, quiet=quiet)

        def sql(query, target_database=database):
            if managed:
                return managed.sql(query, target_database)
            return dbsql(writer, query, target_database)

        def temporal_cli(*args):
            return cli("exec", temporal, "temporal", *args, "--address", "127.0.0.1:7233", "--namespace", NS, quiet=True)

        await_ready("PostgreSQL", lambda: sql("select 1") == "1")
        promote = managed.promote if managed else None
        if with_failover:
            relay = PostgresRelay(pg_port)
            cleanup.callback(relay.server_close)
            relay_thread = threading.Thread(target=relay.serve_forever, daemon=True)
            relay_thread.start()
            cleanup.callback(relay.shutdown)
            pg_port = relay.server_address[1]
            standby_port = port()
            cli("exec", pg, "sh", "-c", 'printf "\n%s\n" "$1" >> "$PGDATA/pg_hba.conf"', "_",
                f"host replication {DB} all scram-sha-256")
            assert sql("select pg_reload_conf()") == "t"
            standby = container("postgres", standby_port, 5432, env={**docker_env, "PGPASSWORD": password},
                                standby=True, options=[
                *pg_network, "--entrypoint", "bash", "-e", "PGPASSWORD", "-e", f"PGUSER={DB}",
                "-e", f"PRIMARY={pg}", "-e", "PGDATA=/var/lib/postgresql/data/replica",
            ], arguments=[
                "-ec", 'install -d -m 700 -o postgres -g postgres "$PGDATA"; '
                'gosu postgres pg_basebackup -h "$PRIMARY" -U "$PGUSER" -D "$PGDATA" -R -X stream; '
                'exec gosu postgres postgres',
            ])

            def replica_ready():
                if cli("inspect", "-f", "{{.State.Running}}", standby) == "false":
                    raise RuntimeError(f"Local PostgreSQL standby stopped: {cli('logs', standby)}")
                return dbsql(standby, "select pg_is_in_recovery()", quiet=True) == "t"

            await_ready("streaming replica", replica_ready)
            await_ready("WAL sender streaming", lambda: sql(
                "select count(*) from pg_stat_replication where state='streaming'",
            ) == "1")

            def promote(approval_id, payment_id):
                nonlocal writer
                approval = f"select status from domestic_operator_approvals where id='{approval_id}'"
                payment = f"select status from domestic_payments where payment_id='{payment_id}'"
                cutoff = sql("select pg_current_wal_flush_lsn()")
                await_ready("standby replays committed WAL", lambda: dbsql(
                    standby, f"select pg_last_wal_replay_lsn() >= '{cutoff}'::pg_lsn",
                ) == "t")
                assert dbsql(standby, approval) == "PENDING"
                assert dbsql(standby, payment) == "RECEIVED"
                started = time.monotonic()
                cli("kill", "--signal", "KILL", pg)
                assert not cli("ps", "-q", "--filter", f"name=^{pg}$")
                assert dbsql(standby, "select pg_promote(true,30)", database="postgres") == "t"
                writer = standby
                relay.target_port = standby_port
                assert sql("select pg_is_in_recovery()") == "f"
                writable_seconds = round(time.monotonic() - started, 3)
                assert sql(approval) == "PENDING"
                return {"replicaPromoted": True, "preCrashApproval": "PENDING",
                        "postPromotionApproval": "PENDING", "replicaTimeToWritableSeconds": writable_seconds}
        await_ready("Temporal", lambda: bool(temporal_cli("operator", "namespace", "describe")))
        bundle = directory / "opa-bundle"
        unpack_policy(bundle)
        opa = f"http://127.0.0.1:{opa_port}"
        opa_process = launch("opa", ["opa", "run", "--server", f"--addr=127.0.0.1:{opa_port}", "--bundle", str(bundle)])
        await_ready("OPA", lambda: http(opa, "GET", "/health?bundles=true"), opa_process)

        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        public_key = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        app_env = {
            "PATH": os.environ["PATH"], "QUARKUS_PROFILE": "restart-proof", "OPENBANK_APPROVAL_STORE": "postgres",
            "QUARKUS_HTTP_HOST": "127.0.0.1", "QUARKUS_MANAGEMENT_HOST": "127.0.0.1", "QUARKUS_MANAGEMENT_ENABLED": "true",
            "QUARKUS_DATASOURCE_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/{database}",
            "QUARKUS_DATASOURCE_REACTIVE_URL": f"postgresql://127.0.0.1:{pg_port}/{database}",
            "QUARKUS_DATASOURCE_USERNAME": user, "QUARKUS_DATASOURCE_PASSWORD": password,
            "QUARKUS_REDIS_HOSTS": f"redis://127.0.0.1:{redis_port}", "KAFKA_BOOTSTRAP_SERVERS": f"127.0.0.1:{kafka_port}",
            "QUARKUS_OIDC_PUBLIC_KEY": base64.b64encode(public_key).decode(), "QUARKUS_OIDC_AUTH_SERVER_URL": "",
            "QUARKUS_OIDC_DISCOVERY_ENABLED": "false", "QUARKUS_OIDC_TOKEN_ISSUER": ISSUER,
            "QUARKUS_OIDC_TOKEN_AUDIENCE": AUDIENCE, "QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH": "groups",
            "QUARKUS_OIDC_CLIENT_CLIENT_ENABLED": "false", "QUARKUS_OIDC_CLIENT_M2M_CLIENT_ENABLED": "false",
            "QUARKUS_OTEL_SDK_DISABLED": "true", "QUARKUS_SCHEDULER_ENABLED": "false",
            "OPENBANK_DOMESTIC_WORKER_ENABLED": "false", "OPENBANK_DOMESTIC_ADMISSION_ENABLED": "false",
            "OPENBANK_TEMPORAL_SERVER_URL": f"127.0.0.1:{temporal_port}", "OPENBANK_TEMPORAL_NAMESPACE": NS,
            "OPENBANK_OUTBOX_DISPATCH_ENABLED": "false", "AUTHZ_ENFORCE": "true", "AUTHZ_FOUR_EYES_ENFORCE": "true",
            "OPA_URL": opa, "OPA_TIMEOUT_MS": "5000",
        }

        def app(name, **settings):
            main_port, management_port = port(), port()
            env = {**app_env, **settings, "QUARKUS_HTTP_PORT": str(main_port), "QUARKUS_MANAGEMENT_PORT": str(management_port)}
            properties = []
            if settings:
                fixture = settings["QUARKUS_OIDC_CLIENT_AUTH_SERVER_URL"]
                for name_prefix, client in (("quarkus.oidc-client", "openbank-services"),
                                            ("quarkus.oidc-client.m2m", "openbank-domestic-payment")):
                    properties.extend([
                        f"-D{name_prefix}.auth-server-url={fixture}",
                        f"-D{name_prefix}.discovery-enabled=false",
                        f"-D{name_prefix}.token-path=/token/{client}",
                        f"-D{name_prefix}.client-enabled=true",
                    ])
                env = {k: v for k, v in env.items() if not k.startswith("QUARKUS_OIDC_CLIENT_")}
            child = launch(name, ["java", *properties, "-jar", str(RUNNER)], env)
            management = f"http://127.0.0.1:{management_port}"
            await_ready(name, lambda: http(management, "GET", "/q/health/ready"), child)
            return child, f"http://127.0.0.1:{main_port}"

        if with_ledger:
            return verify_ledger(directory, cleanup, key, app_env, app, sql, cli, kafka, launch, pg_port, temporal_cli, promote)

        return verify(app, sql, temporal_cli, bearer(key, "synthetic-maker"), bearer(key, "synthetic-checker"), promote)


def verify_live_reconnect(process, base, approval_id, checker):
    """Wait for a DB-backed read to succeed while the original JVM remains alive."""
    started = time.monotonic()

    def sees_pending():
        listed, _ = http(base, "GET", f"{PAYMENTS}/approvals", token=checker)
        return str(approval_id) in json.dumps(listed)

    await_ready("existing Domestic Payment JVM reads pending approval after promotion", sees_pending, process)
    assert process.poll() is None
    return {
        "originalDomesticJvmReconnected": True,
        "approvalReadAfterWritableSeconds": round(time.monotonic() - started, 3),
    }


def verify(app, sql, temporal, maker, checker, promote=None):
    payment = {
        "debtorAccountId": str(uuid.uuid4()), "debtorAccountNumber": "1234567899", "debtorBankCode": "0800",
        "debtorName": "Synthetic payer", "creditorAccountNumber": "9876543211", "creditorBankCode": "0100",
        "creditorName": "Synthetic payee", "amount": 1500, "currency": "CZK", "priority": "STANDARD",
        "endToEndId": f"RESTART-{uuid.uuid4().hex[:12]}",
    }
    submission = {"Idempotency-Key": f"restart-proof-{uuid.uuid4()}"}
    cancel = {"targetStatus": "CANCELLED"}
    approvals = f"{PAYMENTS}/approvals"
    first, base = app("first")
    created, _ = http(base, "POST", PAYMENTS, token=maker, headers=submission, body=payment, status=201)
    pid = uuid.UUID(created["id"])
    resource = f"{PAYMENTS}/{pid}/status"
    pending, _ = http(base, "PATCH", resource, token=maker, body=cancel, status=202)
    aid = uuid.UUID(pending["approvalId"])
    assert sql(f"select status from domestic_operator_approvals where id='{aid}'") == "PENDING"
    assert sql(f"select status from domestic_payments where payment_id='{pid}'") == "RECEIVED"
    postgres_start = sql("select pg_postmaster_start_time()")
    if promote:
        recovery = promote(aid, pid)
        recovery.update(verify_live_reconnect(first, base, aid, checker))
        processes = [first.pid]
    else:
        stop(first)
        assert first.poll() is not None
        second, base = app("second")
        assert second.pid != first.pid
        assert sql("select pg_postmaster_start_time()") == postgres_start
        recovery = {}
        processes = [first.pid, second.pid]
    replayed, headers = http(base, "POST", PAYMENTS, token=maker, headers=submission, body=payment, status=201)
    assert uuid.UUID(replayed["id"]) == pid
    assert headers["X-Idempotency-Replayed"] == "true"
    assert sql("select count(*) from domestic_payments") == "1"
    events = f"select event_type from domestic_payment_outbox where aggregate_id='{pid}' order by id"
    assert sql(events) == CREATED
    listed, _ = http(base, "GET", approvals, token=checker)
    assert str(aid) in json.dumps(listed)
    http(base, "PATCH", f"{approvals}/{aid}", token=maker, body={"approve": True}, status=403)
    http(base, "PATCH", f"{approvals}/{aid}", token=checker, body={"approve": True})
    approval = {"X-Approval-Id": str(aid)}
    executed, _ = http(base, "PATCH", resource, token=maker, body=cancel, headers=approval)
    assert executed["status"] == "CANCELLED"
    http(base, "PATCH", resource, token=maker, body=cancel, headers=approval, status=202)
    assert sql(f"select status from domestic_operator_approvals where id='{aid}'") == "EXECUTED"
    assert sql(events).splitlines() == [CREATED, STATUS_CHANGED]

    executions = temporal("workflow", "list", "--query", f"WorkflowId = 'domestic-payment-{pid}'", "--output", "json")
    assert len(json.loads(executions)) == 1
    return {
        "result": "PASS", "processes": processes, "paymentRows": 1,
        "submissionEvents": 1, "statusTransitionEvents": 1, "temporalWorkflowCount": 1, "approvalStatus": "EXECUTED", **recovery,
    }


def legal_process_tls_options(directory: Path) -> list[str]:
    """PEM files for balance-service's %prod client bucket to legal-process (ADR-0406).

    The service cannot boot without them. This proof never calls legal-process, so a throwaway
    self-signed pair is enough.
    """
    cert, key = directory / "legal-process-tls.crt", directory / "legal-process-tls.key"
    subprocess.run(
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=localhost",
         "-keyout", str(key), "-out", str(cert)],
        check=True, capture_output=True,
    )
    prefix = "-Dquarkus.tls.legal-process-authority."
    return [f"{prefix}key-store.pem.client.cert={cert}", f"{prefix}key-store.pem.client.key={key}",
            f"{prefix}trust-store.pem.certs={cert}"]


def verify_ledger(directory, cleanup, key, app_env, app, sql, cli, kafka, launch, pg_port, temporal_cli, promote=None):
    payer = str(uuid.uuid4())
    # Balance V16 grants privileges to openbank. CNPG already bootstrapped that application role.
    if sql("select count(*) from pg_roles where rolname = 'openbank'") == "0":
        sql("create role openbank nologin")
    end_to_end = f"RESTART-{uuid.uuid4().hex[:12]}"
    allowed_clients = {"openbank-services", "openbank-domestic-payment", "openbank-transaction"}
    payment = {
        "debtorAccountId": payer, "debtorAccountNumber": "2000145399", "debtorBankCode": "2000",
        "debtorName": "Synthetic payer", "creditorAccountNumber": "9876543211", "creditorBankCode": "0800",
        "creditorName": "Synthetic payee", "amount": 40, "currency": "CZK", "priority": "STANDARD",
        "endToEndId": end_to_end,
    }

    class Fixture(BaseHTTPRequestHandler):
        def log_message(self, _format, *_args):
            pass

        def reply(self, body, media="application/json"):
            payload = body if isinstance(body, bytes) else json.dumps(body).encode()
            self.send_response(200)
            self.send_header("Content-Type", media)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def do_GET(self):
            if self.path == f"/api/v1/accounts/{payer}":
                self.reply({"id": payer, "currencyCode": "CZK"})
            else:
                self.send_error(404)

        def do_POST(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            client = self.path.removeprefix("/token/")
            if self.path.startswith("/token/") and client in allowed_clients:
                self.reply({"access_token": bearer(key, f"service-account-{client}", client, ("ROLE_API",)),
                            "token_type": "Bearer", "expires_in": 1200})
            elif self.path == "/api/v1/sanctions/screen":
                self.reply({"status": "CLEAR", "overallScore": 0, "matches": []})
            elif self.path == "/api/v1/fraud/score":
                self.reply({"verdict": "ALLOW", "score": 0})
            elif self.path == "/api/v1/clearing/credit-transfers":
                if ET.fromstring(body).findtext(".//{*}EndToEndId") != end_to_end:
                    self.send_error(400)
                    return
                self.reply((
                    '<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.002.001.10"><FIToFIPmtStsRpt>'
                    f'<TxInfAndSts><OrgnlEndToEndId>{end_to_end}</OrgnlEndToEndId><TxSts>ACSC</TxSts></TxInfAndSts>'
                    '</FIToFIPmtStsRpt></Document>'
                ).encode(), "application/xml")
            else:
                self.send_error(404)

    fixture = ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
    cleanup.callback(fixture.server_close)
    server = threading.Thread(target=fixture.serve_forever, daemon=True)
    server.start()
    cleanup.callback(fixture.shutdown)
    fixture_url = f"http://127.0.0.1:{fixture.server_port}"
    service_settings = {
        "QUARKUS_OIDC_CLIENT_AUTH_SERVER_URL": fixture_url,
        "OIDC_CLIENT_SECRET": uuid.uuid4().hex,
        "OIDC_M2M_CLIENT_SECRET": uuid.uuid4().hex,
        "ACCOUNT_SERVICE_URL": fixture_url,
    }
    await_ready("Kafka", lambda: bool(cli("exec", kafka, "rpk", "cluster", "info", "-X", "brokers=127.0.0.1:19092", quiet=True)))
    cli("exec", kafka, "rpk", "topic", "create", "openbank.ledger.journal.posted", "-X", "brokers=127.0.0.1:19092")

    def start(name, component, extra=None, properties=()):
        database = f"{name}_proof"
        user = app_env["QUARKUS_DATASOURCE_USERNAME"]
        sql(f"create database {database} owner {user}")
        main_port, manage_port, opa_port = (port() for _ in range(3))
        bundle = directory / f"{name}-bundle"
        unpack_policy(bundle, ROOT / f"openbank-infra/gitops/components/{component}/{name}-opa-bundle.yaml")
        opa = f"http://127.0.0.1:{opa_port}"
        process = launch(f"{name}-opa", ["opa", "run", "--server", f"--addr=127.0.0.1:{opa_port}", "--bundle", str(bundle)])
        await_ready(f"{name} OPA", lambda: http(opa, "GET", "/health?bundles=true"), process)
        env = {
            **app_env, "OPA_URL": opa, "QUARKUS_HTTP_PORT": str(main_port), "QUARKUS_MANAGEMENT_PORT": str(manage_port),
            "QUARKUS_DATASOURCE_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/{database}",
            "QUARKUS_DATASOURCE_REACTIVE_URL": f"postgresql://127.0.0.1:{pg_port}/{database}",
            "AUTHZ_FOUR_EYES_ENFORCE": "false", "QUARKUS_SCHEDULER_ENABLED": "true", "OPENBANK_OUTBOX_DISPATCH_ENABLED": "true",
            **(extra or {}),
        }
        jar = ROOT / f"openbank-{name}-service/build/quarkus-app/quarkus-run.jar"
        child = launch(name, ["java", "-XX:ActiveProcessorCount=2", "-Xmx384m", *properties, "-jar", str(jar)], env)
        await_ready(name, lambda: http(f"http://127.0.0.1:{manage_port}", "GET", "/q/health/ready"), child)
        print(f"{name} ready", flush=True, file=sys.stderr)
        return f"http://127.0.0.1:{main_port}"

    ledger = start("ledger", "ledger")
    balance = start("balance", "balances", properties=(
        "-Dmp.messaging.incoming.ledger-events-in.auto.offset.reset=earliest", *legal_process_tls_options(directory),
    ))
    build = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    transaction = start("transaction", "payments", {
        "ACCOUNT_SERVICE_URL": fixture_url, "QUARKUS_OIDC_CLIENT_M2M_CLIENT_ENABLED": "true",
        "QUARKUS_OIDC_CLIENT_M2M_AUTH_SERVER_URL": fixture_url, "QUARKUS_OIDC_CLIENT_M2M_DISCOVERY_ENABLED": "false",
        "QUARKUS_OIDC_CLIENT_M2M_TOKEN_PATH": "/token/openbank-transaction",
        "LEDGER_SERVICE_URL": ledger, "BALANCE_SERVICE_URL": balance,
        "OPENBANK_TRANSACTION_WORKER_ENABLED": "true", "OPENBANK_TRANSACTION_WORKER_VERSIONING_ENABLED": "true",
        "OPENBANK_TRANSACTION_WORKER_VERSIONING_DEPLOYMENT_NAME": "domestic-restart-proof",
        "OPENBANK_TRANSACTION_WORKER_VERSIONING_BUILD_ID": build,
    })
    await_ready("local Temporal deployment routed", lambda: bool(temporal_cli(
        "worker", "deployment", "set-current-version", "--deployment-name", "domestic-restart-proof",
        "--build-id", build, "--yes",
    )))
    operator = bearer(key, "synthetic-operator", roles=("ROLE_OPERATOR", "ROLE_PAYMENTS"))
    balance_path = f"/api/v1/balances/{payer}"
    http(balance, "POST", f"{balance_path}/initialize", token=operator,
         body={"currency": "CZK", "initialAmount": 0}, status=201)
    journals = "/api/v1/journals"
    funding_id = str(uuid.uuid4())
    today = datetime.date.today().isoformat()
    lines = [
        {"glAccountId": f"a0000000-0000-0000-0000-00000000000{code}", "side": side,
         "amount": 100, "currencyCode": "CZK", "baseAmount": 100, "baseCurrencyCode": "CZK", "subAccountId": account}
        for code, side, account in ((1, "DEBIT", None), (2, "CREDIT", payer))
    ]
    http(ledger, "POST", journals, token=operator, status=201, body={
        "idempotencyKey": f"funding-{funding_id}", "transactionId": funding_id, "entryDate": today, "valueDate": today,
        "description": "Isolated proof funding", "createdBy": str(uuid.uuid4()), "lines": lines,
    })

    def booked():
        return http(balance, "GET", f"{balance_path}/CZK", token=operator)[0]["bookedAmount"]

    await_ready("funding projected", lambda: booked() == 100)
    domestic_settings = {
        **service_settings,
        "TRANSACTION_SERVICE_URL": transaction, "SANCTIONS_SERVICE_URL": fixture_url,
        "FRAUD_SERVICE_URL": fixture_url, "CLEARING_SIMULATOR_URL": fixture_url,
        "DOMESTIC_SCHEME_SUBMISSION_ENABLED": "true",
    }
    maker = bearer(key, "synthetic-maker")
    submission = {"Idempotency-Key": f"restart-ledger-{uuid.uuid4()}"}
    first, base = app("first", **domestic_settings)
    created, _ = http(base, "POST", PAYMENTS, token=maker, headers=submission, body=payment, status=201)
    pid = uuid.UUID(created["id"])
    domestic_status = f"select status from domestic_payments where payment_id='{pid}'"
    assert sql(domestic_status) == "RECEIVED"
    assert sql("select count(*) from transactions", "transaction_proof") == "0"
    if promote:
        approvals = f"{PAYMENTS}/approvals"
        pending, _ = http(base, "PATCH", f"{PAYMENTS}/{pid}/status", token=maker,
                          body={"targetStatus": "CANCELLED"}, status=202)
        aid = uuid.UUID(pending["approvalId"])
    recovery = {}
    if promote:
        recovery.update(promote(aid, pid))
        recovery.update(verify_live_reconnect(first, base, aid, bearer(key, "synthetic-checker")))
    # The second process enables the payment worker only after proving the first process reconnected.
    stop(first)
    second, base = app("second", **domestic_settings, OPENBANK_DOMESTIC_WORKER_ENABLED="true")
    assert second.pid != first.pid
    if promote:
        listed, _ = http(base, "GET", approvals, token=bearer(key, "synthetic-checker"))
        assert str(aid) in json.dumps(listed)
        http(base, "PATCH", f"{approvals}/{aid}", token=maker, body={"approve": True}, status=403)
        recovery["checkerSeesPendingApproval"] = True
    replayed, headers = http(base, "POST", PAYMENTS, token=maker, headers=submission, body=payment, status=201)
    assert uuid.UUID(replayed["id"]) == pid
    assert headers["X-Idempotency-Replayed"] == "true"
    await_ready("payment SETTLED", lambda: sql(domestic_status) == "SETTLED", second)
    assert sql("select count(*) from domestic_payments") == "1"
    assert sql("select count(*) from transactions", "transaction_proof") == "1"
    transaction_id, status = sql(
        f"select id,status from transactions where idempotency_key='domestic-settlement-{pid}'", "transaction_proof"
    ).split("|")
    assert status == "COMPLETED"
    uuid.UUID(transaction_id)
    posted, _ = http(ledger, "GET", f"{journals}/transaction/{transaction_id}", token=operator)
    assert sql(f"select booking_transaction_id from domestic_payments where payment_id='{pid}'") == transaction_id
    assert len(posted) == 1
    journal = posted[0]
    assert journal["status"] == "POSTED"
    assert journal["transactionId"] == transaction_id
    assert {(line["side"], line.get("subAccountId"), line["currencyCode"], line["amount"])
            for line in journal["lines"]} == {("DEBIT", payer, "CZK", 40), ("CREDIT", None, "CZK", 40)}
    assert len(journal["lines"]) == 2
    for workflow in (f"domestic-payment-{pid}", f"payment-{transaction_id}"):
        assert len(json.loads(temporal_cli(
            "workflow", "list", "--query", f"WorkflowId = '{workflow}'", "--output", "json",
        ))) == 1
    await_ready("payment projected", lambda: booked() == 60)
    return {"result": "PASS", "processes": [first.pid, second.pid], "paymentRows": 1,
            "transactionRows": 1, "domesticStatus": "SETTLED", "postedJournals": 1,
            "debitAmountCzk": 40, "bookedBalanceCzk": booked(), "domesticWorkflowCount": 1,
            "transactionWorkflowCount": 1, **recovery}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--images", action="store_true", help="print the required image digests")
    parser.add_argument("--ledger", action="store_true", help="verify the payment reaches the real synthetic Ledger")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--cnpg-kubeconfig", type=Path, help="kill an owned KIND worker and observe automatic CNPG failover")
    mode.add_argument("--cnpg-fixture", action="store_true", help="print the disposable CNPG namespace and Cluster fixture")
    mode.add_argument("--failover", action="store_true", help="kill the local primary and promote a physical standby")
    args = parser.parse_args()
    if args.images:
        if args.ledger or args.failover or args.cnpg_kubeconfig or args.cnpg_fixture:
            parser.error("--images must be used alone")
        print("\n".join(IMAGES.values()))
        return
    if args.cnpg_fixture:
        if args.ledger:
            parser.error("--cnpg-fixture must be used alone")
        print(cnpg_fixture(), end="")
        return
    if not __debug__:
        parser.error("run the proof without Python optimization")
    jars = [RUNNER]
    if args.ledger:
        jars.extend(ROOT / f"openbank-{name}-service/build/quarkus-app/quarkus-run.jar"
                    for name in ("balance", "ledger", "transaction"))
    if missing := [str(jar.relative_to(ROOT)) for jar in jars if not jar.is_file()]:
        raise SystemExit("Build fast-jar artifacts before running the proof: " + ", ".join(missing))

    def terminate(_signal, _frame):
        raise SystemExit(143)

    signal.signal(signal.SIGTERM, terminate)
    directory = Path(tempfile.mkdtemp(prefix="openbank-domestic-restart-proof-"))
    try:
        result = run(directory, with_ledger=args.ledger, with_failover=args.failover, cnpg_kubeconfig=args.cnpg_kubeconfig)
    except BaseException:
        print(f"Restart proof logs retained for local diagnosis in {directory}", file=sys.stderr)
        raise
    shutil.rmtree(directory)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
