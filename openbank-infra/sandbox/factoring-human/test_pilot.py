# SPDX-License-Identifier: Apache-2.0
"""No real email, HTTP, privileges or signature. Actors only exist inside the test."""

import json
import sqlite3
import unittest
import uuid
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest.mock import Mock

from pilot import EDGE, IOS, PASSKEY, REALM, TTL_SECONDS, Enrollment, build_lab
from realm_admin import RealmAdmin
from status import pilot_status

HOSTS = (
    "https://factoring-lab-iam.example.invalid",
    "https://mobile.example.invalid",
    "https://factoring-lab-edge.example.invalid",
)


class IsolatedPilot(unittest.TestCase):
    def setUp(self):
        self.realm, self.config = build_lab(*HOSTS, HOSTS)
        self.client = Mock(
            base_url=HOSTS[0] + "/admin/realms/" + REALM, dedicated_installation=True
        )
        self.iam = RealmAdmin(self.client, self.config)
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.lab = Enrollment(self.config, self.iam, self.db)
        self.person, self.firm = self.lab.reserve("tester@example.invalid")
        self.subject = str(uuid.uuid4())

    def response(self, status, data=None):
        return Mock(
            status_code=status,
            headers={"Location": self.client.base_url + "/users/" + self.subject},
            json=lambda: data,
        )

    def send(self):
        self.client.request.side_effect = [self.response(201), self.response(204)]
        self.lab.send(self.person)
        create, deliver = self.client.request.call_args_list
        self.assertEqual(create.args, ("POST", "/users"))
        self.assertEqual(create.kwargs["json"]["username"], self.person)
        self.assertNotIn("credentials", create.kwargs["json"])
        self.assertEqual(
            deliver.args, ("PUT", "/users/" + self.subject + "/execute-actions-email")
        )
        self.assertEqual(deliver.kwargs["json"], ["VERIFY_EMAIL", PASSKEY])
        self.assertTrue(0 < deliver.kwargs["params"]["lifespan"] <= TTL_SECONDS)
        self.assertFalse(deliver.kwargs["allow_redirects"])

    def profile(self):
        return {
            "username": self.person,
            "id": self.subject,
            "enabled": True,
            "emailVerified": True,
            "email": "tester@example.invalid",
            "requiredActions": [],
        }

    def enroll(self):
        self.send()
        self.client.request.side_effect = [
            self.response(200, self.profile()),
            self.response(200, [{"type": "webauthn-passwordless"}]),
            self.response(
                200,
                {
                    "name": "ROLE_CUSTOMER",
                    "id": str(uuid.uuid4()),
                    "composite": False,
                    "clientRole": False,
                },
            ),
            self.response(204),
        ]
        self.assertEqual(self.lab.confirm(self.subject), (self.person, self.firm))
        self.assertEqual(
            self.client.request.call_args.kwargs["json"][0]["name"], "ROLE_CUSTOMER"
        )

    def test_isolated_issuer(self):
        self.assertFalse(self.realm["registrationAllowed"])
        self.assertEqual(self.realm["users"], [])
        (client,) = self.realm["clients"]
        self.assertEqual(client["clientId"], IOS)
        self.assertEqual(client["redirectUris"], [HOSTS[1] + "/app/oauth/callback"])
        self.assertEqual(client["attributes"]["pkce.code.challenge.method"], "S256")
        self.assertFalse(client["directAccessGrantsEnabled"])
        self.assertFalse(client["serviceAccountsEnabled"])
        self.assertFalse(client["fullScopeAllowed"])
        self.assertEqual(
            self.realm["webAuthnPolicyPasswordlessRpId"],
            "factoring-lab-iam.example.invalid",
        )
        self.assertEqual(
            self.realm["webAuthnPolicyPasswordlessUserVerificationRequirement"],
            "required",
        )
        self.assertEqual(self.config["audience"], EDGE)
        self.assertNotIn("offline_access", json.dumps(self.realm))
        self.assertEqual(self.config["activation"], "BLOCKED")
        for bad in (
            HOSTS[1],
            "https://id.example.invalid",
            HOSTS[0] + "/other",
            "http://localhost",
        ):
            with self.assertRaises(ValueError):
                build_lab(bad, *HOSTS[1:], HOSTS)
        with self.assertRaises(ValueError):
            RealmAdmin(
                Mock(
                    base_url=HOSTS[0] + "/admin/realms/master",
                    dedicated_installation=True,
                ),
                self.config,
            )

    def test_invite_and_provision_only_pending_company(self):
        self.enroll()
        self.assertEqual(
            self.db.execute("SELECT id,state FROM model_company").fetchall(),
            [(self.firm, "PENDING_KYB")],
        )
        with self.assertRaises(ValueError):
            self.lab.send(self.person)
        self.client.request.side_effect = [self.response(200, self.profile())]
        with self.assertRaises(ValueError):
            self.lab.confirm(self.subject)
        with self.assertRaises(sqlite3.IntegrityError):
            self.lab.reserve("tester@example.invalid")

    def test_ambiguous_delivery_is_not_replayed(self):
        self.client.request.side_effect = [self.response(201), TimeoutError()]
        with self.assertRaises(TimeoutError):
            self.lab.send(self.person)
        with self.assertRaises(ValueError):
            self.lab.send(self.person)
        self.assertEqual(self.client.request.call_count, 2)
        self.client.request.side_effect = [self.response(204)]
        self.lab.cancel(self.person)
        self.assertEqual(
            self.db.execute("SELECT state FROM model_company").fetchone(), ("CLOSED",)
        )

    def test_missing_passkey_or_changed_user_never_gets_a_role(self):
        self.send()
        for change in (
            {"emailVerified": False},
            {"username": self.firm},
            {"requiredActions": [PASSKEY]},
            {"enabled": False},
            {"email": "else@example.invalid"},
            {},
        ):
            self.client.request.side_effect = [
                self.response(200, self.profile() | change),
                self.response(200, [{"type": "password"}]),
            ]
            with self.assertRaises(ValueError):
                self.lab.confirm(self.subject)
            self.assertEqual(self.client.request.call_args.args[0], "GET")

    def test_expired_invitation(self):
        self.send()
        self.db.execute("UPDATE invitations SET deadline=unixepoch()")
        self.client.request.side_effect = [self.response(204)]
        with self.assertRaisesRegex(ValueError, "invitation expired"):
            self.lab.confirm(self.subject)
        self.assertEqual(
            self.db.execute("SELECT state,recipient FROM invitations").fetchone(),
            ("CANCELLED", "cancelled-" + self.person + "@invalid.invalid"),
        )
        self.assertEqual(
            self.client.request.call_args.kwargs["json"]["email"],
            "cancelled-" + self.subject + "@invalid.invalid",
        )

    def test_cancel_erases_invitation_email_and_allows_the_same_address_again(self):
        self.send()
        self.client.request.side_effect = [self.response(204)]
        self.lab.cancel(self.person)
        self.assertEqual(
            self.db.execute("SELECT recipient FROM invitations").fetchone()[0],
            "cancelled-" + self.person + "@invalid.invalid",
        )
        again, _firm = self.lab.reserve("tester@example.invalid")
        self.assertNotEqual(again, self.person)

    def test_enrolled_invitation_can_be_cancelled_and_loses_the_customer_role(self):
        self.enroll()
        role_id = str(uuid.uuid4())
        self.client.request.side_effect = [
            self.response(200, [{"name": "ROLE_CUSTOMER"}]),
            self.response(
                200,
                {
                    "name": "ROLE_CUSTOMER",
                    "id": role_id,
                    "composite": False,
                    "clientRole": False,
                },
            ),
            self.response(204),
            self.response(204),
        ]
        self.lab.cancel(self.person)
        methods = [call.args[0] for call in self.client.request.call_args_list[-4:]]
        self.assertEqual(methods, ["GET", "GET", "DELETE", "PUT"])
        self.assertEqual(
            self.db.execute("SELECT state FROM invitations").fetchone(), ("CANCELLED",)
        )
        self.assertEqual(
            self.db.execute("SELECT state FROM model_company").fetchone(), ("CLOSED",)
        )

    def test_enrolled_cancel_retry_removes_the_customer_role_after_a_failed_unassign(self):
        self.enroll()
        role_id = str(uuid.uuid4())
        self.client.request.side_effect = [
            self.response(200, [{"name": "ROLE_CUSTOMER"}]),
            self.response(
                200,
                {
                    "name": "ROLE_CUSTOMER",
                    "id": role_id,
                    "composite": False,
                    "clientRole": False,
                },
            ),
            RuntimeError("pilot provider did not confirm operation"),
        ]
        with self.assertRaises(RuntimeError):
            self.lab.cancel(self.person)
        self.assertEqual(
            self.db.execute("SELECT state FROM invitations").fetchone(), ("CANCELLED",)
        )
        self.client.request.side_effect = [
            self.response(200, [{"name": "ROLE_CUSTOMER"}]),
            self.response(
                200,
                {
                    "name": "ROLE_CUSTOMER",
                    "id": role_id,
                    "composite": False,
                    "clientRole": False,
                },
            ),
            self.response(204),
            self.response(204),
        ]
        self.lab.cancel(self.person)
        methods = [call.args[0] for call in self.client.request.call_args_list[-4:]]
        self.assertEqual(methods, ["GET", "GET", "DELETE", "PUT"])

    def test_reconcile_expired_closes_open_invitations(self):
        self.send()
        self.db.execute("UPDATE invitations SET deadline=unixepoch()")
        self.client.request.side_effect = [self.response(204)]
        self.assertEqual(self.lab.reconcile_expired(), 1)
        self.assertEqual(
            self.db.execute("SELECT state FROM invitations").fetchone(), ("CANCELLED",)
        )

    def activate_model(self):
        independent = Mock()
        independent.company_active.return_value = True
        self.lab.reconcile_company(self.firm, independent)
        independent.company_active.assert_called_once_with(self.firm)

    def test_creation_race_never_leaves_a_late_identity_enabled(self):
        def cancel_during_creation(*args, **kwargs):
            self.lab.cancel(self.person)
            self.client.request.side_effect = [self.response(204)]
            return self.response(201)

        self.client.request.side_effect = cancel_during_creation
        with self.assertRaisesRegex(ValueError, "reservation closed"):
            self.lab.send(self.person)
        self.assertEqual(self.client.request.call_count, 2)
        last = self.client.request.call_args
        self.assertEqual(last.args, ("PUT", "/users/" + self.subject))
        self.assertEqual(
            last.kwargs["json"],
            {
                "enabled": False,
                "email": "cancelled-" + self.subject + "@invalid.invalid",
                "emailVerified": False,
            },
        )
        self.assertEqual(
            self.db.execute("SELECT state,subject,recipient FROM invitations").fetchone(),
            ("CANCELLED", self.subject, "cancelled-" + self.person + "@invalid.invalid"),
        )

    def test_expiry_during_creation_closes_provider_even_if_first_cleanup_fails(self):
        def expire(*args, **kwargs):
            self.db.execute("UPDATE invitations SET deadline=unixepoch()")
            self.db.commit()
            self.client.request.side_effect = [TimeoutError()]
            return self.response(201)

        self.client.request.side_effect = expire
        with self.assertRaises(TimeoutError):
            self.lab.send(self.person)
        self.client.request.side_effect = [self.response(204)]
        self.lab.cancel(self.person)
        self.assertEqual(
            self.client.request.call_args.kwargs["json"],
            {
                "enabled": False,
                "email": "cancelled-" + self.subject + "@invalid.invalid",
                "emailVerified": False,
            },
        )
        self.assertEqual(self.client.request.call_count, 3)

    def personal_only(self):
        new = sqlite3.connect(":memory:")
        self.addCleanup(new.close)
        personal = self.config | {"deviceOnly": True}
        self.db = new
        self.lab = Enrollment(personal, self.iam, self.db)
        self.person = self.lab.reserve_device_only("tester@example.invalid")
        self.firm = None

    def test_phone_only_without_company_uses_original_bank_time(self):
        from permissions import permissions

        self.personal_only()
        self.enroll()
        self.assertEqual(
            self.db.execute("SELECT COUNT(*) FROM model_company").fetchone(), (0,)
        )
        bank = Mock()
        now = datetime(2026, 1, 1, 12, 30, 1, tzinfo=timezone.utc)
        record = {
            "id": str(uuid.uuid4()),
            "partyId": self.person,
            "enrolledAt": now,
            "revokedAt": None,
            "deviceSha256": "a" * 64,
        }

        def read(delta, records):
            return pilot_status(
                self.db, self.subject, self.person, "a" * 64, now + delta, records, bank
            )

        first = read(timedelta(), [record])
        self.assertEqual(first["deviceRegisteredAt"], "2026-01-01T12:30:01Z")
        self.assertEqual(first["eligibleAt"], "2026-01-04T12:30:01Z")
        for delta in [timedelta(days=2), timedelta(hours=72), timedelta(hours=73)]:
            later = read(delta, [record])
            for key in ["deviceRegisteredAt", "eligibleAt", "deviceSha256"]:
                self.assertEqual(later[key], first[key])
            for key in ["companyReady", "mandateReady", "signingReady"]:
                self.assertIs(later[key], False)
        for records in [
            [],
            [record, record],
            [dict(record, partyId=self.subject)],
            [dict(record, revokedAt=now)],
            [dict(record, deviceSha256="b" * 64)],
        ]:
            with self.assertRaises(PermissionError):
                read(timedelta(hours=73), records)
        with self.assertRaises(PermissionError):
            permissions(
                self.db, self.subject, self.person, str(uuid.uuid4()), now, bank
            )
        self.assertEqual(bank.method_calls, [])

    def test_device_only_and_business_installations_cannot_cross(self):
        with self.assertRaises(PermissionError):
            self.lab.reserve_device_only("second@example.invalid")
        with self.assertRaises(ValueError):
            Enrollment(self.config | {"deviceOnly": True}, self.iam, self.db)
        self.personal_only()
        with self.assertRaises(PermissionError):
            self.lab.reserve("other@example.invalid")
        with self.assertRaises(PermissionError):
            self.lab.reconcile_company(str(uuid.uuid4()), Mock())
        self.lab.cancel(self.person)
        with self.assertRaises(ValueError):
            self.lab.send(self.person)
        self.assertEqual(
            self.db.execute("SELECT COUNT(*) FROM model_company").fetchone(), (0,)
        )
        self.client.request.assert_not_called()

    def test_own_personal_phone_enrollment_uses_authoritative_customer_edge(self):
        from io import BytesIO

        from edge import PilotEdge

        self.personal_only()
        self.enroll()
        settings = self.config | {"deviceOnly": True}
        identity = Mock(issuer=settings["issuer"], dedicated_installation=True)
        identity.customer.return_value = SimpleNamespace(
            issuer=settings["issuer"],
            client=IOS,
            audiences={EDGE},
            subject=self.subject,
            party=self.person,
            scopes=set(settings["scopes"]),
            roles={"ROLE_CUSTOMER"},
            delegated=False,
        )
        bank = Mock(installation=settings["issuer"], dedicated_installation=True)
        bank.authorize.return_value = True
        import base64

        principal = identity.customer.return_value
        gateway = PilotEdge(settings, self.db, identity, bank)
        route = f"/customer/v1/sca/parties/{self.person}/devices"
        spki = base64.b64encode(bytes(range(91))).decode("ascii")
        dto = {"algorithm": "ES256", "credentialId": spki, "publicKey": spki}
        raw = json.dumps(dto).encode()

        def post(data=raw, **changes):
            env = {
                "wsgi.url_scheme": "https",
                "HTTP_HOST": settings["baseUrl"][8:],
                "REQUEST_METHOD": "POST",
                "PATH_INFO": route,
                "CONTENT_LENGTH": str(len(data)),
                "CONTENT_TYPE": "application/json",
                "wsgi.input": BytesIO(data),
            }
            sent = Mock()
            self.assertEqual(gateway(env | changes, sent), [b""])
            self.assertIn(
                ("Cache-Control", "private, no-store"), sent.call_args.args[1]
            )
            return sent.call_args.args[0][:3]

        self.assertEqual(
            post(PATH_INFO=route.replace(self.person, self.subject)), "403"
        )
        self.assertEqual(post(HTTP_X_ACTING_FOR=self.subject), "400")
        self.assertEqual(post(QUERY_STRING="x=1"), "400")
        self.assertEqual(post(CONTENT_LENGTH="1025"), "400")
        self.assertEqual(post(CONTENT_TYPE="text/plain"), "400")
        self.assertEqual(post(HTTP_TRANSFER_ENCODING="chunked"), "400")
        self.assertEqual(post(PATH_INFO=route + "/decisions"), "404")
        self.assertEqual(post(REQUEST_METHOD="GET"), "405")
        for bad in (
            raw[:-1],
            raw[:-1] + b',"algorithm":"ES256"}',
            json.dumps(dto | {"partyId": self.person}).encode(),
            json.dumps(dto | {"publicKey": "other"}).encode(),
            json.dumps(dto | {"algorithm": "RS256"}).encode(),
        ):
            self.assertEqual(post(bad), "400")
        principal.scopes.remove("sca:enroll-device")
        self.assertEqual(post(), "403")
        principal.scopes.add("sca:enroll-device")
        principal.subject = str(uuid.uuid4())
        self.assertEqual(post(), "403")
        principal.subject = self.subject
        bank.authorize.return_value = False
        self.assertEqual(post(), "403")
        bank.enroll.assert_not_called()
        bank.authorize.return_value = True
        bank.enroll.side_effect = [201, 200, 409, TimeoutError()]
        for expected in ["201", "200", "409", "503"]:
            self.assertEqual(post(), expected)
            bank.authorize.assert_called_with(
                principal, "customer.sca.enroll", self.person
            )
            bank.enroll.assert_called_with(principal, self.person, dto)
        self.assertEqual(bank.enroll.call_count, 4)
        bank.devices.assert_not_called()
        with self.db:
            self.db.execute("UPDATE invitations SET state='CANCELLED'")
        self.assertEqual(post(), "403")
        self.assertEqual(bank.enroll.call_count, 4)

    def test_device_only_gateway_cannot_use_company_representation(self):
        from edge import ROOT, PilotEdge

        self.personal_only()
        self.enroll()
        settings = self.config | {"deviceOnly": True}
        identity = Mock(issuer=settings["issuer"], dedicated_installation=True)
        identity.customer.return_value = SimpleNamespace(
            issuer=settings["issuer"],
            client=IOS,
            audiences={EDGE},
            subject=self.subject,
            party=self.person,
            scopes=set(settings["scopes"]),
            roles={"ROLE_CUSTOMER"},
            delegated=False,
        )
        bank = Mock(installation=settings["issuer"], dedicated_installation=True)
        bank.authorize.return_value = True
        import base64
        import hashlib

        sample = bytes(range(91))
        fingerprint = hashlib.sha256(sample).hexdigest()
        bank.devices.return_value = [
            {
                "id": str(uuid.uuid4()),
                "partyId": self.person,
                "enrolledAt": (
                    datetime.now(timezone.utc) - timedelta(days=4)
                ).isoformat(),
                "algorithm": "ES256",
                "credentialId": base64.b64encode(sample).decode("ascii"),
            }
        ]
        app = PilotEdge(settings, self.db, identity, bank)

        def get(path, **headers):
            env = {
                "wsgi.url_scheme": "https",
                "HTTP_HOST": settings["baseUrl"][8:],
                "REQUEST_METHOD": "GET",
                "PATH_INFO": ROOT + path,
            }
            sent = Mock()
            body = app(env | headers, sent)
            return sent.call_args.args[0][:3], body[0]

        self.assertEqual(
            get("permissions", HTTP_X_ACTING_FOR=str(uuid.uuid4()))[0], "403"
        )
        bank.snapshot.assert_not_called()
        device = {"HTTP_X_PILOT_DEVICE_SHA256": fingerprint}
        self.assertEqual(
            get("status", HTTP_X_ACTING_FOR=str(uuid.uuid4()), **device)[0], "400"
        )
        code, raw = get("status", **device)
        self.assertEqual(code, "200")
        self.assertFalse(json.loads(raw)["signingReady"])
        bank.company_active.assert_not_called()
        self.assertEqual(json.loads(raw)["deviceSha256"], fingerprint)
        self.assertNotIn(b"credentialId", raw)
        self.assertEqual(get("status", HTTP_X_PILOT_DEVICE_SHA256="f" * 64)[0], "403")
        original = bank.devices.return_value[0]
        for patch in (
            {"partyId": self.firm or str(uuid.uuid4())},
            {"revokedAt": "2026-03-01T12:00:00Z"},
            {"credentialId": original["credentialId"].rstrip("=")},
            {"algorithm": "RS256"},
            {"enrolledAt": "2026-03-01T12:00:00"},
        ):
            bank.devices.return_value = [original | patch]
            self.assertEqual(get("status", **device)[0], "403")
        bank.devices.return_value = [original]
        bank.authorize.return_value = False
        self.assertEqual(get("status", **device)[0], "403")

    def test_device_database_cannot_be_reopened_for_company_onboarding(self):
        from pilot import initialize, stage_company

        self.personal_only()
        with self.assertRaises(ValueError):
            Enrollment(self.config, self.iam, self.db)
        with self.assertRaises(ValueError):
            initialize(self.db, device_only=False)
        with self.assertRaises(ValueError), self.db:
            self.db.execute("BEGIN IMMEDIATE")
            stage_company(self.db)
        self.assertEqual(
            self.db.execute("SELECT COUNT(*) FROM model_company").fetchone(), (0,)
        )
        original = Enrollment(self.config | {"deviceOnly": True}, self.iam, self.db)
        self.assertTrue(original.device_only)
        self.assertEqual(
            self.db.execute("SELECT COUNT(*) FROM invitations").fetchone(), (1,)
        )
        self.client.request.assert_not_called()

    def test_bank_age_measures_72_elapsed_hours_across_both_dst_transitions(self):
        from zoneinfo import ZoneInfo

        self.personal_only()
        self.enroll()
        zone = ZoneInfo("Europe/Prague")
        for date in (
            datetime(2026, 3, 28, 12, tzinfo=zone),
            datetime(2026, 10, 24, 12, tzinfo=zone),
        ):
            with self.subTest(month=date.month):
                registration = {
                    "partyId": self.person,
                    "enrolledAt": date,
                    "revokedAt": None,
                    "deviceSha256": "a" * 64,
                }
                start = date.astimezone(timezone.utc)
                end = start + timedelta(hours=72)
                for delta in (-1, 0, 1):
                    now = (end + timedelta(seconds=delta)).astimezone(zone)
                    result = pilot_status(
                        self.db,
                        self.subject,
                        self.person,
                        "a" * 64,
                        now,
                        [registration],
                        Mock(),
                    )
                    self.assertEqual(
                        result["deviceRegisteredAt"],
                        start.isoformat().replace("+00:00", "Z"),
                    )
                    self.assertEqual(
                        result["eligibleAt"], end.isoformat().replace("+00:00", "Z")
                    )
                    self.assertEqual(
                        result["serverTime"],
                        now.astimezone(timezone.utc).isoformat().replace("+00:00", "Z"),
                    )
                    self.assertFalse(result["signingReady"])

    def test_device_package_starts_with_no_identity_or_company(self):
        import tempfile
        from pathlib import Path

        from prepare_lab import prepare

        with tempfile.TemporaryDirectory() as parent:
            dest = Path(parent).resolve() / "device-only"
            prepare(dest, HOSTS, device_only=True)
            cfg = json.loads((dest / "client.blocked.json").read_text())
            realm = json.loads((dest / "realm.json").read_text())
            self.assertNotIn("sca:decide", json.dumps(realm))
            self.assertEqual(len(realm["clients"]), 1)
            self.assertEqual(
                realm["clients"][0]["optionalClientScopes"],
                ["profile:read", "sca:enroll-device"],
            )
            self.assertTrue(cfg["deviceOnly"])
            self.assertEqual(cfg["activation"], "BLOCKED")
            with sqlite3.connect(
                (dest / "enrollment.sqlite").as_uri() + "?mode=ro", uri=True
            ) as db:
                self.addCleanup(db.close)
                self.assertEqual(
                    db.execute("SELECT COUNT(*) FROM invitations").fetchone(), (0,)
                )
                self.assertEqual(
                    db.execute("SELECT COUNT(*) FROM model_company").fetchone(), (0,)
                )

    def test_same_person_same_device_and_current_mandate(self):
        self.enroll()
        policy = Mock()
        policy.company_active.return_value = True
        policy.current_representation.return_value = True
        policy.current_signer.return_value = True
        registered = datetime(2026, 1, 1, tzinfo=timezone.utc)
        d = {
            "id": str(uuid.uuid4()),
            "partyId": self.person,
            "enrolledAt": registered,
            "revokedAt": None,
            "deviceSha256": "a" * 64,
        }

        def read(hours, devices, who=self.person):
            return pilot_status(
                self.db,
                self.subject,
                who,
                "a" * 64,
                registered + timedelta(hours=hours),
                devices,
                policy,
            )

        self.assertFalse(read(73, [d])["signingReady"])
        policy.current_signer.assert_not_called()
        self.activate_model()
        self.assertFalse(read(71, [d])["signingReady"])
        self.assertTrue(read(72, [d])["signingReady"])
        policy.current_signer.assert_called_once_with(self.person, self.firm, d["id"])
        policy.current_representation.return_value = False
        self.assertFalse(read(73, [d])["signingReady"])
        for records in [
            [],
            [d, d],
            [dict(d, revokedAt=registered)],
            [dict(d, partyId=self.firm)],
            [dict(d, deviceSha256="b" * 64)],
        ]:
            with self.assertRaises(PermissionError):
                read(73, records)
        with self.assertRaises(PermissionError):
            read(73, [d], self.firm)

    def test_decisions_are_independent_and_expire_with_mandate(self):
        from contextlib import nullcontext

        from permissions import permissions

        self.enroll()
        now = datetime.now(timezone.utc)
        case = SimpleNamespace(
            person=self.person,
            seller=self.firm,
            request_id=str(uuid.uuid4()),
            quote_id=str(uuid.uuid4()),
        )
        source = Mock()
        snapshot = Mock(
            authorized=True,
            company_active=True,
            valid_until=now + timedelta(seconds=18),
            cases=[case],
        )
        source.snapshot.return_value = nullcontext(snapshot)
        snapshot.current.return_value = True

        def ask(company=self.firm):
            return permissions(
                self.db,
                self.subject,
                self.person,
                company,
                now,
                source,
                clock=lambda: now,
            )

        def right(item, purpose):
            self.assertIs(item, case)
            return SimpleNamespace(
                allowed=purpose == "RECOVER", valid_until=now + timedelta(seconds=6)
            )

        snapshot.check.side_effect = right
        with self.assertRaises(PermissionError):
            ask()
        source.snapshot.assert_not_called()
        self.activate_model()
        snapshot.company_active = False
        with self.assertRaises(PermissionError):
            ask()
        snapshot.company_active = True
        result = ask()
        self.assertEqual(
            result["items"],
            [
                {
                    "requestId": case.request_id,
                    "quoteId": case.quote_id,
                    "canIssue": False,
                    "canSubmit": False,
                    "canRecover": True,
                }
            ],
        )
        self.assertEqual(snapshot.check.call_count, 3)
        self.assertEqual(
            result["validUntil"],
            (now + timedelta(seconds=6)).isoformat().replace("+00:00", "Z"),
        )
        with self.assertRaises(PermissionError):
            ask(str(uuid.uuid4()))
        with self.assertRaises(PermissionError):
            permissions(
                self.db,
                self.subject,
                self.person,
                self.firm,
                now,
                source,
                clock=lambda: now + timedelta(seconds=6),
            )
        snapshot.current.return_value = False
        with self.assertRaises(PermissionError):
            ask()
        snapshot.current.return_value = True
        snapshot.valid_until = now
        with self.assertRaises(PermissionError):
            ask()
        snapshot.valid_until = now + timedelta(seconds=12)
        snapshot.cases = [case, case]
        with self.assertRaises(PermissionError):
            ask()
        snapshot.cases = [case]
        snapshot.check.side_effect = TimeoutError()
        with self.assertRaises(TimeoutError):
            ask()

    def test_staged_company_and_configuration_are_private(self):
        import tempfile
        from pathlib import Path

        from prepare_lab import prepare

        with tempfile.TemporaryDirectory() as root:
            out = Path(root).resolve() / "lab"
            prepare(out, HOSTS)
            self.assertEqual(out.stat().st_mode & 0o777, 0o700)
            self.assertTrue(
                all(x.stat().st_mode & 0o777 == 0o600 for x in out.iterdir())
            )
            with self.assertRaises(FileExistsError):
                prepare(out, HOSTS)
            db = sqlite3.connect(out / "enrollment.sqlite")
            self.addCleanup(db.close)
            lab = Enrollment(self.config, self.iam, db)
            (company,) = db.execute("SELECT id FROM model_company").fetchone()
            with self.assertRaises(ValueError):
                lab.reserve("test@example.invalid", str(uuid.uuid4()))
            lab.reserve("test@example.invalid", company)
            with self.assertRaises(sqlite3.IntegrityError):
                lab.reserve("second@example.invalid", company)
            self.assertEqual(
                db.execute("SELECT count(*) FROM invitations").fetchone(), (1,)
            )
            self.client.request.assert_not_called()

    def test_gateway_only_reads_from_verified_caller(self):
        from contextlib import nullcontext

        from edge import ROOT, PilotEdge

        self.enroll()
        principal = SimpleNamespace(
            issuer=self.config["issuer"],
            client=IOS,
            audiences={EDGE},
            subject=self.subject,
            party=self.person,
            scopes={"profile:read"},
            roles={"ROLE_CUSTOMER"},
            delegated=False,
        )
        auth = Mock(issuer=self.config["issuer"], dedicated_installation=True)
        auth.customer.return_value = principal
        bank = Mock(installation=self.config["issuer"], dedicated_installation=True)
        bank.authorize.return_value = True
        self.activate_model()
        snap = Mock(
            company_active=True,
            authorized=True,
            valid_until=datetime.now(timezone.utc) + timedelta(seconds=30),
            cases=[],
        )
        snap.current.return_value = True
        bank.snapshot.return_value = nullcontext(snap)
        gateway = PilotEdge(self.config, self.db, auth, bank)

        def get(**changes):
            env = {
                "wsgi.url_scheme": "https",
                "HTTP_HOST": self.config["baseUrl"][8:],
                "REQUEST_METHOD": "GET",
                "PATH_INFO": ROOT + "permissions",
                "HTTP_X_ACTING_FOR": self.firm,
            }
            out = Mock()
            body = gateway(env | changes, out)
            self.assertIn(("Cache-Control", "private, no-store"), out.call_args.args[1])
            return out.call_args.args[0][:3], body[0]

        self.assertEqual(get(HTTP_HOST="other.example.invalid")[0], "404")
        self.assertEqual(get(REQUEST_METHOD="POST")[0], "405")
        self.assertEqual(get(QUERY_STRING="role=reviewer")[0], "400")
        self.assertEqual(get(HTTP_X_ACTING_FOR=str(uuid.uuid4()))[0], "403")
        self.assertEqual(get(HTTP_X_PILOT_DEVICE_SHA256="a" * 64)[0], "400")
        self.assertEqual(get()[0], "200")
        self.assertEqual(json.loads(get()[1])["items"], [])
        bank.authorize.return_value = False
        self.assertEqual(get(), ("403", b""))
        bank.authorize.return_value = True
        bank.snapshot.side_effect = TimeoutError()
        self.assertEqual(get(), ("503", b""))
        principal.roles.add("ROLE_ADMIN")
        self.assertEqual(get(), ("403", b""))
        auth.customer.return_value = None
        self.assertEqual(get(), ("401", b""))
        bank.installation = HOSTS[1]
        with self.assertRaises(ValueError):
            PilotEdge(self.config, self.db, auth, bank)


if __name__ == "__main__":
    unittest.main()
