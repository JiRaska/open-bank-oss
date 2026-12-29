# SPDX-License-Identifier: Apache-2.0
"""Only a private read model. No customer, staff, journal or signer mutation ports."""

from datetime import datetime, timedelta, timezone

from pilot import canonical_id

READ_TTL = timedelta(seconds=30)
ACTIONS = {"canIssue": "ISSUE", "canSubmit": "SUBMIT", "canRecover": "RECOVER"}


def permissions(
    db,
    subject,
    party,
    acting_for,
    now,
    source,
    *,
    clock=lambda: datetime.now(timezone.utc),
):
    """Use only the authenticated subject and party from the verified edge. No client case IDs."""
    row = db.execute(
        """SELECT 1 FROM invitations i JOIN model_company c ON c.id=i.company
        WHERE i.subject=? AND i.person=? AND i.company=? AND i.state='ENROLLED' AND c.state='VERIFIED'""",
        (canonical_id(subject), canonical_id(party), canonical_id(acting_for)),
    ).fetchone()
    if not row or not now.tzinfo:
        raise PermissionError("unassigned")
    expires = now + READ_TTL
    # Snapshot includes current bank authorizations, revocation and Delegation revisions.
    with source.snapshot(party, acting_for) as snapshot:
        if snapshot.authorized is not True or snapshot.company_active is not True:
            raise PermissionError("representation unavailable")
        expires = min(expires, snapshot.valid_until)
        items = []
        seen = set()
        for case in snapshot.cases:
            key = canonical_id(case.request_id), canonical_id(case.quote_id)
            if (
                case.seller != acting_for
                or case.person != party
                or key in seen
                or key[0] == key[1]
                or len(items) >= 20
            ):
                raise PermissionError("inconsistent work list")
            seen.add(key)
            flags = {}
            for name, purpose in ACTIONS.items():
                decision = snapshot.check(case, purpose)
                if decision.allowed is not True and decision.allowed is not False:
                    raise RuntimeError("missing decision")
                flags[name] = decision.allowed
                if decision.allowed:
                    expires = min(expires, decision.valid_until)
            if any(flags.values()):
                items.append(dict(requestId=key[0], quoteId=key[1], **flags))
        if snapshot.current() is not True:
            raise PermissionError("outdated decision")

    finished = clock()
    if not finished.tzinfo or not now <= finished < expires:
        raise PermissionError("decision expired during read")

    def utc(dt):
        return dt.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")

    return {
        "partyId": party,
        "companyId": acting_for,
        "serverTime": utc(finished),
        "validUntil": utc(expires),
        "items": items,
    }
