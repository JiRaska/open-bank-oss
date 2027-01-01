# SPDX-License-Identifier: Apache-2.0
"""Restricted WSGI adapter, intended exclusively for the standalone pilot gateway."""

import base64
import json
import re
from datetime import datetime, timezone

from permissions import permissions
from pilot import EDGE, IOS, REALM, canonical_id, origin, require_installation_mode
from status import bank_devices, pilot_status

ROOT = "/customer/v1/pilot/"
READS = {ROOT + "status": "DEVICE_STATUS", ROOT + "permissions": "CASE_PERMISSIONS"}


ENROLL = re.compile(r"/customer/v1/sca/parties/([0-9a-f-]{36})/devices")
MAX_BODY = 1024


def unique_fields(pairs):
    values = dict(pairs)
    if len(values) != len(pairs):
        raise ValueError("ambiguous device")
    return values


def enrollment_body(env):
    """Only the fixed ES256 iOS DTO. SCA owns key validation and persistence."""
    length = env.get("CONTENT_LENGTH", "")
    if (
        env.get("CONTENT_TYPE", "").lower()
        not in ("application/json", "application/json; charset=utf-8")
        or env.get("HTTP_CONTENT_ENCODING")
        or not re.fullmatch(r"[1-9][0-9]{0,3}", length)
        or int(length) > MAX_BODY
    ):
        raise ValueError("invalid device request")
    data = env["wsgi.input"].read(int(length))
    if len(data) != int(length):
        raise ValueError("incomplete body")
    device = json.loads(data.decode("utf-8"), object_pairs_hook=unique_fields)
    if (
        type(device) is not dict
        or device.keys() != {"algorithm", "credentialId", "publicKey"}
        or device["algorithm"] != "ES256"
        or not isinstance(device["credentialId"], str)
        or len(device["credentialId"]) != 124
        or device["credentialId"] != device["publicKey"]
    ):
        raise ValueError("incompatible device")
    encoded = device["publicKey"]
    der = base64.b64decode(encoded, validate=True)
    if len(der) != 91 or base64.b64encode(der).decode("ascii") != encoded:
        raise ValueError("invalid encoding")
    return device


class PilotEdge:
    """Trusted ports must be supplied by a reviewed lab deployment, never by HTTP parameters."""

    def __init__(self, config, db, oidc, bank):
        self.issuer = config["issuer"]
        authority = self.issuer.removesuffix("/realms/" + REALM)
        if (
            not self.issuer.endswith("/realms/" + REALM)
            or not origin(authority).startswith("factoring-lab-")
            or not origin(config["baseUrl"]).startswith("factoring-lab-")
            or authority == config["baseUrl"]
            or config["audience"] != EDGE
            or config["clientId"] != IOS
            or oidc.issuer != self.issuer
            or bank.installation != self.issuer
            or oidc.dedicated_installation is not True
            or bank.dedicated_installation is not True
        ):
            raise ValueError("incompatible installation")
        self.device_only = config.get("deviceOnly", False)
        if type(self.device_only) is not bool:
            raise ValueError("invalid pilot mode")
        require_installation_mode(db, self.device_only)
        if self.device_only and not callable(getattr(bank, "enroll", None)):
            raise ValueError("dedicated customer enrollment required")
        self.db = db
        self.oidc = oidc
        self.bank = bank
        self.host = origin(config["baseUrl"])

    def __call__(self, env, start_response):
        def reply(status, body=None):
            data = (
                b""
                if body is None
                else json.dumps(body, separators=(",", ":")).encode()
            )
            start_response(
                status,
                [
                    ("Content-Type", "application/json"),
                    ("Cache-Control", "private, no-store"),
                    ("Content-Length", str(len(data))),
                ],
            )
            return [data]

        path = env.get("PATH_INFO")
        enrollment = ENROLL.fullmatch(path or "") if self.device_only else None
        if (
            env.get("wsgi.url_scheme") != "https"
            or env.get("HTTP_HOST") != self.host
            or (not enrollment and path not in READS)
            or env.get("SCRIPT_NAME", "") != ""
        ):
            return reply("404 Not Found")
        if env.get("REQUEST_METHOD") != ("POST" if enrollment else "GET"):
            return reply("405 Method Not Allowed")
        if (
            env.get("QUERY_STRING")
            or (not enrollment and env.get("CONTENT_LENGTH") not in ("", None, "0"))
            or env.get("HTTP_TRANSFER_ENCODING")
        ):
            return reply("400 Bad Request")
        company = env.get("HTTP_X_ACTING_FOR")
        device = env.get("HTTP_X_PILOT_DEVICE_SHA256")
        if (company is not None, device is not None) != (
            (path == ROOT + "permissions"),
            (path == ROOT + "status"),
        ):
            return reply("400 Bad Request")
        try:
            # Delegate signature, JWKS rotation and time checks to the configured bank provider.
            principal = self.oidc.customer(
                env.get("HTTP_AUTHORIZATION"), self.issuer, EDGE, IOS
            )
            if principal is None:
                return reply("401 Unauthorized")
            if (
                principal.issuer != self.issuer
                or principal.client != IOS
                or EDGE not in principal.audiences
                or principal.roles != {"ROLE_CUSTOMER"}
                or principal.delegated is not False
                or "profile:read" not in principal.scopes
            ):
                raise PermissionError()
            person, subject = (
                canonical_id(principal.party),
                canonical_id(principal.subject),
            )
            if company is not None and (
                self.device_only or canonical_id(company) == person
            ):
                raise PermissionError()
            if enrollment:
                if (
                    person != enrollment[1]
                    or "sca:enroll-device" not in principal.scopes
                    or not self.db.execute(
                        """SELECT 1 FROM invitations WHERE subject=? AND person=?
                           AND state='ENROLLED' AND device_only=1 AND company IS NULL""",
                        (subject, person),
                    ).fetchone()
                    or self.bank.authorize(principal, "customer.sca.enroll", person)
                    is not True
                ):
                    raise PermissionError()
                try:
                    body = enrollment_body(env)
                except (ValueError, RecursionError):
                    return reply("400 Bad Request")
                # The isolated customer edge still applies its own policy, audit and
                # SCA ownership checks. Never translate conflicts into a successful retry.
                code = self.bank.enroll(principal, person, body)
                if type(code) is not int:
                    return reply("503 Service Unavailable")
                return reply(
                    {
                        200: "200 OK",
                        201: "201 Created",
                        400: "400 Bad Request",
                        401: "401 Unauthorized",
                        403: "403 Forbidden",
                        409: "409 Conflict",
                    }.get(code, "503 Service Unavailable")
                )
            if self.bank.authorize(principal, READS[path], company) is not True:
                raise PermissionError()
            now = datetime.now(timezone.utc)
            if company is None:
                result = pilot_status(
                    self.db,
                    subject,
                    person,
                    device,
                    now,
                    bank_devices(person, self.bank.devices(person)),
                    self.bank,
                )
            else:
                result = permissions(self.db, subject, person, company, now, self.bank)
            return reply("200 OK", result)
        except (ValueError, PermissionError):
            return reply("403 Forbidden")
        except (
            OSError,
            RuntimeError,
            KeyError,
            TypeError,
            AttributeError,
            ArithmeticError,
        ):
            return reply("503 Service Unavailable")
