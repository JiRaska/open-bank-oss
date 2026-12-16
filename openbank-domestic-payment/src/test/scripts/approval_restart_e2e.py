# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Run the domestic-payment restart proof against disposable local infrastructure."""

import base64
import contextlib
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid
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


def bearer(key, actor):
    def b64(data):
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

    now = int(time.time())
    claims = {
        "iss": ISSUER, "aud": AUDIENCE, "sub": actor, "preferred_username": actor,
        "azp": "openbank-admin-ui", "person_id": f"person-{actor}", "amr": ["pwd", "otp"],
        "groups": ["ROLE_PAYMENTS"], "iat": now, "exp": now + 1200,
    }
    prefix = b64(b'{"alg":"RS256","typ":"JWT"}')
    unsigned = f"{prefix}.{b64(json.dumps(claims).encode())}"
    signature = key.sign(unsigned.encode(), padding.PKCS1v15(), hashes.SHA256())
    return f"{unsigned}.{b64(signature)}"


def unpack_policy(directory):
    data = yaml.safe_load(BUNDLE.read_text())["data"]
    mounts = {"rules-data.yaml": "rules/data.yaml", "agents-data.yaml": "agents/data.yaml", "manifest.json": ".manifest"}
    for key in data:
        if key.endswith(".rego") or key in mounts:
            path = directory / mounts.get(key, key)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(data[key])


def run(directory):
    docker, docker_env = local_docker()
    for image in IMAGES.values():
        subprocess.run(docker + ["image", "inspect", image], env=docker_env, stdout=subprocess.DEVNULL, check=True)

    def cli(*args, env=docker_env, quiet=False):
        stderr = subprocess.DEVNULL if quiet else None
        return subprocess.check_output(docker + list(args), env=env, stderr=stderr, text=True).strip()

    with contextlib.ExitStack() as cleanup:
        suffix = uuid.uuid4().hex[:8]

        def launch(name, command, env=None):
            with (directory / f"{name}.log").open("w") as log:
                child = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
            cleanup.callback(stop, child)
            return child

        def container(kind, external, internal, *, options=(), arguments=(), env=docker_env):
            name = f"openbank-domestic-restart-{suffix}-{kind}"
            cli("run", "--pull=never", "--rm", "-d", "--name", name, "-p", f"127.0.0.1:{external}:{internal}",
                *options, IMAGES[kind], *arguments, env=env)
            cleanup.callback(subprocess.run, docker + ["rm", "-f", name], env=docker_env,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
            return name

        pg_port, redis_port, kafka_port, temporal_port, opa_port = (port() for _ in range(5))
        password = uuid.uuid4().hex
        pg = container("postgres", pg_port, 5432, env={**docker_env, "POSTGRES_PASSWORD": password}, options=[
            "-e", f"POSTGRES_USER={DB}", "-e", "POSTGRES_PASSWORD", "-e", f"POSTGRES_DB={DB}",
        ])
        container("valkey", redis_port, 6379)
        container("kafka", kafka_port, 9092, arguments=[
            "redpanda", "start", "--overprovisioned", "--smp", "1", "--memory", "512M", "--reserve-memory", "0M",
            "--check=false", "--kafka-addr=0.0.0.0:9092", f"--advertise-kafka-addr=127.0.0.1:{kafka_port}",
        ])
        temporal = container("temporal", temporal_port, 7233, arguments=[
            "server", "start-dev", "--ip", "0.0.0.0", "--headless", "--namespace", NS,
        ])

        def sql(query):
            return cli("exec", pg, "psql", "-XAt", "-U", DB, "-d", DB, "-v", "ON_ERROR_STOP=1", "-c", query)

        def temporal_cli(*args):
            return cli("exec", temporal, "temporal", *args, "--address", "127.0.0.1:7233", "--namespace", NS, quiet=True)

        await_ready("PostgreSQL", lambda: sql("select 1") == "1")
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
            "QUARKUS_DATASOURCE_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{pg_port}/{DB}",
            "QUARKUS_DATASOURCE_REACTIVE_URL": f"postgresql://127.0.0.1:{pg_port}/{DB}",
            "QUARKUS_DATASOURCE_USERNAME": DB, "QUARKUS_DATASOURCE_PASSWORD": password,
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

        def app(name):
            main_port, management_port = port(), port()
            env = {**app_env, "QUARKUS_HTTP_PORT": str(main_port), "QUARKUS_MANAGEMENT_PORT": str(management_port)}
            child = launch(name, ["java", "-jar", str(RUNNER)], env)
            management = f"http://127.0.0.1:{management_port}"
            await_ready(name, lambda: http(management, "GET", "/q/health/ready"), child)
            return child, f"http://127.0.0.1:{main_port}"

        return verify(app, sql, temporal_cli, bearer(key, "synthetic-maker"), bearer(key, "synthetic-checker"))


def verify(app, sql, temporal, maker, checker):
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
    stop(first)
    assert first.poll() is not None

    second, base = app("second")
    assert second.pid != first.pid
    assert sql("select pg_postmaster_start_time()") == postgres_start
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
        "result": "PASS", "processes": [first.pid, second.pid], "paymentRows": 1,
        "submissionEvents": 1, "statusTransitionEvents": 1, "temporalWorkflowCount": 1, "approvalStatus": "EXECUTED",
    }


def main():
    if sys.argv[1:] == ["--images"]:
        print("\n".join(IMAGES.values()))
        return
    if sys.argv[1:] or not __debug__ or not RUNNER.is_file():
        raise SystemExit("Build the PostgreSQL fast-jar and run the proof without arguments or Python optimization")

    def terminate(_signal, _frame):
        raise SystemExit(143)

    signal.signal(signal.SIGTERM, terminate)
    directory = Path(tempfile.mkdtemp(prefix="openbank-domestic-restart-proof-"))
    try:
        result = run(directory)
    except BaseException:
        print(f"Restart proof logs retained for local diagnosis in {directory}", file=sys.stderr)
        raise
    shutil.rmtree(directory)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
