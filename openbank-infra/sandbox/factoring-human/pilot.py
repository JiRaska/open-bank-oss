# SPDX-License-Identifier: Apache-2.0
"""Isolated test installation only. No cluster client or shared realm import."""

import copy
import json
import re
import uuid
from pathlib import Path
from urllib.parse import urlsplit

REALM = "factoring-human-lab"
IOS = "factoring-human-ios"
EDGE = "factoring-human-edge"
PASSKEY = "webauthn-register-passwordless"
TTL_SECONDS = 900
TEMPLATE = (
    Path(__file__).resolve().parents[2]
    / "gitops/components/keycloak/customers-realm-template.json"
)


def one(rows, key, value):
    (row,) = [row for row in rows if row[key] == value]
    return copy.deepcopy(row)


def origin(value):
    parsed = urlsplit(value)
    host = parsed.hostname or ""
    if (
        value != "https://" + host
        or len(host) > 253
        or "." not in host
        or not re.fullmatch(r"[a-z]{2,63}", host.split(".")[-1])
        or any(
            not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", item)
            for item in host.split(".")
        )
    ):
        raise ValueError("canonical HTTPS origin required")
    return host


def build_lab(iam, mobile, edge, approved_origins):
    """Render for a NEW installation. Never import or mutate the shared realm."""
    hosts = [origin(url) for url in (iam, mobile, edge)]
    if len(set(hosts)) != 3 or (iam, mobile, edge) != approved_origins:
        raise ValueError("unapproved deployment")
    source = json.loads(TEMPLATE.read_text())
    shared = source["webAuthnPolicyPasswordlessRpId"]
    if any(h == shared or h.endswith("." + shared) for h in (hosts[0], hosts[2])):
        raise ValueError("shared bank domain")
    if any(not h.startswith("factoring-lab-") for h in (hosts[0], hosts[2])):
        raise ValueError("dedicated hosts required")
    app = one(source["clients"], "clientId", "openbank-app")
    aud = {
        "name": EDGE,
        "protocol": "openid-connect",
        "protocolMapper": "oidc-audience-mapper",
        "config": {
            "included.client.audience": EDGE,
            "access.token.claim": "true",
            "id.token.claim": "false",
        },
    }
    party_mapper = one(app["protocolMappers"], "name", "party-id")
    # The login name is a server-generated immutable party UUID, never supplied by the tester.
    party_mapper["protocolMapper"] = "oidc-usermodel-property-mapper"
    party_mapper["config"]["user.attribute"] = "username"
    mapper = one(app["protocolMappers"], "name", "realm-roles")
    mapper["config"]["claim.name"] = "realm_access.roles"
    customer = one(source["roles"]["realm"], "name", "ROLE_CUSTOMER")
    if customer.get("composite") or customer.get("composites"):
        raise ValueError("unexpected customer privileges")
    verify = one(source["requiredActions"], "alias", "VERIFY_EMAIL")
    verify["enabled"] = True
    verify["priority"] = 1
    key = one(source["requiredActions"], "alias", PASSKEY)
    key["priority"] = 2
    for item in (verify, key):
        item["defaultAction"] = False
    callback = mobile + "/app/oauth/callback"
    client = {
        "clientId": IOS,
        "enabled": True,
        "publicClient": True,
        "protocol": "openid-connect",
        "standardFlowEnabled": True,
        "implicitFlowEnabled": False,
        "directAccessGrantsEnabled": False,
        "serviceAccountsEnabled": False,
        "fullScopeAllowed": False,
        "redirectUris": [callback],
        "webOrigins": [],
        "attributes": {"pkce.code.challenge.method": "S256"},
        "defaultClientScopes": ["profile"],
        "optionalClientScopes": ["profile:read", "sca:enroll-device", "sca:decide"],
        "protocolMappers": [
            party_mapper,
            one(app["protocolMappers"], "name", "sub"),
            mapper,
            aud,
        ],
    }
    realm = {
        "realm": REALM,
        "enabled": True,
        "sslRequired": "all",
        "registrationAllowed": False,
        "loginWithEmailAllowed": True,
        "resetPasswordAllowed": False,
        "editUsernameAllowed": False,
        "duplicateEmailsAllowed": False,
        "rememberMe": False,
        "verifyEmail": True,
        "accessTokenLifespan": 180,
        "actionTokenGeneratedByAdminLifespan": TTL_SECONDS,
        "revokeRefreshToken": True,
        "refreshTokenMaxReuse": 0,
        "bruteForceProtected": True,
        "roles": {"realm": [{"name": customer["name"]}]},
        "requiredActions": [verify, key],
        "browserFlow": "openbank-passkey-browser",
        "authenticationFlows": [
            one(source["authenticationFlows"], "alias", alias)
            for alias in ["openbank-passkey-browser", "openbank-passkey-forms"]
        ],
        "clientScopes": [
            one(source["clientScopes"], "name", name)
            for name in ["profile", "sca:enroll-device", "sca:decide"]
        ]
        + [
            {
                "name": "profile:read",
                "protocol": "openid-connect",
                "attributes": {"include.in.token.scope": "true"},
            }
        ],
        "clients": [client],
        "users": [],
        "scopeMappings": [{"client": IOS, "roles": ["ROLE_CUSTOMER"]}],
        "defaultDefaultClientScopes": ["profile"],
        "defaultOptionalClientScopes": [],
    }
    for name in (
        "webAuthnPolicyPasswordlessSignatureAlgorithms",
        "webAuthnPolicyPasswordlessUserVerificationRequirement",
        "webAuthnPolicyPasswordlessRequireResidentKey",
        "webAuthnPolicyPasswordlessAuthenticatorAttachment",
    ):
        realm[name] = source[name]
    realm["webAuthnPolicyPasswordlessRpId"] = hosts[0]
    realm["webAuthnPolicyPasswordlessRpEntityName"] = "Factoring Lab"
    issuer = iam + "/realms/" + REALM
    return realm, {
        "issuer": issuer,
        "audience": EDGE,
        "clientId": IOS,
        "redirectUri": callback,
        "baseUrl": edge,
        "scopes": ["openid", "profile", "profile:read", "sca:enroll-device"],
        "activation": "BLOCKED",
    }


def canonical_id(raw):
    value = uuid.UUID(raw)
    if str(value) != raw or value.version != 4:
        raise ValueError("expected canonical random UUID")
    return raw


def require_installation_mode(db, device_only):
    if type(device_only) is not bool or db.execute(
        "SELECT device_only FROM installation WHERE singleton=1"
    ).fetchall() != [(int(device_only),)]:
        raise ValueError("pilot database mode mismatch")


def initialize(db, *, device_only=False):
    if db.in_transaction or db.isolation_level is None or type(device_only) is not bool:
        raise ValueError("dedicated transactional database required")
    db.execute("PRAGMA foreign_keys=ON")
    with db:
        db.execute("BEGIN IMMEDIATE")
        tables = {
            r[0]
            for r in db.execute(
                "SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'"
            )
        }
        if tables:
            if "installation" not in tables:
                raise ValueError("fresh pilot database required")
            require_installation_mode(db, device_only)
            return
        db.execute("""CREATE TABLE installation (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            device_only INTEGER NOT NULL CHECK(device_only IN (0,1))
        )""")
        db.execute("INSERT INTO installation VALUES(1,?)", (int(device_only),))
        db.execute("""
        CREATE TABLE IF NOT EXISTS model_company (
          id TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE,
          state TEXT NOT NULL CHECK(state IN ('PENDING_KYB','VERIFIED','CLOSED'))
        );
        """)
        db.execute("""
        CREATE TABLE IF NOT EXISTS invitations (
          person TEXT PRIMARY KEY, company TEXT UNIQUE REFERENCES model_company(id),
          device_only INTEGER NOT NULL CHECK(device_only IN (0,1) AND device_only=(company IS NULL)),
          recipient TEXT NOT NULL UNIQUE COLLATE NOCASE, subject TEXT UNIQUE,
          state TEXT NOT NULL CHECK(state IN ('RESERVED','ISSUING','SENT','ENROLLED','CANCELLED')),
          deadline INTEGER NOT NULL
        );
    """)


def stage_company(db):
    if not db.in_transaction:
        raise ValueError("transaction required")
    require_installation_mode(db, False)
    company = str(uuid.uuid4())
    db.execute(
        "INSERT INTO model_company VALUES (?,?,'PENDING_KYB')",
        (company, "Pilot CZ " + company[:8]),
    )
    return company


class Enrollment:
    """Trusted operator boundary for one dedicated installation, with no public admin API."""

    def __init__(self, config, keycloak, db):
        # The host provides a realm-scoped admin client and a private installation DB.
        if (
            config["clientId"] != IOS
            or config["audience"] != EDGE
            or keycloak.issuer != config["issuer"]
            or keycloak.realm != REALM
            or not keycloak.issuer.endswith("/realms/" + REALM)
            or not origin(keycloak.issuer.removesuffix("/realms/" + REALM)).startswith(
                "factoring-lab-"
            )
        ):
            raise ValueError("wrong provider")
        if getattr(keycloak, "isolated", False) is not True:
            raise ValueError("isolated provider required")
        self.device_only = config.get("deviceOnly", False)
        if type(self.device_only) is not bool:
            raise ValueError("invalid pilot mode")
        self.iam = keycloak
        self.db = db
        initialize(self.db, device_only=self.device_only)
        if (
            self.device_only
            and self.db.execute("SELECT 1 FROM model_company LIMIT 1").fetchone()
        ):
            raise ValueError("personal installation requires a fresh database")

    def reserve(self, verified_recipient, company=None):
        """One human pre-verified by the lab owner. No name, registration number or real company."""
        return self._reserve(verified_recipient, company, device_only=False)

    def reserve_device_only(self, verified_recipient):
        """A separate personal invitation cannot carry or acquire a business assignment."""
        return self._reserve(verified_recipient, None, device_only=True)[0]

    def _reserve(self, verified_recipient, company, *, device_only):
        if self.device_only != device_only:
            raise PermissionError("invitation mode mismatch")
        if len(verified_recipient) > 254 or not re.fullmatch(
            r"[a-z0-9._+-]+@[a-z0-9.-]+[.][a-z]{2,63}", verified_recipient
        ):
            raise ValueError("expected verified delivery address")
        person = str(uuid.uuid4())
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            if not device_only and company is None:
                company = stage_company(self.db)
            if (
                not device_only
                and not self.db.execute(
                    """SELECT 1 FROM model_company
                    WHERE id=? AND state='PENDING_KYB'""",
                    (canonical_id(company),),
                ).fetchone()
            ):
                raise ValueError("company unavailable")
            self.db.execute(
                """INSERT INTO invitations(person,company,device_only,recipient,subject,state,deadline) VALUES
                (?,?,?,?,NULL,'RESERVED',unixepoch()+?)""",
                (person, company, int(device_only), verified_recipient, TTL_SECONDS),
            )
        return person, company

    def send(self, person):
        # Reserve first. Ambiguous delivery always requires manual reconciliation.
        with self.db:
            row = self.db.execute(
                """UPDATE invitations SET state='ISSUING'
                WHERE person=? AND state='RESERVED' AND deadline>unixepoch()
                RETURNING recipient""",
                (canonical_id(person),),
            ).fetchone()
            if not row:
                raise ValueError("no unused reservation")
        profile = {
            "username": person,
            "email": row[0],
            "emailVerified": False,
            "enabled": True,
            "requiredActions": ["VERIFY_EMAIL", PASSKEY],
        }
        subject = canonical_id(self.iam.create_user(profile))
        # Persist a late provider result even if cancellation won. That keeps
        # disablement retryable without resending the invitation.
        with self.db:
            left = self.db.execute(
                """UPDATE invitations SET subject=?
                WHERE person=? AND state IN ('ISSUING','CANCELLED') AND subject IS NULL
                RETURNING CASE WHEN state='ISSUING' THEN deadline-unixepoch() ELSE 0 END""",
                (subject, person),
            ).fetchone()
        if not left or left[0] <= 0:
            self.iam.erase_user(subject)
            raise ValueError("reservation closed")
        self.iam.execute_actions_email(
            subject, ["VERIFY_EMAIL", PASSKEY], lifespan=left[0]
        )
        with self.db:
            delivered = self.db.execute(
                """UPDATE invitations SET state='SENT'
                WHERE person=? AND state='ISSUING' AND deadline>unixepoch()""",
                (person,),
            ).rowcount
        if delivered != 1:
            self.iam.erase_user(subject)
            raise ValueError("delivery uncertain")

    def reconcile_company(self, company, authority):
        """Operator-side sync only. A closed firm must stay closed."""
        if self.device_only:
            raise PermissionError("no commercial access in device installation")
        company = canonical_id(company)
        if authority.company_active(company) is not True:
            raise PermissionError("company verification missing")
        with self.db:
            if (
                self.db.execute(
                    """UPDATE model_company SET state='VERIFIED'
                WHERE id=? AND state='PENDING_KYB' AND EXISTS (
                    SELECT 1 FROM invitations WHERE company=? AND state='ENROLLED'
                )""",
                    (company, company),
                ).rowcount
                != 1
            ):
                raise PermissionError("unassigned company")

    def confirm(self, subject):
        """Confirm using the provider's authoritative record, never the invitation URL."""
        subject = canonical_id(subject)
        expired = self.db.execute(
            """SELECT person FROM invitations
                WHERE subject=? AND state='SENT' AND deadline<=unixepoch()""",
            (subject,),
        ).fetchone()
        if expired:
            self.cancel(expired[0])
            raise ValueError("invitation expired")
        user = self.iam.get_user(subject)
        with self.db:
            row = self.db.execute(
                """SELECT person,company,recipient FROM invitations
                    WHERE subject=? AND state='SENT' AND deadline>unixepoch()""",
                (subject,),
            ).fetchone()
            if (
                not row
                or user.get("id") != subject
                or user.get("enabled") is not True
                or user.get("emailVerified") is not True
                or user.get("email") != row[2]
                or user.get("username") != row[0]
                or user.get("requiredActions") != []
                or "webauthn-passwordless" not in self.iam.credential_types(subject)
            ):
                raise ValueError("identity enrolment incomplete")
            if (
                self.db.execute(
                    """UPDATE invitations SET state='ENROLLED'
                    WHERE subject=? AND state='SENT' AND deadline>unixepoch()""",
                    (subject,),
                ).rowcount
                != 1
            ):
                raise ValueError("invitation expired")
            # The pilot edge also requires a completed membership record.
            self.iam.assign_customer(subject)
            return row[:2]

    def reconcile_expired(self):
        """Close every invitation whose deadline has passed and erase leftover identity."""
        people = [
            row[0]
            for row in self.db.execute(
                """SELECT person FROM invitations
                    WHERE state IN ('RESERVED','ISSUING','SENT') AND deadline<=unixepoch()"""
            )
        ]
        for person in people:
            self.cancel(person)
        return len(people)

    def cancel(self, person):
        person = canonical_id(person)
        tombstone = "cancelled-" + person + "@invalid.invalid"
        with self.db:
            row = self.db.execute(
                """SELECT subject,company,state FROM invitations
              WHERE person=? AND state IN ('RESERVED','ISSUING','SENT','ENROLLED','CANCELLED')""",
                (person,),
            ).fetchone()
            if not row:
                raise ValueError("not an open invitation")
            self.db.execute(
                """UPDATE invitations SET state='CANCELLED', recipient=?
              WHERE person=?""",
                (tombstone, person),
            )
            self.db.execute(
                "UPDATE model_company SET state='CLOSED' WHERE id=?", (row[1],)
            )
        if row[0]:
            # Retry after CANCELLED must still drop ROLE_CUSTOMER if the first
            # enrolled offboarding failed after the invitation row was closed.
            if row[2] in ("ENROLLED", "CANCELLED"):
                self.iam.unassign_customer(row[0])
            self.iam.erase_user(row[0])
