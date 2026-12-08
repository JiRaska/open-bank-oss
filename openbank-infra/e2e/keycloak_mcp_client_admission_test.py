#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""ADR-0385 D1/D2/D7 against a real, disposable Keycloak running the COMMITTED customers realm.

Imports `customers-realm-template.json` as committed (placeholders replaced by throwaway values),
on the exact image digest `openbank-infra/docker/keycloak/Dockerfile` pins, and drives the MCP
reference clients end to end: PAR, PKCE, exact/loopback redirects, the fresh-passkey flow override
against a live SSO cookie, a real WebAuthn assertion, DPoP-bound tokens (Tier L), private_key_jwt
at the token AND refresh endpoints (Tier H), offline refresh, rotation reuse.

Test-only fixtures, added to the disposable realm and nowhere else:
  * the MCP reference clients are enabled (they are `enabled: false` in the template) and the
    Tier H client's committed key set is replaced by an ephemeral one whose private half the
    test holds;
  * one user with a password AND a passkey. The password is reachable only through a separate
    `local-cookie-seeder` client, whose sole job is to plant a genuine SSO cookie so the test can
    prove the MCP flow ignores it. The passkey is a software authenticator: an ephemeral P-256
    key registered as a `webauthn-passwordless` credential, answering Keycloak's real challenge.

ADR-0385 D3 / D2.3 / #16667 run against the bank's Keycloak extension
(openbank-infra/docker/keycloak/extension), built from the committed Dockerfile's `extension-jar`
stage and mounted into the pinned image's providers directory. sca-service is a STUB here (an
in-process HTTP server answering initiate/consume like sca-service does, single-use CAS included);
the hash it receives is recomputed below from the shared canonical-context fixture's rules, and
the same fixture holds sca-service's and the extension's own implementations.

Requires Docker (with buildx), OpenSSL and Python's standard library only.
"""

import base64
import hashlib
import html
import http.client
import http.server
import itertools
import json
import pathlib
import re
import secrets
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
KC = ROOT / "openbank-infra/gitops/components/keycloak"
ALLOWLIST = ROOT / "openbank-mcp-service/src/main/resources/mcp-client-allowlist.yaml"
H, L = "mcp-hosted-reference", "mcp-local-reference"
HOSTED_SCOPE = "mcp:hosted:read:90d"
HOSTED_PROFILE_SCOPES = {
    "hosted_read_90d": [HOSTED_SCOPE, "openid"],
    "hosted_read_propose_90d": ["mcp:hosted:read-propose:90d", "mcp:payment:propose", "openid"],
}
HOSTED_IDLE_SECONDS = 30 * 24 * 60 * 60
HOSTED_REFRESH_GRANT = "urn:openbank:oauth:grant-type:hosted-mcp-refresh"
BANK, BANK_CB = "mcp-bank-hosted-chatgpt", "https://mcp.open-bank.tech/oauth/hosted/callback"
WEB_ENROLLMENT = "webauthn-register-passwordless"
H_CB, L_CB = "https://client.test/cb", "http://127.0.0.1:53682/callback"
USER, PARTY = "mcp-it@example.test", "11111111-1111-4111-8111-111111111111"
USER_ID = "9a7e0c1e-0385-4d00-8000-00000000a11c"
COUNTER = itertools.count(int(time.time()))
YOUNG_USER, YOUNG_PARTY = "mcp-it-young@example.test", "22222222-2222-4222-8222-222222222222"
YOUNG_USER_ID = "9a7e0c1e-0385-4d00-8000-00000000a11d"
RESOURCE = re.search(r"^resource: +([^\s#]+)", ALLOWLIST.read_text(), re.MULTILINE).group(1)
WEAK_L = "it-mcp-tier-l-weakened"
# The withheld-code session lifespan configured for THIS disposable server. The extension caps it
# at 300 s (ADR-0385 D3.6, unit-tested in ExtensionTests); a short value lets the expiry case run
# in seconds rather than five minutes.
SESSION_LIFESPAN_S = 30


def run(*args, data=None):
    result = subprocess.run(args, input=data, capture_output=True, timeout=120)
    if result.returncode:
        raise RuntimeError(f"{args[0]} failed; output suppressed to avoid leaking credentials")
    return result.stdout


def export_extension(providers):
    try:
        result = subprocess.run(
            ("docker", "buildx", "build", "--target", "extension-jar",
             "--output", f"type=local,dest={providers}", str(ROOT / "openbank-infra/docker/keycloak")),
            capture_output=True,
            timeout=120,
        )
    except subprocess.TimeoutExpired:
        raise RuntimeError("Keycloak extension export timed out after 120 seconds") from None
    if result.returncode:
        output = (result.stderr + result.stdout).lower()
        categories = (
            (b"no space left on device", "runner storage exhausted"),
            (b"you have reached your pull rate limit", "registry pull rate limit"),
            (b"failed to authorize", "authorization failure"),
            (b"connection reset by peer", "connection reset"),
        )
        matched = [label for marker, label in categories if marker in output]
        detail = matched[0] if len(matched) == 1 else "unclassified"
        raise RuntimeError(f"Keycloak extension export failed (exit {result.returncode}; {detail})")


def b64(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode()


def token_part(token, index):
    part = token.split(".")[index]
    return json.loads(base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)))


def claims(token):
    return token_part(token, 1)


def cbor(o):
    def head(major, n):
        if n < 24:
            return bytes([major << 5 | n])
        if n < 256:
            return bytes([major << 5 | 24, n])
        return bytes([major << 5 | 25]) + n.to_bytes(2, "big")
    if isinstance(o, int):
        return head(0, o) if o >= 0 else head(1, -1 - o)
    if isinstance(o, bytes):
        return head(2, len(o)) + o
    return head(5, len(o)) + b"".join(cbor(k) + cbor(v) for k, v in o.items())


class EcKey:
    """An ephemeral P-256 key driven through the openssl CLI."""

    def __init__(self, path):
        self.path = str(path)
        run("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", self.path)
        point = run("openssl", "ec", "-in", self.path, "-pubout", "-outform", "DER")[-64:]
        self.x, self.y = point[:32], point[32:]

    def jwk(self):
        return {"kty": "EC", "crv": "P-256", "x": b64(self.x), "y": b64(self.y)}

    def thumbprint(self):
        canon = json.dumps({"crv": "P-256", "kty": "EC", "x": b64(self.x), "y": b64(self.y)}, separators=(",", ":"))
        return b64(hashlib.sha256(canon.encode()).digest())

    def sign_der(self, data):
        return run("openssl", "dgst", "-sha256", "-sign", self.path, data=data)

    def jws(self, header, payload):
        content = b64(json.dumps(header).encode()) + "." + b64(json.dumps(payload).encode())
        der = self.sign_der(content.encode())
        # DER ECDSA-Sig-Value -> raw r||s (RFC 7518 3.4)
        i = 4 if der[1] < 0x80 else 5
        rlen = der[i - 1]
        r = der[i:i + rlen]
        slen = der[i + rlen + 1]
        s = der[i + rlen + 2:i + rlen + 2 + slen]
        raw = r.lstrip(b"\0").rjust(32, b"\0") + s.lstrip(b"\0").rjust(32, b"\0")
        return content + "." + b64(raw)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_args, **_kwargs):
        return None


class Response:
    def __init__(self, status, headers, body):
        self.status, self.headers, self.text = status, headers, body

    @property
    def location(self):
        return self.headers.get("Location", "") or ""

    def json(self):
        return json.loads(self.text)

    def query(self):
        return urllib.parse.parse_qs(urllib.parse.urlparse(self.location).query)


class Browser:
    """A minimal cookie-carrying user agent. Keycloak marks its cookies Secure; this disposable
    instance is plain http, so the jar returns them regardless (test transport only)."""

    def __init__(self, base, tls=None):
        self.base, self.cookies = base, {}
        self.opener = urllib.request.build_opener(NoRedirect, urllib.request.HTTPSHandler(context=tls))

    def request(self, method, url, data=None, headers=None):
        hdrs = dict(headers or {})
        if url.startswith(self.base) and self.cookies:
            hdrs["Cookie"] = "; ".join(f"{k}={v}" for k, v in self.cookies.items())
        body = urllib.parse.urlencode(data).encode() if data is not None else None
        req = urllib.request.Request(url, data=body, headers=hdrs, method=method)
        try:
            resp = self.opener.open(req, timeout=30)
        except urllib.error.HTTPError as error:
            resp = error
        with resp:
            text = resp.read().decode(errors="replace")
            for raw in resp.headers.get_all("Set-Cookie") or []:
                name, _, value = raw.split(";", 1)[0].partition("=")
                if value:
                    self.cookies[name.strip()] = value
                else:
                    self.cookies.pop(name.strip(), None)
            return Response(resp.status, resp.headers, text)

    def follow(self, resp):
        """Follow redirects that stay on Keycloak; stop at the client's redirect_uri."""
        for _ in range(10):
            if resp.status not in (301, 302, 303) or not resp.location.startswith(self.base):
                return resp
            resp = self.request("GET", resp.location)
        return resp


class ScaStub:
    """sca-service's initiate/consume contract, in-process: single-use consume (CAS), the not-yet-
    approved 400, party / approvalRequestId / payloadSha256 compared at consume, a bearer token
    required. `approve()` stands in for the customer's device approval."""

    def __init__(self, authority=None, trust_certificate=None):
        self.lock = threading.Lock()
        self.challenges = {}  # id -> dict
        self.token = secrets.token_urlsafe(24)
        stub = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *_args):
                pass

            def reply(self, status, body):
                self.send_response(status)
                if status == 204:
                    self.end_headers()
                    return
                data = json.dumps(body).encode()
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                if self.path == "/token":
                    form = urllib.parse.parse_qs(raw.decode())
                    ok = form.get("grant_type") == ["client_credentials"] and form.get("client_id") == ["openbank-keycloak-mcp"]
                    return self.reply(200 if ok else 401, {"access_token": stub.token, "expires_in": 300} if ok else {})
                if self.headers.get("Authorization") != f"Bearer {stub.token}":
                    return self.reply(401, {})
                body = json.loads(raw or b"{}")
                if authority and self.path.startswith((ConnectAuthority.PATH, ConnectAuthority.NATIVE_PATH)):
                    return self.reply(*authority.answer(self.path, body, self.headers.get("Idempotency-Key")))
                if self.path == "/api/v1/sca/challenges":
                    return self.reply(*stub.initiate(body, self.headers.get("Idempotency-Key")))
                m = re.fullmatch(r"/api/v1/sca/challenges/([0-9a-f-]+)/consume", self.path)
                if m:
                    return self.reply(*stub.consume(m.group(1), body))
                return self.reply(404, {})

        self.server = http.server.ThreadingHTTPServer(("0.0.0.0", 0), Handler)
        if trust_certificate:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(str(trust_certificate), str(trust_certificate.with_suffix(".key")))
            self.server.socket = context.wrap_socket(self.server.socket, server_side=True)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def initiate(self, body, key):
        dl = body.get("dynamicLinkingData") or {}
        if body.get("purpose") != "MCP_CLIENT_CONNECT" or not dl.get("approvalRequestId", "").startswith("mcp-connect:") \
                or not re.fullmatch(r"[0-9a-f]{64}", dl.get("payloadSha256", "")):
            return 400, {}
        with self.lock:
            for c in self.challenges.values():
                if c["key"] == key and key:
                    return 201, {"id": c["id"]}
            cid = str(uuid.uuid4())
            self.challenges[cid] = {"id": cid, "key": key, "partyId": body["partyId"], "approved": False,
                                    "consumed": False, "consumes": 0, "spent": 0, "corrupt": False, **dl}
            return 201, {"id": cid}

    def consume(self, cid, body):
        with self.lock:
            c = self.challenges.get(cid)
            if c is None:
                return 404, {}
            c["consumes"] += 1
            if c.get("denied"):
                # sca-service: a final refusal is a 400 VALIDATION_ERROR, distinct from "pending".
                return 400, {"code": "VALIDATION_ERROR", "message": "SCA challenge is not approved"}
            if not c["approved"]:
                return 400, {"code": "SCA_CHALLENGE_PENDING", "message": "SCA challenge is not approved"}
            if c["consumed"]:
                return 409, {"message": "SCA challenge already consumed"}
            if (body.get("partyId"), body.get("approvalRequestId"), body.get("payloadSha256")) != \
                    (c["partyId"], c["approvalRequestId"], c["payloadSha256"]):
                return 409, {"message": "dynamic linking mismatch"}
            c["consumed"] = True
            c["spent"] += 1
            done = {"id": cid, "partyId": c["partyId"], "purpose": "MCP_CLIENT_CONNECT", "status": "COMPLETED",
                    "consumedAt": "2026-11-17T10:00:00Z"}
            if c["corrupt"]:
                # The consume DID happen; the response then fails the authenticator's post-consume check.
                done["consumedAt"] = None
            return 200, done

    def for_request(self, request_uri, v2=False):
        suffix = hashlib.sha256(request_uri.encode()).hexdigest() if v2 else request_uri.split("urn:ietf:params:oauth:request_uri:", 1)[1]
        want = "mcp-connect:" + suffix
        with self.lock:
            found = [c for c in self.challenges.values() if c["approvalRequestId"] == want]
        return found[0] if found else None

    def deny(self, request_uri):
        c = self.for_request(request_uri)
        assert c is not None, "no challenge was initiated for this request"
        with self.lock:
            c["denied"] = True
        return c

    def approve(self, request_uri, corrupt=False, v2=False):
        c = self.for_request(request_uri, v2=v2)
        assert c is not None, "no challenge was initiated for this request"
        with self.lock:
            c["approved"], c["corrupt"] = True, corrupt
        return c


class ConnectAuthority:
    """One disposable V2 connection, using Delegation's OpenAPI wire fields and state order."""

    PATH = "/api/v1/delegations/mcp-connect/requests"
    ACCOUNT = "11111111-0000-4000-8000-111111111111"
    NATIVE_PATH = "/api/v1/delegations/mcp-connect/native-handoffs/issuer/"

    def __init__(self):
        self.reset_connection()

    def reset_connection(self):
        self.connection = str(uuid.uuid4())
        self.request = None
        self.challenge = None
        self.code = None
        self.family = None
        self.revoked = False
        self.checks = []
        self.handoff = self.attested = None
        self.native_proved = False
        self.credential_digest = self.lifetime = None

    def answer(self, path, body, idempotency_key):
        if path.startswith(self.NATIVE_PATH):
            return self.answer_native(path.removeprefix(self.NATIVE_PATH), body, idempotency_key)
        if path == self.PATH:
            assert idempotency_key == body["requestRef"]
            assert body["partyId"] == PARTY and body["clientId"] == L
            assert body["resource"] == RESOURCE and body["scopes"] == ["openid"]
            self.request = body
            return 200, {**body, "status": "PENDING_SELECTION"}
        identity = {k: self.request[k] for k in ("partyId", "clientId", "parJkt")}
        assert all(body.get(k) == v for k, v in identity.items())
        ref = self.request["requestRef"]
        operation = path.removeprefix(self.PATH).removeprefix("-v2")
        key_field = {"/staged": "codeBindingRef", "/family-status": "refreshFamilyRef", "/rotate-hosted-refresh": "refreshFamilyRef"}.get(operation)
        assert idempotency_key == (body[key_field] if key_field else ref)
        if operation == f"/{ref}/selection":
            capabilities = ["ACCOUNT_READ_BALANCES"]
            if self.request["scopes"] == HOSTED_PROFILE_SCOPES["hosted_read_propose_90d"]:
                capabilities.append("ACCOUNT_PROPOSE_PAYMENT")
            return 200, {**self.request, "status": "SELECTED", "accounts": [
                {"accountId": self.ACCOUNT, "capabilities": capabilities}]}
        if operation == f"/{ref}/challenge":
            assert body["approvalRequestId"] == "mcp-connect:" + ref
            assert re.fullmatch(r"[0-9a-f]{64}", body["contextSha256"])
            self.challenge = body
            return 200, {**self.request, **self.challenge, "status": "CHALLENGE_BOUND"}
        if operation == f"/{ref}/stage":
            assert all(body.get(k) == v for k, v in self.challenge.items())
            assert re.fullmatch(r"[0-9a-f]{64}", body["codeBindingRef"])
            self.code = body["codeBindingRef"]
        if operation in (f"/{ref}/stage", "/staged", f"/{ref}/activate"):
            assert body["codeBindingRef"] == self.code and self.family is None
            state = {**self.request, **self.challenge, "codeBindingRef": self.code}
            if operation == f"/{ref}/activate":
                assert all(body.get(k) == v for k, v in self.challenge.items())
                assert re.fullmatch(r"[0-9a-f]{64}", body["refreshFamilyRef"])
                self.family = body["refreshFamilyRef"]
                active = {**state, "status": "ACTIVE", "refreshFamilyRef": self.family, "connectionId": self.connection}
                if body.get("lifecycle") in HOSTED_PROFILE_SCOPES:
                    assert self.request["scopes"] == HOSTED_PROFILE_SCOPES[body["lifecycle"]]
                    assert body["idleTimeoutSeconds"] == HOSTED_IDLE_SECONDS
                    assert body["hostedRefresh"]["subject"] == USER_ID
                    self.credential_digest = body["hostedRefresh"]["digest"]
                    assert re.fullmatch(r"[0-9a-f]{64}", self.credential_digest)
                    now = int(time.time())
                    # Delegation's GrantLifetime: `lifecycle` is the fixed lifetime class, the approved
                    # profile travels as `consentProfile` (delegation openapi.yaml, grantLifetime).
                    self.lifetime = {"lifecycle": "hosted_read_90d", "consentProfile": body["lifecycle"],
                                     "idleTimeoutSeconds": HOSTED_IDLE_SECONDS,
                                     "activatedAtEpochSecond": now,
                                     "expiresAtEpochSecond": now + 7_776_000}
                    active["grantLifetime"] = self.lifetime
                return 200, active
            return 200, {**state, "status": "APPROVED_AWAITING_FAMILY"}
        if operation == "/family-status":
            assert body["refreshFamilyRef"] == self.family
            self.checks.append(not self.revoked)
            if self.revoked:
                return 404, {}
            return 200, {**body, "status": "ACTIVE", "connectionId": self.connection}
        if operation == "/rotate-hosted-refresh":
            assert body["refreshFamilyRef"] == self.family and body["subject"] == USER_ID
            assert body["lifecycle"] == self.lifetime["consentProfile"]
            if self.revoked or self.credential_digest != body["currentDigest"]:
                return 404, {}
            assert re.fullmatch(r"[0-9a-f]{64}", body["nextDigest"])
            assert body["nextDigest"] != self.credential_digest
            self.credential_digest = body["nextDigest"]
            return 200, {**identity, "status": "ACTIVE", "connectionId": self.connection,
                         "refreshFamilyRef": self.family, "grantLifetime": self.lifetime}
        return 404, {}

    def answer_native(self, operation, body, idempotency_key):
        assert idempotency_key == body["tokenSha256"]
        binding = body["binding"]
        assert binding["clientId"] == BANK and binding["redirectUri"] == BANK_CB
        assert binding["resource"] == RESOURCE and binding["kind"] == "DPOP"
        assert binding["scopes"] == ["openid"] or binding["scopes"] in HOSTED_PROFILE_SCOPES.values()
        if operation == "issue":
            self.handoff = body
            self.request = {"partyId": PARTY, "clientId": BANK, "parJkt": binding["parJkt"],
                            "requestRef": binding["requestRef"], "resource": RESOURCE, "scopes": binding["scopes"],
                            "expiresAtEpochSecond": binding["expiresAtEpochSecond"], "redirectHost": urllib.parse.urlparse(BANK_CB).hostname}
            return 204, {}
        assert all(body[key] == value for key, value in self.handoff.items())
        if operation == "claimed-party":
            return 200, {"partyId": PARTY}
        if operation == "attest-selection":
            self.attested = body["contextSha256"]
            return 204, {}
        if operation == "consume":
            if not self.native_proved:
                return 204, {}
            self.native_proved = False
            return 200, {"keycloakSubject": USER_ID, "partyId": PARTY, "contextSha256": self.attested}
        return 404, {}


class McpClientAdmission(unittest.TestCase):
    V2 = False
    NATIVE = False
    ABSOLUTE = False

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix="ob-mcp-admission-test-")
        cls.addClassCleanup(cls.tmp.cleanup)
        work = pathlib.Path(cls.tmp.name)
        cls.hkey, cls.passkey, cls.dpop = EcKey(work / "h.pem"), EcKey(work / "p.pem"), EcKey(work / "d.pem")
        cls.cred_id = secrets.token_bytes(32)
        cls.young_passkey, cls.young_cred_id = EcKey(work / "y.pem"), secrets.token_bytes(32)
        trust_certificate = None
        cls.authority = ConnectAuthority() if cls.V2 else None
        if cls.V2:
            trust_certificate = work / "authority.crt"
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-subj", "/CN=host.docker.internal", "-addext", "subjectAltName=DNS:host.docker.internal",
                "-keyout", str(trust_certificate.with_suffix(".key")), "-out", str(trust_certificate))
            trust_certificate.chmod(0o644)
        cls.sca = ScaStub(cls.authority, trust_certificate)
        cls.addClassCleanup(cls.sca.server.shutdown)

        text = (KC / "customers-realm-template.json").read_text()
        text = re.sub(r"__([A-Z0-9_]+)__", lambda _m: secrets.token_urlsafe(24), text)
        realm = json.loads(text)
        realm["sslRequired"] = "none"
        clients = {c["clientId"]: c for c in realm["clients"]}
        for cid in (H, L):
            assert "openbank.mcp.tier" in clients[cid]["attributes"], f"{cid} is not a derived MCP client"
            clients[cid]["enabled"] = True
        clients[H]["redirectUris"].append(H_CB)
        # test-only: a Tier L client whose own attributes were WEAKENED (as an admin-console edit
        # would): PKCE attribute gone, direct/implicit grants on, DPoP binding off. Only the
        # tier-scoped built-in client policies (openbank-mcp-oauth-hardening, -tier-l-dpop) still
        # stand between it and those grants, so these tests fail if the policies do nothing.
        weak = json.loads(json.dumps(clients[L]))
        weak.pop("id", None)
        weak["clientId"], weak["directAccessGrantsEnabled"], weak["implicitFlowEnabled"] = WEAK_L, True, True
        weak["attributes"].pop("pkce.code.challenge.method", None)
        weak["attributes"]["dpop.bound.access.tokens"] = "false"
        weak["attributes"]["require.pushed.authorization.requests"] = "false"
        realm["clients"].append(weak)
        keyset = json.dumps({"keys": [{**cls.hkey.jwk(), "alg": "ES256", "use": "sig", "kid": "it-1"}]})
        clients[H]["attributes"]["jwks.string"] = keyset
        if cls.NATIVE:
            clients[BANK]["enabled"] = True
            clients[BANK]["attributes"]["jwks.string"] = keyset
        realm["clients"].append({"clientId": "local-cookie-seeder", "publicClient": True, "enabled": True,
                                 "standardFlowEnabled": True, "directAccessGrantsEnabled": False,
                                 "redirectUris": ["https://client.test/*"], "protocol": "openid-connect",
                                 # test-only: a token the account API accepts (aud + account roles)
                                 "protocolMappers": [
                                     {"name": "aud-account", "protocol": "openid-connect", "protocolMapper": "oidc-audience-mapper",
                                      "config": {"included.client.audience": "account", "access.token.claim": "true"}},
                                     {"name": "account-roles", "protocol": "openid-connect",
                                      "protocolMapper": "oidc-usermodel-client-role-mapper",
                                      "config": {"usermodel.clientRoleMapping.clientId": "account", "multivalued": "true",
                                                 "claim.name": "resource_access.${client_id}.roles", "access.token.claim": "true"}}],
                                 "authenticationFlowBindingOverrides": {"browser": "it-password-flow"}})
        cls.exchanger_secret = secrets.token_urlsafe(24)
        realm["clients"].append({"clientId": "it-exchanger", "publicClient": False, "enabled": True,
                                 "clientAuthenticatorType": "client-secret", "secret": cls.exchanger_secret,
                                 "serviceAccountsEnabled": True, "standardFlowEnabled": False,
                                 "directAccessGrantsEnabled": False, "protocol": "openid-connect"})
        # test-only: an admin-REST service account shaped like customer-edge's (realm-management
        # manage-users), to prove the admin-only party_id profile still admits the M2M write.
        cls.edge_admin_secret = secrets.token_urlsafe(24)
        realm["clients"].append({"clientId": "it-edge-admin", "publicClient": False, "enabled": True,
                                 "clientAuthenticatorType": "client-secret", "secret": cls.edge_admin_secret,
                                 "serviceAccountsEnabled": True, "standardFlowEnabled": False,
                                 "directAccessGrantsEnabled": False, "protocol": "openid-connect",
                                 "optionalClientScopes": clients["customer-edge-admin"]["optionalClientScopes"]})
        realm.setdefault("users", []).append({
            "username": "service-account-it-edge-admin", "enabled": True, "serviceAccountClientId": "it-edge-admin",
            "clientRoles": {"realm-management": ["manage-users", "view-users"]}})
        realm["authenticationFlows"].append({
            "id": "it-password-flow", "alias": "it-password", "providerId": "basic-flow", "topLevel": True, "builtIn": False,
            "authenticationExecutions": [
                {"authenticator": "auth-cookie", "requirement": "ALTERNATIVE", "priority": 5, "authenticatorFlow": False},
                {"authenticator": "auth-username-password-form", "requirement": "ALTERNATIVE", "priority": 10, "authenticatorFlow": False}]})
        def passkey_credential(key, cred_id, age_hours):
            cose = cbor({1: 2, 3: -7, -1: 1, -2: key.x, -3: key.y})
            data = {"aaguid": "00000000-0000-0000-0000-000000000000", "credentialId": base64.b64encode(cred_id).decode(),
                    "counter": 0, "attestationStatement": None, "credentialPublicKey": base64.b64encode(cose).decode(),
                    "attestationStatementFormat": "none", "transports": ["internal", "hybrid"]}
            # ADR-0385 D2.3: the extension reads the credential's creation time.
            return {"type": "webauthn-passwordless", "userLabel": "it", "credentialData": json.dumps(data), "secretData": "{}",
                    "createdDate": int((time.time() - age_hours * 3600) * 1000)}
        cls.password = secrets.token_urlsafe(18)
        realm.setdefault("users", []).append({
            "id": USER_ID, "username": USER, "email": USER, "firstName": "Mcp", "lastName": "It",
            "enabled": True, "emailVerified": True, "attributes": {"party_id": [PARTY]},
            "credentials": [{"type": "password", "value": cls.password, "temporary": False},
                            passkey_credential(cls.passkey, cls.cred_id, 100)],
            "clientRoles": {"account": ["manage-account", "view-profile"]},
            "realmRoles": ["ROLE_CUSTOMER", "offline_access", "default-roles-openbank-customers"]})
        if cls.NATIVE:
            realm["users"][-1]["credentials"] = realm["users"][-1]["credentials"][:1]
            realm["users"][-1]["requiredActions"] = [WEB_ENROLLMENT]
        realm["users"].append({
            "id": YOUNG_USER_ID, "username": YOUNG_USER, "email": YOUNG_USER, "firstName": "Young", "lastName": "It",
            "enabled": True, "emailVerified": True, "attributes": {"party_id": [YOUNG_PARTY]},
            "credentials": [passkey_credential(cls.young_passkey, cls.young_cred_id, 71)],
            "realmRoles": ["ROLE_CUSTOMER", "offline_access", "default-roles-openbank-customers"]})
        realm_file = work / "realm.json"
        realm_file.write_text(json.dumps(realm))
        realm_file.chmod(0o644)

        dockerfile = (ROOT / "openbank-infra/docker/keycloak/Dockerfile").read_text()
        image = re.search(r"FROM (quay\.io/keycloak/keycloak:\$\{KEYCLOAK_VERSION\}@sha256:[a-f0-9]+)", dockerfile).group(1)
        version = re.search(r"^ARG KEYCLOAK_VERSION=([A-Za-z0-9._-]+)$", dockerfile, re.MULTILINE).group(1)
        features = re.search(r"ENV KC_FEATURES=(\S+)", dockerfile).group(1)
        image = image.replace("${KEYCLOAK_VERSION}", version)
        # The extension, from the committed Dockerfile (compiled and unit-tested in that stage).
        providers = work / "providers"
        export_extension(providers)
        providers.chmod(0o755)
        cls.image, cls.features, cls.providers = image, features, providers
        cls.admin_password = secrets.token_urlsafe(18)
        cls.container = "ob-mcp-admission-test-" + secrets.token_hex(6)
        cls.addClassCleanup(lambda: run("docker", "rm", "-f", cls.container))
        sca = f"{'https' if cls.V2 else 'http'}://host.docker.internal:{cls.sca.port}"
        spi = "--spi-authenticator--openbank-mcp-withheld-code--"
        test_mode = [f"{spi}allow-legacy-v1=true"]
        docker_tls = []
        if cls.V2:
            test_mode = [f"{spi}connect-v2-enabled=true", f"{spi}connect-authority-url={sca}"]
            docker_tls = ["-v", f"{trust_certificate}:/fixture-authority.crt:ro",
                          "-e", "KC_TRUSTSTORE_PATHS=/fixture-authority.crt"]
        cls.browser_tls = None
        container_port = "8080"
        if cls.NATIVE:
            # The native handoff enforces an HTTPS issuer, including in this disposable fixture.
            certificate = work / "browser.crt"
            key = certificate.with_suffix(".key")
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                "-keyout", str(key), "-out", str(certificate))
            key.chmod(0o644)
            docker_tls.extend(["-v", f"{certificate}:/fixture-browser.crt:ro", "-v", f"{key}:/fixture-browser.key:ro"])
            test_mode.extend(["--https-certificate-file=/fixture-browser.crt", "--https-certificate-key-file=/fixture-browser.key"])
            container_port = "8443"
            cls.browser_tls = ssl.create_default_context(cafile=str(certificate))
        hosted_lifetime = ["-e", "MCP_HOSTED_ABSOLUTE_LIFETIME_ENABLED=true"] if cls.ABSOLUTE else []
        run("docker", "run", "--detach", "--name", cls.container, "--memory=1g", *hosted_lifetime,
            "--add-host=host.docker.internal:host-gateway",
            "-e", "JAVA_OPTS_APPEND=-XX:ActiveProcessorCount=2", "-p", f"127.0.0.1::{container_port}",
            "-e", "KC_BOOTSTRAP_ADMIN_USERNAME=it-admin", "-e", f"KC_BOOTSTRAP_ADMIN_PASSWORD={cls.admin_password}",
            "-v", f"{realm_file}:/opt/keycloak/data/import/openbank-customers-realm.json:ro",
            "-v", f"{providers}:/opt/keycloak/providers:ro", *docker_tls, image,
            "start-dev", "--import-realm", f"--features={features}",
            *test_mode,
            f"{spi}sca-url={sca}", f"{spi}token-url={sca}/token", f"{spi}client-id=openbank-keycloak-mcp",
            f"{spi}client-secret={secrets.token_urlsafe(16)}", f"{spi}session-lifespan-seconds={SESSION_LIFESPAN_S}",
            f"--spi-events-listener--openbank-mcp-family-revocation--subject-key={secrets.token_urlsafe(32)}")
        port = run("docker", "port", cls.container, f"{container_port}/tcp").decode().strip().splitlines()[0].rsplit(":", 1)[1]
        cls.origin = f"{'https' if cls.NATIVE else 'http'}://127.0.0.1:{port}"
        cls.iss = f"{cls.origin}/realms/openbank-customers"
        oidc = f"{cls.iss}/protocol/openid-connect"
        cls.par_url, cls.auth_url, cls.token_url = f"{oidc}/ext/par/request", f"{oidc}/auth", f"{oidc}/token"
        cls.registrations_url = f"{oidc}/registrations"
        deadline = time.monotonic() + 240
        while time.monotonic() < deadline:
            try:
                with urllib.request.urlopen(cls.iss, timeout=2, context=cls.browser_tls) as response:
                    if response.status == 200:
                        return
            except (urllib.error.URLError, TimeoutError, http.client.RemoteDisconnected, ConnectionError):
                time.sleep(1)
        raise RuntimeError("Disposable Keycloak did not become ready; inspect its local logs")

    # ---- protocol helpers -------------------------------------------------------------------
    def post(self, url, data, headers=None):
        return Browser(self.origin, self.browser_tls).request("POST", url, data, headers)

    def client_auth(self, client=H, key=None, kid="it-1"):
        now = int(time.time())
        assertion = (key or self.hkey).jws({"alg": "ES256", "typ": "JWT", "kid": kid},
                                  {"iss": client, "sub": client, "aud": self.iss, "jti": str(uuid.uuid4()), "iat": now, "exp": now + 60})
        return {"client_assertion_type": "urn:ietf:params:oauth:client-assertion-type:jwt-bearer", "client_assertion": assertion}

    def proof(self, key=None, htu=None):
        key = key or self.dpop
        return key.jws({"typ": "dpop+jwt", "alg": "ES256", "jwk": key.jwk()},
                       {"jti": str(uuid.uuid4()), "htm": "POST", "htu": htu or self.token_url, "iat": int(time.time())})

    def par(self, client, redirect, authenticate=True, method="S256", pkce=True, **extra):
        verifier = b64(secrets.token_bytes(32))
        data = {"client_id": client, "response_type": "code", "redirect_uri": redirect,
                "scope": "openid offline_access", "state": b64(secrets.token_bytes(8))}
        if pkce:
            data["code_challenge"] = b64(hashlib.sha256(verifier.encode()).digest()) if method == "S256" else verifier
            data["code_challenge_method"] = method
        if client in (H, BANK) and authenticate:
            data.update(self.client_auth(client))
        # RFC 8707: every MCP PAR names its bound resource (#16665 refuses an absent one).
        # resource=None omits it, for the test that proves the refusal.
        data["resource"] = RESOURCE
        data.update(extra)
        data = {k: v for k, v in data.items() if v is not None}
        headers = {"DPoP": self.proof(htu=self.par_url)} if self.V2 else None
        return self.post(self.par_url, data, headers), verifier

    def request_uri(self, client, redirect, **extra):
        resp, verifier = self.par(client, redirect, **extra)
        self.assertEqual(resp.status, 201, resp.text[:200])
        return resp.json()["request_uri"], verifier

    def authorize(self, browser, client, request_uri, **extra):
        return browser.follow(browser.request("GET", self.auth_url + "?" + urllib.parse.urlencode(
            {"client_id": client, "request_uri": request_uri, **extra})))

    @staticmethod
    def is_passkey_challenge(resp):
        return resp.status == 200 and 'id="webauth"' in resp.text

    def assert_passkey_challenge(self, resp, why):
        self.assertTrue(self.is_passkey_challenge(resp), f"{why}: expected the WebAuthn challenge, got "
                                                         f"{resp.status} {resp.location[:120]}")
        self.assertNotIn("code", resp.query())

    def assert_passkey(self, browser, page, key=None, cred_id=None, user_id=USER_ID):
        """The software authenticator answers Keycloak's real challenge."""
        key, cred_id = key or self.passkey, cred_id or self.cred_id
        challenge = re.search(r'challenge\s*:\s*"([^"]+)"', page.text).group(1)
        rp_id = re.search(r'rpId\s*:\s*"([^"]*)"', page.text).group(1)
        action = html.unescape(re.search(r'id="webauth" action="([^"]+)"', page.text).group(1))
        client_data = json.dumps({"type": "webauthn.get", "challenge": challenge, "origin": self.origin,
                                  "crossOrigin": False}).encode()
        auth_data = hashlib.sha256(rp_id.encode()).digest() + bytes([0x05]) + next(COUNTER).to_bytes(4, "big")
        signature = key.sign_der(auth_data + hashlib.sha256(client_data).digest())
        return browser.follow(browser.request("POST", action, {
            "clientDataJSON": b64(client_data), "authenticatorData": b64(auth_data), "signature": b64(signature),
            "credentialId": b64(cred_id), "userHandle": b64(user_id.encode()), "error": ""}))

    def sso_browser(self):
        """A browser holding a genuine SSO session for the user (via the test-only password client)."""
        browser = Browser(self.origin)
        page = browser.request("GET", self.auth_url + "?" + urllib.parse.urlencode(
            {"client_id": "local-cookie-seeder", "response_type": "code", "redirect_uri": "https://client.test/x", "scope": "openid"}))
        action = html.unescape(re.search(r'id="kc-form-login"[^>]*action="([^"]+)"', page.text).group(1))
        resp = browser.follow(browser.request("POST", action, {"username": USER, "password": self.password}))
        self.assertIn("code", resp.query(), "fixture: the password client must log in")
        self.assertIn("KEYCLOAK_IDENTITY", browser.cookies, "fixture: an SSO cookie must exist")
        return browser

    @staticmethod
    def is_waiting_page(resp):
        return resp.status in (200, 429) and 'id="mcp-connect-poll"' in resp.text

    def poll(self, browser, page, **form):
        action = html.unescape(re.search(r'id="mcp-connect-poll" method="post" action="([^"]+)"', page.text).group(1))
        return browser.follow(browser.request("POST", action, {"check": "1", **form}))

    def connect(self, client, redirect, **extra):
        """Passkey asserted; returns (browser, waiting page, request_uri, verifier) — no code yet."""
        browser = self.sso_browser()
        uri, verifier = self.request_uri(client, redirect, **extra)
        page = self.assert_passkey(browser, self.authorize(browser, client, uri))
        self.assertTrue(self.is_waiting_page(page), f"passkey must lead to the SCA wait: {page.status} {page.location[:120]}")
        self.assertNotIn("code", page.query())
        return browser, page, uri, verifier

    def code_for(self, client, redirect, **extra):
        browser, page, uri, verifier = self.connect(client, redirect, **extra)
        self.sca.approve(uri)
        resp = self.poll(browser, page)
        query = resp.query()
        self.assertIn("code", query, f"fresh passkey + consumed SCA must yield a code: {resp.status} {resp.location[:120]}")
        return query, verifier

    # ---- D2.1 PAR / PKCE / redirects ----------------------------------------------------------
    def test_front_channel_authorize_without_par_refused(self):
        for client, redirect in ((H, H_CB), (L, L_CB)):
            with self.subTest(client=client):
                challenge = b64(hashlib.sha256(b"x" * 43).digest())
                resp = Browser(self.origin).request("GET", self.auth_url + "?" + urllib.parse.urlencode({
                    "client_id": client, "response_type": "code", "redirect_uri": redirect, "scope": "openid",
                    "code_challenge": challenge, "code_challenge_method": "S256"}))
                self.assertEqual(resp.query().get("error"), ["invalid_request"])
                self.assertNotIn("code", resp.query())

    def test_tier_h_par_requires_client_authentication(self):
        resp, _ = self.par(H, H_CB, authenticate=False)
        self.assertEqual(resp.status, 401, resp.text[:200])
        resp, _ = self.par(H, H_CB)
        self.assertEqual(resp.status, 201, resp.text[:200])
        self.assertLessEqual(resp.json()["expires_in"], 60, "request_uri must live <= 60 s")

    def test_pkce_absent_or_plain_rejected(self):
        for client, redirect in ((H, H_CB), (L, L_CB)):
            for name, kwargs in (("absent", {"pkce": False}), ("plain", {"method": "plain"})):
                with self.subTest(client=client, pkce=name):
                    resp, _ = self.par(client, redirect, **kwargs)
                    self.assertEqual(resp.status, 400, resp.text[:200])

    def test_builtin_policies_hold_when_client_attributes_are_weakened(self):
        # Review of #16672 (6): pkce-enforcer / reject-ropc-grant / reject-implicit-grant /
        # dpop-bind-enforcer, scoped by openbank.mcp.tier, on a client whose own switches are off.
        # pkce-enforcer acts on AUTHORIZATION_REQUEST (not PUSHED_AUTHORIZATION_REQUEST, Keycloak
        # 26.8.1), so a PKCE-less PAR is accepted and the authorize that redeems it is refused.
        resp, _ = self.par(WEAK_L, L_CB, pkce=False)
        if resp.status == 201:
            resp = self.authorize(Browser(self.origin), WEAK_L, resp.json()["request_uri"])
            self.assertEqual(resp.query().get("error"), ["invalid_request"],
                             f"pkce-enforcer: authorize without PKCE must be refused: {resp.status} {resp.location[:160]}")
            self.assertFalse(self.is_passkey_challenge(resp))
        else:
            self.assertEqual(resp.status, 400, resp.text[:200])
        resp = self.post(self.token_url, {"grant_type": "password", "client_id": WEAK_L, "username": USER,
                                          "password": self.password, "scope": "openid"})
        self.assertEqual(resp.status, 400, f"reject-ropc-grant: {resp.text[:200]}")
        self.assertNotIn("access_token", resp.text)
        resp = Browser(self.origin).request("GET", self.auth_url + "?" + urllib.parse.urlencode({
            "client_id": WEAK_L, "response_type": "token", "redirect_uri": L_CB, "scope": "openid",
            "nonce": "n", "state": "s"}))
        self.assertNotIn("access_token", resp.location + resp.text, "reject-implicit-grant")
        self.assertTrue("error=" in resp.location or resp.status >= 400, f"implicit must be refused: {resp.status}")
        query, verifier = self.code_for(WEAK_L, L_CB)
        resp = self.post(self.token_url, {"grant_type": "authorization_code", "client_id": WEAK_L,
                                          "code": query["code"][0], "redirect_uri": L_CB, "code_verifier": verifier})
        self.assertEqual(resp.status, 400, f"dpop-bind-enforcer: token without a DPoP proof: {resp.text[:200]}")
        self.assertNotIn("access_token", resp.text)

    def test_redirects_exact_and_loopback_only(self):
        for redirect in ("http://127.0.0.1:53682/callback", "http://127.0.0.1:61001/callback", "http://[::1]:53682/callback"):
            with self.subTest(accepted=redirect):
                self.assertEqual(self.par(L, redirect)[0].status, 201)
        for client, redirect in ((L, "http://localhost:53682/callback"), (L, "http://127.0.0.1:53682/other"),
                                 (H, "https://client.test/cb/extra"), (H, "https://mcp-client.example.evil/oauth/callback")):
            with self.subTest(rejected=redirect):
                self.assertEqual(self.par(client, redirect)[0].status, 400)

    def test_request_uri_bound_to_its_client_and_request(self):
        browser = self.sso_browser()
        uri, _ = self.request_uri(L, L_CB)
        resp = self.authorize(browser, H, uri)
        self.assertNotIn("code", resp.query())
        self.assertFalse(self.is_passkey_challenge(resp), "another client_id must not reach the login page")
        # parameters beside the request_uri cannot change the stored request
        uri, _ = self.request_uri(L, L_CB)
        resp = self.authorize(browser, L, uri, prompt="none", redirect_uri="http://127.0.0.1:1/x")
        self.assertNotIn("code", resp.query())
        self.assertNotIn("127.0.0.1:1/", resp.location)

    def test_foreign_resource_is_invalid_target(self):
        # ADR-0385 D1 / D7.4. Keycloak 26.8.1 does NOT implement RFC 8707 itself; the bank's
        # openbank-mcp-client-guard executor refuses a resource other than the client's bound one
        # at PAR. The audience half of D1: see test_tier_l_dpop_bound_tokens (aud == mcp-service only).
        for client, redirect in ((L, L_CB), (H, H_CB)):
            with self.subTest(client=client):
                resp, _ = self.par(client, redirect, resource="https://evil.example/mcp")
                self.assertEqual(resp.status, 400, resp.text[:200])
                self.assertIn("invalid_target", resp.text)
        self.assertEqual(self.par(L, L_CB, resource=RESOURCE)[0].status, 201, "the bound resource is accepted")

    def test_absent_resource_is_invalid_target(self):
        # #16665: ADR-0385 D7.4 — the client must NAME the resource; absence is not a wildcard.
        for client, redirect in ((L, L_CB), (H, H_CB)):
            with self.subTest(client=client):
                resp, _ = self.par(client, redirect, resource=None)
                self.assertEqual(resp.status, 400, resp.text[:200])
                self.assertIn("invalid_target", resp.text)

    def test_prompt_create_refused_at_par(self):
        # #16665: registration is refused for MCP clients before any page renders.
        for prompt in ("create", "login create"):
            with self.subTest(prompt=prompt):
                resp, _ = self.par(L, L_CB, prompt=prompt)
                self.assertEqual(resp.status, 400, resp.text[:200])
                self.assertIn("invalid_request", resp.text)

    # ---- #16665: no dynamic client registration, whoever asks -------------------------------
    def dcr(self, token=None):
        url = f"{self.iss}/clients-registrations/openid-connect"
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        body = json.dumps({"client_name": "it-dcr", "redirect_uris": ["https://client.test/cb"],
                           "token_endpoint_auth_method": "none"}).encode()
        req = urllib.request.Request(url, data=body, method="POST", headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=30, context=self.browser_tls) as r:
                return r.status, r.read().decode()
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode()

    def realm_client_ids(self):
        req = urllib.request.Request(f"{self.origin}/admin/realms/openbank-customers/clients?max=500",
                                     headers={"Authorization": f"Bearer {self.admin_token()}"})
        with urllib.request.urlopen(req, timeout=30, context=self.browser_tls) as r:
            return {c["clientId"] for c in json.loads(r.read())}

    def test_anonymous_dcr_refused(self):
        before = self.realm_client_ids()
        status, text = self.dcr()
        self.assertIn(status, (401, 403), text[:200])
        self.assertEqual(self.realm_client_ids(), before, "no client may be created")

    def test_authenticated_dcr_refused_even_with_initial_access_token(self):
        req = urllib.request.Request(
            f"{self.origin}/admin/realms/openbank-customers/clients-initial-access", method="POST",
            data=json.dumps({"expiration": 60, "count": 1}).encode(),
            headers={"Authorization": f"Bearer {self.admin_token()}", "Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=30, context=self.browser_tls) as r:
            iat = json.loads(r.read())["token"]
        before = self.realm_client_ids()
        status, text = self.dcr(iat)
        self.assertEqual(status, 403, text[:200])
        self.assertEqual(self.realm_client_ids(), before, "no client may be created")

    # ---- D2.2 fresh passkey: an SSO cookie never skips it -------------------------------------
    def test_sso_cookie_does_not_skip_the_passkey(self):
        browser = self.sso_browser()
        for client, redirect in ((L, L_CB), (H, H_CB)):
            with self.subTest(client=client):
                uri, _ = self.request_uri(client, redirect)
                self.assert_passkey_challenge(self.authorize(browser, client, uri), "plain authorize with SSO cookie")

    def test_sso_cookie_prompt_none_is_login_required(self):
        browser = self.sso_browser()
        uri, _ = self.request_uri(L, L_CB, prompt="none")
        query = self.authorize(browser, L, uri).query()
        self.assertEqual(query.get("error"), ["login_required"])
        self.assertNotIn("code", query)

    def test_sso_cookie_prompt_create_reaches_no_registration(self):
        # #16665: prompt=create is refused at PAR (test_prompt_create_refused_at_par); a front-channel
        # prompt=create added to a valid request_uri is refused cleanly too — never a 500, never a form.
        browser = self.sso_browser()
        uri, _ = self.request_uri(L, L_CB)
        resp = self.authorize(browser, L, uri, prompt="create")
        self.assertLess(resp.status, 500, resp.text[:200])
        self.assertNotIn("kc-register-form", resp.text)
        self.assertNotIn("code", resp.query())

    def test_registration_endpoint_answers_cleanly_for_a_non_mcp_client(self):
        # #16665 root cause: the registration form flow carried `webauthn-register-passwordless`
        # (a required action, not a FormAction) and every registration request was a 500.
        # Self-registration is OFF (ADR-0069: customers are provisioned by onboarding, user.id == partyId).
        browser = Browser(self.origin, self.browser_tls)
        resp = browser.follow(browser.request("GET", self.registrations_url + "?" + urllib.parse.urlencode(
            {"client_id": "local-cookie-seeder", "response_type": "code", "redirect_uri": "https://client.test/x",
             "scope": "openid"})))
        self.assertLess(resp.status, 500, resp.text[:200])
        self.assertNotIn("kc-register-form", resp.text)

    def test_sso_cookie_kc_action_and_hints_do_not_skip(self):
        browser = self.sso_browser()
        for extra in ({"kc_action": "UPDATE_PASSWORD"}, {"kc_action": "delete_account"}, {"kc_action": "UPDATE_EMAIL"},
                      {"kc_action": "webauthn-register-passwordless"}, {"login_hint": USER},
                      {"kc_idp_hint": "google"}, {"max_age": "999999"}):
            with self.subTest(**extra):
                uri, _ = self.request_uri(L, L_CB, **extra)
                self.assert_passkey_challenge(self.authorize(browser, L, uri), str(extra))

    def test_registration_unreachable_from_mcp_authorize(self):
        browser = self.sso_browser()
        uri, _ = self.request_uri(L, L_CB)
        self.assertNotIn("registrations", self.authorize(browser, L, uri).text)
        resp = browser.follow(browser.request("GET", self.registrations_url + "?" + urllib.parse.urlencode(
            {"client_id": L, "response_type": "code", "redirect_uri": L_CB, "scope": "openid"})))
        self.assertNotIn("kc-register-form", resp.text)

    # ---- D1 / D7.1 Tier L: DPoP ---------------------------------------------------------------
    def exchange_l(self, query, verifier, proof=True, key=None):
        headers = {"DPoP": self.proof(key)} if proof else {}
        return self.post(self.token_url, {"grant_type": "authorization_code", "client_id": L, "code": query["code"][0],
                                          "redirect_uri": L_CB, "code_verifier": verifier}, headers)

    def test_tier_l_requires_dpop_without_dpop_jkt(self):
        # The client attribute itself: no dpop_jkt at PAR, no proof at the token endpoint.
        query, verifier = self.code_for(L, L_CB)
        resp = self.exchange_l(query, verifier, proof=False)
        self.assertEqual(resp.status, 400, resp.text[:200])
        self.assertIn("DPoP", resp.text)

    def test_tier_l_dpop_jkt_at_par_binds_the_key(self):
        query, verifier = self.code_for(L, L_CB, dpop_jkt=self.dpop.thumbprint())
        other = EcKey(pathlib.Path(self.tmp.name) / "other.pem")
        resp = self.exchange_l(query, verifier, key=other)
        self.assertEqual(resp.status, 400, resp.text[:200])

    def test_tier_l_dpop_bound_tokens(self):
        query, verifier = self.code_for(L, L_CB, dpop_jkt=self.dpop.thumbprint())
        self.assertEqual(query.get("iss"), [self.iss], "RFC 9207 iss in the authorization response")
        resp = self.exchange_l(query, verifier)
        self.assertEqual(resp.status, 200, resp.text[:200])
        tokens = resp.json()
        access = claims(tokens["access_token"])
        self.assertEqual(tokens["token_type"], "DPoP")
        self.assertEqual(access["cnf"]["jkt"], self.dpop.thumbprint())
        self.assertEqual(access["aud"] if isinstance(access["aud"], list) else [access["aud"]], ["openbank-mcp-service"])
        self.assertEqual(access["azp"], L)
        self.assertEqual(access["party_id"], PARTY)
        self.assertNotIn("realm_access", access, "no realm role may reach an MCP token")
        self.assertLessEqual(access["exp"] - access["iat"], 300)
        refresh = tokens["refresh_token"]
        self.assertEqual(claims(refresh)["typ"], "Offline", "offline_access must yield an offline refresh token")
        no_proof = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": L, "refresh_token": refresh})
        self.assertEqual(no_proof.status, 400)
        rotated = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": L, "refresh_token": refresh},
                            {"DPoP": self.proof()})
        self.assertEqual(rotated.status, 200, rotated.text[:200])
        reuse = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": L, "refresh_token": refresh},
                          {"DPoP": self.proof()})
        self.assertEqual(reuse.status, 400, "a rotated refresh token must not be reusable")
        successor = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": L,
                                               "refresh_token": rotated.json()["refresh_token"]}, {"DPoP": self.proof()})
        self.assertEqual(successor.status, 400, "reuse must revoke the family")

    # ---- D1 / D7.2 Tier H: private_key_jwt at token AND refresh --------------------------------
    def test_tier_h_client_authentication_at_refresh(self):
        revocations_before = len(self.family_revocation_lines())
        query, verifier = self.code_for(H, H_CB)
        resp = self.post(self.token_url, {"grant_type": "authorization_code", "client_id": H, "code": query["code"][0],
                                          "redirect_uri": H_CB, "code_verifier": verifier, **self.client_auth()})
        self.assertEqual(resp.status, 200, resp.text[:200])
        tokens = resp.json()
        self.assertEqual(tokens["token_type"], "Bearer")
        access = claims(tokens["access_token"])
        self.assertEqual(access["aud"] if isinstance(access["aud"], list) else [access["aud"]], ["openbank-mcp-service"])
        refresh = tokens["refresh_token"]
        unauth = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": H, "refresh_token": refresh})
        self.assertIn(unauth.status, (400, 401))
        self.assertEqual(unauth.json().get("error"), "invalid_client")
        rotated = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": H, "refresh_token": refresh,
                                             **self.client_auth()})
        self.assertEqual(rotated.status, 200, rotated.text[:200])
        successor_token = rotated.json()["refresh_token"]
        reuse = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": H, "refresh_token": refresh,
                                           **self.client_auth()})
        self.assertEqual(reuse.status, 400)
        successor = self.post(self.token_url, {"grant_type": "refresh_token", "client_id": H,
                                               "refresh_token": successor_token, **self.client_auth()})
        self.assertEqual(successor.status, 400, "reuse must revoke the family (confidential client too)")
        # #16608: exactly one minimised line for the replay; the successor's refusal has another
        # reason and must not count. The fixture supplies a subject key, so no degraded WARN is due.
        self.assertNotIn("no subject-key configured", self.container_logs())
        lines = self.family_revocation_lines()
        self.assertEqual(len(lines) - revocations_before, 1, lines)
        line = lines[-1]
        self.assertRegex(line, r"event=mcp_refresh_family_revoked client_id=mcp-hosted-reference subject_ref=[0-9a-f]{32}$")
        for raw in (USER_ID, refresh, successor_token, access.get("sid"), "127.0.0.1"):
            if raw:
                self.assertNotIn(raw, line, "the minimised line must not contain a raw event field")

    def container_logs(self):
        logs = subprocess.run(["docker", "logs", self.container], capture_output=True, timeout=60)
        return (logs.stdout + logs.stderr).decode(errors="replace")

    def family_revocation_lines(self):
        return [line for line in self.container_logs().splitlines() if "event=mcp_refresh_family_revoked" in line]

    # ---- D1 amendment (#16666): two-key JWKS rotation keeps existing grants ---------------------
    def set_client_keys(self, client_id, *keys):
        """Replace a confidential client's INLINE key set, as a reviewed re-pin deploys it."""
        admin = {"Authorization": f"Bearer {self.admin_token()}", "Content-Type": "application/json"}
        base = f"{self.origin}/admin/realms/openbank-customers/clients"
        found = Browser(self.origin, self.browser_tls).request("GET", f"{base}?clientId={client_id}", headers=admin)
        client = found.json()[0]
        client["attributes"]["jwks.string"] = json.dumps(
            {"keys": [{**key.jwk(), "alg": "ES256", "use": "sig", "kid": kid} for key, kid in keys]})
        put = urllib.request.Request(f"{base}/{client['id']}", data=json.dumps(client).encode(), method="PUT",
                                     headers=admin)
        with urllib.request.urlopen(put, timeout=30, context=self.browser_tls) as resp:
            self.assertEqual(resp.status, 204)

    def set_tier_h_keys(self, *keys):
        self.set_client_keys(H, *keys)

    def refresh_h(self, refresh, key, kid):
        return self.post(self.token_url, {"grant_type": "refresh_token", "client_id": H, "refresh_token": refresh,
                                          **self.client_auth(key=key, kid=kid)})

    def test_tier_h_key_rotation_keeps_grants(self):
        """ADR-0385 D1 amendment: add the new key, platform switches, remove the old key — the
        grant issued under the old key keeps refreshing throughout, and the removed key is refused."""
        new_key = EcKey(pathlib.Path(self.tmp.name) / "h-rotated.pem")
        self.addCleanup(self.set_tier_h_keys, (self.hkey, "it-1"))
        query, verifier = self.code_for(H, H_CB)
        issued = self.post(self.token_url, {"grant_type": "authorization_code", "client_id": H, "code": query["code"][0],
                                            "redirect_uri": H_CB, "code_verifier": verifier, **self.client_auth()})
        self.assertEqual(issued.status, 200, issued.text[:200])
        refresh = issued.json()["refresh_token"]

        self.set_tier_h_keys((self.hkey, "it-1"), (new_key, "it-2"))  # 1. both keys pinned
        switched = self.refresh_h(refresh, new_key, "it-2")  # 2. the platform signs with the new key
        self.assertEqual(switched.status, 200, f"the old grant must refresh under the new key: {switched.text[:200]}")

        self.set_tier_h_keys((new_key, "it-2"))  # 3. the old key is removed
        refresh = switched.json()["refresh_token"]
        stale = self.refresh_h(refresh, self.hkey, "it-1")
        self.assertIn(stale.status, (400, 401), "a removed key must no longer authenticate the client")
        self.assertEqual(stale.json().get("error"), "invalid_client")
        after = self.refresh_h(refresh, new_key, "it-2")
        self.assertEqual(after.status, 200, f"the grant must survive the old key's removal: {after.text[:200]}")

    # ---- D1: no token exchange for an MCP client ----------------------------------------------
    def test_token_exchange_refused_for_mcp_client(self):
        # #16667: the image enables the legacy `token-exchange` (v1) feature for the bank's own app,
        # and v1 lets a confidential client exchange ITS OWN access token for a fresh access +
        # refresh token whatever `standard.token.exchange.enabled` says. The bank's
        # openbank-mcp-client-guard executor (any-client policy) refuses it for MCP clients.
        query, verifier = self.code_for(H, H_CB)
        resp = self.post(self.token_url, {"grant_type": "authorization_code", "client_id": H, "code": query["code"][0],
                                          "redirect_uri": H_CB, "code_verifier": verifier, **self.client_auth()})
        self.assertEqual(resp.status, 200, resp.text[:200])
        exchange = self.post(self.token_url, {
            "grant_type": "urn:ietf:params:oauth:grant-type:token-exchange", "client_id": H,
            "subject_token": resp.json()["access_token"],
            "subject_token_type": "urn:ietf:params:oauth:token-type:access_token",
            "requested_token_type": "urn:ietf:params:oauth:token-type:access_token", **self.client_auth()})
        self.assertIn(exchange.status, (400, 401, 403), exchange.text[:200])
        self.assertNotIn("access_token", exchange.text)
        self.assertNotIn("refresh_token", exchange.text)

    # ---- ADR-0385 D3: the withheld code ---------------------------------------------------------
    def expected_context(self, client, redirect_host, uri, page):
        expires = re.search(r'id="mcp-expires">([^<]+)<', page.text).group(1)
        expires_at = int(time.mktime(time.strptime(expires, "%Y-%m-%dT%H:%M:%SZ")) - time.timezone)
        canon = "\n".join(["openbank-mcp-connect-context/v1", f"client_id={client}", f"redirect_host={redirect_host}",
                           f"resource={RESOURCE}", "scopes=offline_access openid",
                           f"request_uri_sha256={hashlib.sha256(uri.encode()).hexdigest()}", f"expires_at={expires_at}"])
        return hashlib.sha256(canon.encode()).hexdigest()

    def test_code_not_issued_before_consume(self):
        browser, page, uri, _ = self.connect(L, L_CB)
        challenge = self.sca.for_request(uri)
        self.assertIsNotNone(challenge, "the passkey step must raise the SCA challenge")
        self.assertEqual(challenge["partyId"], PARTY, "the challenge belongs to the passkey user's party")
        self.assertEqual(challenge["payloadSha256"], self.expected_context(L, "127.0.0.1", uri, page),
                         "payloadSha256 is the canonical context of THIS request")
        self.assertNotIn(challenge["id"], page.text, "the challenge id never reaches the browser (D3.1)")
        self.assertIn("127.0.0.1", page.text)
        self.assertIn(RESOURCE, page.text)
        time.sleep(2.1)
        pending = self.poll(browser, page)
        self.assertTrue(self.is_waiting_page(pending), f"unapproved: still waiting, got {pending.status}")
        self.assertNotIn("code", pending.query())
        self.assertFalse(challenge["consumed"])
        # a forged challenge id in the form is ignored: the note is the only source
        time.sleep(2.1)
        forged = self.poll(browser, pending, challengeId=str(uuid.uuid4()))
        self.assertNotIn("code", forged.query())

    def test_poll_is_rate_limited(self):
        browser, page, _uri, _ = self.connect(L, L_CB)
        first = self.poll(browser, page)
        second = self.poll(browser, first)
        self.assertEqual(second.status, 429, "a poll within 2 s of the last is refused")
        self.assertNotIn("code", second.query())

    def test_two_concurrent_polls_issue_at_most_one_code(self):
        # ADR-0385 D3.5: a forked session issues at most one code. Measured on 26.8.1: Keycloak's own
        # session-code check already rejects the second POST of one page (400) or restarts the flow,
        # and in a minority of runs the flow restart lands on the winner too, so NO code is issued
        # although the challenge was spent — fail-closed, and a fresh connect is required. Both
        # outcomes satisfy "at most one"; "two codes" never may. The extension's cluster-wide
        # single-use claim is the line that holds across Keycloak nodes, which one container cannot
        # show (see the PR's known-positive notes).
        browser, page, uri, _ = self.connect(L, L_CB)
        challenge = self.sca.approve(uri)
        results, barrier = [], threading.Barrier(2)

        def racer():
            twin = Browser(self.origin)
            twin.cookies = dict(browser.cookies)
            barrier.wait()
            results.append(self.poll(twin, page))
        threads = [threading.Thread(target=racer) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(60)
        codes = [r for r in results if "code" in r.query()]
        self.assertEqual(len(results), 2)
        self.assertLessEqual(len(codes), 1, f"at most one code, got {[(r.status, r.location[:60]) for r in results]}")
        self.assertLessEqual(challenge["spent"], 1, "the challenge is spent at most once")
        if codes:
            self.assertEqual(challenge["spent"], 1, "a code only after a consume")
        time.sleep(2.1)
        for r in results:
            if self.is_waiting_page(r):
                self.assertNotIn("code", self.poll(browser, r).query(), "no second code after the race")

    def test_consume_then_issue_failure_yields_no_code_and_no_retry(self):
        browser, page, uri, _ = self.connect(L, L_CB)
        challenge = self.sca.approve(uri, corrupt=True)
        resp = self.poll(browser, page)
        self.assertNotIn("code", resp.query())
        self.assertTrue(challenge["consumed"], "the consume happened")
        consumes = challenge["consumes"]
        time.sleep(2.1)
        retry = self.poll(browser, page)
        self.assertNotIn("code", retry.query(), "a burned session never issues a code")
        self.assertEqual(challenge["consumes"], consumes, "and never consumes again")

    def test_session_past_its_lifespan_yields_no_code(self):
        browser, page, uri, _ = self.connect(L, L_CB)
        challenge = self.sca.approve(uri)
        time.sleep(SESSION_LIFESPAN_S + 1)
        resp = self.poll(browser, page)
        self.assertNotIn("code", resp.query())
        self.assertEqual(challenge["consumes"], 0, "an expired session never reaches the consume")
        self.assertFalse(challenge["consumed"])

    def test_app_denial_ends_the_session(self):
        # Review of #16672: only sca-service's specific "pending" code keeps the session waiting; a
        # final refusal (here: the customer denied in the app) ends it at once, fail-closed.
        browser, page, uri, _ = self.connect(L, L_CB)
        challenge = self.sca.deny(uri)
        resp = self.poll(browser, page)
        self.assertNotIn("code", resp.query())
        self.assertFalse(self.is_waiting_page(resp), "a denial must not keep the session waiting")
        consumes = challenge["consumes"]
        time.sleep(2.1)
        self.assertNotIn("code", self.poll(browser, page).query())
        self.assertEqual(challenge["consumes"], consumes, "a burned session never consumes again")

    def test_no_exchange_may_target_the_mcp_resource(self):
        # Review of #16672: whoever asks, a token for the MCP resource / audience is never minted
        # by exchange. Control first: the same non-MCP client's self-exchange succeeds (v1), so the
        # refusal below is the guard and not Keycloak's general refusal.
        def exchange(**extra):
            tok = self.post(self.token_url, {"grant_type": "client_credentials", "client_id": "it-exchanger",
                                              "client_secret": self.exchanger_secret}).json()["access_token"]
            return self.post(self.token_url, {
                "grant_type": "urn:ietf:params:oauth:grant-type:token-exchange", "client_id": "it-exchanger",
                "client_secret": self.exchanger_secret, "subject_token": tok,
                "subject_token_type": "urn:ietf:params:oauth:token-type:access_token",
                "requested_token_type": "urn:ietf:params:oauth:token-type:access_token", **extra})
        control = exchange()
        self.assertEqual(control.status, 200, f"control: a non-MCP self-exchange must succeed: {control.text[:200]}")
        for extra in ({"resource": RESOURCE}, {"audience": "openbank-mcp-service"}, {"audience": H}, {"audience": L}):
            with self.subTest(**extra):
                resp = exchange(**extra)
                self.assertIn(resp.status, (400, 401, 403), resp.text[:200])
                self.assertNotIn("access_token", resp.text)

    def admin_token(self):
        return self.post(f"{self.origin}/realms/master/protocol/openid-connect/token", {
            "grant_type": "password", "client_id": "admin-cli", "username": "it-admin",
            "password": self.admin_password}).json()["access_token"]

    def test_customer_cannot_set_party_id(self):
        # Review of #16672: party_id binds the MCP token and the SCA consume; the user profile
        # declares it admin-only, so the account API (what the account console and the
        # update-profile forms use) refuses or ignores a customer's attempt to set it.
        browser = Browser(self.origin)
        verifier = b64(secrets.token_bytes(32))
        page = browser.request("GET", self.auth_url + "?" + urllib.parse.urlencode({
            "client_id": "local-cookie-seeder", "response_type": "code", "redirect_uri": "https://client.test/x",
            "scope": "openid", "code_challenge": b64(hashlib.sha256(verifier.encode()).digest()),
            "code_challenge_method": "S256"}))
        action = html.unescape(re.search(r'id="kc-form-login"[^>]*action="([^"]+)"', page.text).group(1))
        code = browser.follow(browser.request("POST", action, {"username": USER, "password": self.password})).query()["code"][0]
        user_token = self.post(self.token_url, {"grant_type": "authorization_code", "client_id": "local-cookie-seeder",
                                                "code": code, "redirect_uri": "https://client.test/x",
                                                "code_verifier": verifier}).json()["access_token"]
        account = f"{self.iss}/account"
        auth = {"Authorization": f"Bearer {user_token}", "Accept": "application/json"}
        me = json.loads(urllib.request.urlopen(urllib.request.Request(account, headers=auth), timeout=30).read())
        self.assertNotIn("party_id", me.get("attributes") or {}, "party_id must not even be visible to the user")
        attempt = {**me, "attributes": {**(me.get("attributes") or {}), "party_id": [YOUNG_PARTY]}}
        req = urllib.request.Request(account, data=json.dumps(attempt).encode(), method="POST",
                                     headers={**auth, "Content-Type": "application/json"})
        try:
            status = urllib.request.urlopen(req, timeout=30).status
        except urllib.error.HTTPError as error:
            status = error.code
        users = json.loads(urllib.request.urlopen(urllib.request.Request(
            f"{self.origin}/admin/realms/openbank-customers/users?username={urllib.parse.quote(USER)}&exact=true",
            headers={"Authorization": f"Bearer {self.admin_token()}"}), timeout=30).read())
        self.assertEqual(users[0]["attributes"]["party_id"], [PARTY],
                         f"party_id must be unchanged after a user attempt (account API answered {status})")

    def test_edge_service_account_can_still_write_party_id(self):
        # Review of #16672: customer-edge's KeycloakAdminClient.setPartyIdAttribute PUTs the user's
        # profile fields with party_id merged, as a service account with manage-users. The admin-only
        # profile (edit: ["admin"]) must keep admitting that write.
        sa = self.post(self.token_url, {"grant_type": "client_credentials", "client_id": "it-edge-admin",
                                         "client_secret": self.edge_admin_secret, "scope": "kc-admin-api"}).json()["access_token"]
        auth = {"Authorization": f"Bearer {sa}"}
        users = json.loads(urllib.request.urlopen(urllib.request.Request(
            f"{self.origin}/admin/realms/openbank-customers/users?username={urllib.parse.quote(YOUNG_USER)}&exact=true",
            headers=auth), timeout=30).read())
        new_party = str(uuid.uuid4())
        url = f"{self.origin}/admin/realms/openbank-customers/users/{users[0]['id']}"
        # The edge's shape (KeycloakAdminClient.withPartyId): read the user, merge party_id, PUT it
        # back. A bare {"attributes": {...}} body is refused by Keycloak 26 with or without this
        # profile (email "required"), measured on 26.8.1 — which is why the edge no longer sends it.
        user = json.loads(urllib.request.urlopen(urllib.request.Request(url, headers=auth), timeout=30).read())

        def put(body):
            req = urllib.request.Request(url, data=json.dumps(body).encode(), method="PUT",
                                         headers={**auth, "Content-Type": "application/json"})
            try:
                return urllib.request.urlopen(req, timeout=30).status, ""
            except urllib.error.HTTPError as error:
                return error.code, error.read().decode(errors="replace")[:300]

        # A concurrent admin disable lands between the edge's GET and its PUT.
        self.assertEqual(put({**user, "enabled": False})[0], 204)
        try:
            # The edge's body (KeycloakAdminClient.withPartyId): the profile fields of the STALE
            # read, party_id merged, and no account state.
            body = {k: user[k] for k in ("username", "email", "firstName", "lastName") if k in user}
            body["attributes"] = {**(user.get("attributes") or {}), "party_id": [new_party]}
            status, detail = put(body)
            self.assertEqual(status, 204, f"the edge-shaped admin write must succeed: {detail}")
            after = json.loads(urllib.request.urlopen(urllib.request.Request(url, headers=auth), timeout=30).read())
            self.assertEqual(after["attributes"]["party_id"], [new_party])
            self.assertEqual(after["username"], YOUNG_USER, "the partial PUT must not wipe the user's identity")
            self.assertFalse(after["enabled"], "the party_id write must not re-enable a concurrently disabled user")
        finally:
            put({**user, "enabled": True, "attributes": {**(user.get("attributes") or {}), "party_id": [new_party]}})

    def test_young_passkey_refused(self):
        browser = Browser(self.origin)
        uri, _ = self.request_uri(L, L_CB)
        resp = self.assert_passkey(browser, self.authorize(browser, L, uri), key=self.young_passkey,
                                   cred_id=self.young_cred_id, user_id=YOUNG_USER_ID)
        self.assertNotIn("code", resp.query())
        self.assertFalse(self.is_waiting_page(resp), "a passkey younger than 72 h must not reach the SCA step")
        self.assertIsNone(self.sca.for_request(uri), "no challenge is raised for a young passkey")

class McpV2Admission(McpClientAdmission):
    V2 = True

    def test_chatgpt_cimd_discovery_is_scoped(self):
        template = json.loads((KC / "customers-realm-template.json").read_text())
        client = next(c for c in template["clients"] if c["clientId"] == "https://chatgpt.com/oauth/client.json")
        flow_id = client["authenticationFlowBindingOverrides"]["browser"]
        flow = next(f for f in template["authenticationFlows"] if f.get("id") == flow_id)
        pin = hashlib.sha256(client["attributes"]["jwks.string"].encode()).hexdigest()
        # Clone only the reviewed public ChatGPT registration and its flow into an isolated server.
        # This fixture never performs PAR on behalf of ChatGPT.
        fixture_client = {key: value for key, value in client.items()
                          if key not in {"secret", "protocolMappers", "optionalClientScopes", "defaultClientScopes"}}
        fixture = {"realm": "openbank-customers", "enabled": True, "sslRequired": "none",
                   "authenticationFlows": [{**flow, "authenticationExecutions": []}],
                   "clients": [fixture_client]}
        reads = {
            "oidc": "/realms/{realm}/.well-known/openid-configuration",
            "oauth": "/.well-known/oauth-authorization-server/realms/{realm}",
        }
        claim = "client_id_metadata_document_supported"

        def metadata(container, endpoint):
            response = run("docker", "exec", container, "bash", "-ceu",
                           'exec 3<>/dev/tcp/127.0.0.1/8080; '
                           'printf "GET %s HTTP/1.0\r\nHost: kc.open-bank.tech\r\nConnection: close\r\n\r\n" "$1" >&3; '
                           'cat <&3', "--", endpoint)
            headers, _, body = response.partition(b"\r\n\r\n")
            self.assertEqual(headers.splitlines()[0].split()[1], b"200", endpoint)
            document = json.loads(body)
            # Scope enumeration order varies across independent realm imports.
            document["scopes_supported"].sort()
            return document

        baseline, control = {}, {}
        for case, client_enabled, deployment_pin in (
            ("disabled", False, pin), ("missing-pin", True, None), ("approved", True, pin),
        ):
            with self.subTest(case=case):
                fixture_client["enabled"] = client_enabled
                realm_file = pathlib.Path(self.tmp.name) / f"cimd-{case}.json"
                realm_file.write_text(json.dumps(fixture))
                realm_file.chmod(0o644)
                container = "ob-mcp-cimd-test-" + secrets.token_hex(6)
                pin_option = [] if deployment_pin is None else [
                    "-e", f"MCP_CHATGPT_CIMD_STATIC_JWKS_SHA256={deployment_pin}",
                ]
                run("docker", "run", "--detach", "--name", container, "--network", "none", "--memory=1g",
                    "-e", "JAVA_OPTS_APPEND=-XX:ActiveProcessorCount=2",
                    "-v", f"{realm_file}:/opt/keycloak/data/import/cimd.json:ro",
                    "-v", f"{self.providers}:/opt/keycloak/providers:ro", *pin_option, self.image,
                    "start-dev", "--import-realm", f"--features={self.features}", "--hostname=https://kc.open-bank.tech")
                try:
                    deadline = time.monotonic() + 120
                    while True:
                        try:
                            metadata(container, reads["oidc"].format(realm="master"))
                            break
                        except (RuntimeError, AssertionError, ValueError, IndexError):
                            if time.monotonic() >= deadline:
                                self.fail(f"Disposable CIMD Keycloak did not become ready: {case}")
                            time.sleep(1)
                    for kind, endpoint in reads.items():
                        unrelated = metadata(container, endpoint.format(realm="master"))
                        self.assertNotIn(claim, unrelated)
                        customer = metadata(container, endpoint.format(realm="openbank-customers"))
                        self.assertNotIn("none", customer["token_endpoint_auth_methods_supported"])
                        if case == "disabled":
                            self.assertNotIn(claim, customer)
                            baseline[kind], control[kind] = customer, unrelated
                        else:
                            self.assertEqual(unrelated, control[kind])
                            if case == "approved":
                                self.assertIs(customer.pop(claim, None), True)
                            else:
                                self.assertNotIn(claim, customer)
                            self.assertEqual(customer, baseline[kind])
                finally:
                    run("docker", "rm", "-f", container)

    def test_v2_code_and_refresh_family(self):
        browser, waiting, uri, verifier = self.connect(L, L_CB, scope="openid", resource=RESOURCE,
                                                       dpop_jkt=self.dpop.thumbprint())
        approval = self.poll(browser, waiting)
        self.assertTrue(self.is_waiting_page(approval))
        self.assertNotIn("code", approval.query())
        self.sca.approve(uri, v2=True)
        time.sleep(2.1)
        callback = self.poll(browser, approval)
        self.assertIn("code", callback.query())
        self.assertEqual(self.sca.for_request(uri, v2=True)["spent"], 1)
        self.assertIsNotNone(self.authority.code)
        self.assertIsNone(self.authority.family)

        def grant(**values):
            return self.post(self.token_url, {"client_id": L, **values}, {"DPoP": self.proof()})

        def bound(response):
            self.assertEqual(response.status, 200)
            tokens = response.json()
            access, refresh = claims(tokens["access_token"]), claims(tokens["refresh_token"])
            self.assertEqual(access["iss"], self.iss)
            self.assertEqual(access["openbank_mcp_connection_id"], self.authority.connection)
            self.assertEqual(access["cnf"]["jkt"], self.dpop.thumbprint())
            self.assertEqual(refresh["cnf"]["jkt"], self.dpop.thumbprint())
            return tokens["refresh_token"], refresh["reuse_id"]

        first, family = bound(grant(grant_type="authorization_code", code=callback.query()["code"][0],
                                    code_verifier=verifier, redirect_uri=L_CB))
        self.assertIsNotNone(self.authority.family)
        rotated, same_family = bound(grant(grant_type="refresh_token", refresh_token=first))
        self.assertEqual(family, same_family)
        self.assertNotEqual(first, rotated)
        self.authority.revoked = True
        denied = grant(grant_type="refresh_token", refresh_token=rotated)
        self.assertEqual(denied.status, 400)
        self.assertEqual(denied.json(), {
            "error": "invalid_grant", "error_description": "MCP connection authority did not authorize token issuance",
        })
        self.assertEqual(self.authority.checks, [True, False])


class McpNativeEnrollmentAdmission(McpV2Admission):
    NATIVE = True

    def assert_native_poll(self, page):
        if page.status != 200 or 'id="native-mcp-check"' not in page.text:
            details = subprocess.run(("docker", "logs", self.container), capture_output=True, check=True)
            events = re.findall(r'stage=[A-Z_]+(?: reason=[A-Z_]+)?|error="[a-z_]+"', (details.stdout + details.stderr).decode())
            self.fail(f"native handoff did not wait (HTTP {page.status}, events {events})")

    def native_approval(self, scope):
        browser = Browser(self.origin, self.browser_tls)
        uri, verifier = self.request_uri(BANK, BANK_CB, scope=scope, resource=RESOURCE,
                                         dpop_jkt=self.dpop.thumbprint())
        page = self.authorize(browser, BANK, uri)
        self.assert_native_poll(page)
        action = html.unescape(re.search(r'id="native-mcp-check" method="post" action="([^"]+)"', page.text).group(1))
        handoff = re.search(r'name="handoff" value="([^"]+)"', page.text).group(1)
        waiting = browser.follow(browser.request("POST", action, {"handoff": handoff, "check": "1"}))
        self.assert_native_poll(waiting)
        self.assertNotIn("code", waiting.query())
        self.assertIsNone(self.authority.challenge)
        self.authority.native_proved = True
        time.sleep(2.1)
        action = html.unescape(re.search(r'id="native-mcp-check" method="post" action="([^"]+)"', waiting.text).group(1))
        sca = browser.follow(browser.request("POST", action, {"check": "1"}))
        self.assertTrue(self.is_waiting_page(sca), "proved app handoff must reach separate SCA")
        self.assertIn("Potvrďte vybrané účty", sca.text)
        self.assertIn("Confirm the selected accounts", sca.text)
        self.assertIn("requestSubmit();", sca.text)
        self.assertNotIn("I have approved it", sca.text)
        self.assertNotIn("code", sca.query())
        self.assertIsNotNone(self.authority.challenge)
        self.assertIsNone(self.authority.code)
        self.sca.approve(uri, v2=True)
        time.sleep(2.1)
        callback = self.poll(browser, sca)
        self.assertIn("code", callback.query())
        self.assertEqual(self.sca.for_request(uri, v2=True)["spent"], 1)
        tokens = self.post(self.token_url, {
            "grant_type": "authorization_code", "client_id": BANK, "code": callback.query()["code"][0],
            "redirect_uri": BANK_CB, "code_verifier": verifier, **self.client_auth(BANK),
        }, {"DPoP": self.proof()})
        self.assertEqual(tokens.status, 200, tokens.text if tokens.status != 200 else "")
        return browser, tokens.json()

    def test_native_sca_does_not_complete_browser_enrollment(self):
        disabled, _ = self.par(BANK, BANK_CB, scope=f"openid {HOSTED_SCOPE}", resource=RESOURCE,
                               dpop_jkt=self.dpop.thumbprint())
        self.assertEqual(disabled.status, 400)
        self.assertEqual(disabled.json()["error"], "invalid_scope")
        browser, response = self.native_approval("openid")
        access = self.assert_hosted_token_response(response)
        rotated = self.post(self.token_url, {
            "grant_type": "refresh_token", "client_id": BANK, "refresh_token": response["refresh_token"],
            **self.client_auth(BANK),
        }, {"DPoP": self.proof()})
        self.assertEqual(rotated.status, 200)
        next_response = rotated.json()
        next_access = self.assert_hosted_token_response(next_response)
        self.assertTrue(next_response["refresh_token"] != response["refresh_token"], "refresh must rotate")
        self.assertEqual((next_access["sub"], next_access["sid"]), (access["sub"], access["sid"]))

        user_info = Browser(self.origin, self.browser_tls).request("GET",
            f"{self.origin}/admin/realms/openbank-customers/users/{USER_ID}",
            headers={"Authorization": f"Bearer {self.admin_token()}"})
        self.assertEqual(user_info.status, 200)
        self.assertEqual(user_info.json()["requiredActions"], [WEB_ENROLLMENT])

        # Reuse the genuinely authenticated browser session for an ordinary client. Its code
        # remains withheld behind the stock browser enrollment despite the completed native link.
        verifier = b64(secrets.token_bytes(32))
        ordinary = browser.follow(browser.request("GET", self.auth_url + "?" + urllib.parse.urlencode({
            "client_id": "local-cookie-seeder", "response_type": "code", "redirect_uri": "https://client.test/x",
            "scope": "openid", "code_challenge": b64(hashlib.sha256(verifier.encode()).digest()),
            "code_challenge_method": "S256"})))
        self.assertEqual(ordinary.status, 200)
        self.assertIn('id="registerWebAuthn"', ordinary.text)
        self.assertNotIn("code", ordinary.query())

    def assert_hosted_token_response(self, response):
        # The facade independently verifies the public ES256 access credential against its pinned
        # EC key (ADR-0391), but Keycloak's INTERNAL refresh signature uses the realm's
        # non-exportable symmetric signing key.
        self.assertEqual(response["token_type"].lower(), "dpop")
        self.assertEqual(token_part(response["access_token"], 0)["alg"], "ES256")
        self.assertEqual(token_part(response["refresh_token"], 0)["alg"], "HS512")
        self.assertTrue(0 < response["refresh_expires_in"] <= 36000)
        access = claims(response["access_token"])
        self.assertEqual(access["openbank_mcp_connection_id"], self.authority.connection)
        self.assertEqual(access["cnf"]["jkt"], self.dpop.thumbprint())
        return access


class McpAbsoluteHostedAdmission(McpNativeEnrollmentAdmission):
    ABSOLUTE = True

    def test_hosted_refresh_survives_logout_and_key_rotation(self):
        self.check_hosted_lifetime("hosted_read_90d")

    def test_hosted_proposals_survive_logout_and_key_rotation(self):
        self.check_hosted_lifetime("hosted_read_propose_90d")

    def check_hosted_lifetime(self, lifecycle):
        self.authority.reset_connection()
        discovery = Browser(self.origin, self.browser_tls).request("GET", self.iss + "/.well-known/openid-configuration")
        self.assertEqual(discovery.status, 200)
        self.assertNotIn(HOSTED_SCOPE, discovery.json()["scopes_supported"])
        scopes = HOSTED_PROFILE_SCOPES[lifecycle]
        self.assertNotIn(scopes[0], discovery.json()["scopes_supported"])
        _, tokens = self.native_approval(" ".join(scopes))
        access = claims(tokens["access_token"])
        refresh = tokens["refresh_token"]
        self.assertEqual(claims(refresh)["typ"], "OpenBankHostedMcpRefresh")
        self.assertEqual(access["sid"], access["openbank_mcp_connection_id"])
        self.assertEqual(access["openbank_mcp_grant_lifecycle"], lifecycle)
        self.assertEqual(access["scope"].split(), scopes)
        self.assertEqual(access["openbank_mcp_grant_idle_seconds"], HOSTED_IDLE_SECONDS)
        self.assertEqual(claims(refresh)["openbank_mcp_grant_idle_seconds"], HOSTED_IDLE_SECONDS)
        self.assertEqual(claims(refresh)["exp"] - claims(refresh)["iat"], HOSTED_IDLE_SECONDS)
        self.assertLessEqual(access["exp"] - access["iat"], 300)
        self.assertEqual(access["openbank_mcp_grant_expires_at"] - access["openbank_mcp_grant_activated_at"], 7_776_000)

        logout = Browser(self.origin, self.browser_tls).request("POST",
            f"{self.origin}/admin/realms/openbank-customers/users/{USER_ID}/logout",
            headers={"Authorization": f"Bearer {self.admin_token()}"})
        self.assertEqual(logout.status, 204)

        new_key = EcKey(pathlib.Path(self.tmp.name) / f"{lifecycle}-rotated.pem")
        self.addCleanup(self.set_client_keys, BANK, (self.hkey, "it-1"))

        def redeem(grant_type, credential, key=None, kid="it-1"):
            return self.post(self.token_url, {
                "grant_type": grant_type, "client_id": BANK, "refresh_token": credential,
                **self.client_auth(BANK, key=key, kid=kid),
            }, {"DPoP": self.proof()})

        self.assertEqual(redeem("refresh_token", refresh).status, 400)
        self.set_client_keys(BANK, (self.hkey, "it-1"), (new_key, "it-2"))
        rotated = redeem(HOSTED_REFRESH_GRANT, refresh, key=new_key, kid="it-2")
        self.assertEqual(rotated.status, 200, rotated.text if rotated.status != 200 else "")
        replacement = rotated.json()
        self.assertNotEqual(refresh, replacement["refresh_token"])
        next_access = claims(replacement["access_token"])
        for key in ("sub", "sid", "azp", "aud", "cnf", "party_id", "openbank_mcp_connection_id",
                    "openbank_mcp_grant_lifecycle", "openbank_mcp_grant_activated_at", "openbank_mcp_grant_expires_at",
                    "scope", "openbank_mcp_grant_idle_seconds"):
            self.assertEqual(next_access[key], access[key], key)
        self.set_client_keys(BANK, (new_key, "it-2"))
        stale = redeem(HOSTED_REFRESH_GRANT, replacement["refresh_token"])
        self.assertIn(stale.status, (400, 401))
        self.assertEqual(stale.json().get("error"), "invalid_client")
        self.assertEqual(redeem(HOSTED_REFRESH_GRANT, refresh, key=new_key, kid="it-2").status, 400)
        self.authority.revoked = True
        self.assertEqual(redeem(HOSTED_REFRESH_GRANT, replacement["refresh_token"], key=new_key, kid="it-2").status, 400)


def load_tests(loader, _suite, _pattern):
    return unittest.TestSuite((
        loader.loadTestsFromTestCase(McpClientAdmission),
        McpV2Admission("test_v2_code_and_refresh_family"),
        McpV2Admission("test_chatgpt_cimd_discovery_is_scoped"),
        McpNativeEnrollmentAdmission("test_native_sca_does_not_complete_browser_enrollment"),
        McpAbsoluteHostedAdmission("test_hosted_refresh_survives_logout_and_key_rotation"),
        McpAbsoluteHostedAdmission("test_hosted_proposals_survive_logout_and_key_rotation"),
    ))


if __name__ == "__main__":
    unittest.main(verbosity=2)
