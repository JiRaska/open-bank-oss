# SPDX-License-Identifier: Apache-2.0
"""Read model for the dedicated edge. All arguments except the hash come from bank authorities."""

import base64
import hashlib
import re
from datetime import datetime, timedelta, timezone

from pilot import canonical_id

MIN_AGE = timedelta(hours=72)


def bank_devices(person, records):
    """Project bank-owned EnrolledDeviceResponse records. Never accept device data from the phone."""
    if type(records) is not list:
        raise PermissionError("missing device list")
    owned = []
    for row in records:
        if canonical_id(row["partyId"]) != person:
            raise PermissionError("unexpected device owner")
        if row.get("revokedAt") is not None or row["algorithm"] != "ES256":
            continue
        # The dedicated iOS client uses the same canonical padded SPKI DER as both
        # credential identifier and public key. Other authenticators cannot start this age.
        reference = row["credentialId"]
        if not isinstance(reference, str) or len(reference) != 124:
            continue
        try:
            spki = base64.b64decode(reference, validate=True)
        except ValueError:
            continue
        if len(spki) != 91 or base64.b64encode(spki).decode("ascii") != reference:
            continue
        stamp = datetime.fromisoformat(row["enrolledAt"])
        if stamp.utcoffset() is None:
            raise PermissionError("unavailable device clock")
        owned.append(
            {
                "id": canonical_id(row["id"]),
                "partyId": person,
                "revokedAt": None,
                "enrolledAt": stamp,
                "deviceSha256": hashlib.sha256(spki).hexdigest(),
            }
        )
    return owned


def pilot_status(db, subject, party, fingerprint, now, registrations, decisions):
    """Call only after OIDC, edge authorization and the party check. Never a source of grants."""
    if not re.fullmatch("[a-f0-9]{64}", fingerprint):
        raise ValueError("bad device reference")
    row = db.execute(
        """SELECT i.company,c.state FROM invitations i LEFT JOIN model_company c ON c.id=i.company
        WHERE i.subject=? AND i.person=? AND i.state='ENROLLED'
          AND ((i.device_only=1 AND i.company IS NULL)
            OR (i.device_only=0 AND c.state IN ('PENDING_KYB', 'VERIFIED')))""",
        (canonical_id(subject), canonical_id(party)),
    ).fetchone()
    if not row:
        raise PermissionError("unassigned")
    company, state = row
    matches = [
        d
        for d in registrations
        if d["partyId"] == party
        and d["revokedAt"] is None
        and d["deviceSha256"] == fingerprint
    ]
    if len(matches) != 1 or now.utcoffset() is None:
        raise PermissionError("unavailable")
    registered = matches[0]["enrolledAt"]
    if registered.utcoffset() is None:
        raise PermissionError("missing bank timezone")
    now = now.astimezone(timezone.utc)
    registered = registered.astimezone(timezone.utc)
    if registered > now:
        raise PermissionError("invalid registration")
    eligible = registered + MIN_AGE
    ready = state == "VERIFIED" and decisions.company_active(company) is True
    mandate = ready and decisions.current_representation(party, company) is True
    signing = (
        mandate
        and now >= eligible
        and decisions.current_signer(party, company, matches[0]["id"]) is True
    )

    def utc(value):
        return value.isoformat().replace("+00:00", "Z")

    return {
        "serverTime": utc(now),
        "deviceRegisteredAt": utc(registered),
        "eligibleAt": utc(eligible),
        "deviceSha256": fingerprint,
        "companyReady": ready,
        "mandateReady": mandate,
        "signingReady": signing,
    }
