# SPDX-License-Identifier: Apache-2.0
"""Read-only WSGI adapter, intended exclusively for the standalone pilot gateway."""

import json
from datetime import datetime, timezone

from permissions import permissions
from pilot import EDGE, IOS, REALM, canonical_id, origin, require_installation_mode
from status import bank_devices, pilot_status

ROOT = "/customer/v1/pilot/"
READS = {ROOT + "status": "DEVICE_STATUS", ROOT + "permissions": "CASE_PERMISSIONS"}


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
        if (
            env.get("wsgi.url_scheme") != "https"
            or env.get("HTTP_HOST") != self.host
            or path not in READS
            or env.get("SCRIPT_NAME", "") != ""
        ):
            return reply("404 Not Found")
        if env.get("REQUEST_METHOD") != "GET":
            return reply("405 Method Not Allowed")
        if (
            env.get("QUERY_STRING")
            or env.get("CONTENT_LENGTH") not in ("", None, "0")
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
