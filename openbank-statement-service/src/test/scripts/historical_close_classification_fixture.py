# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Run the historical-close classification fixture (#17825) against synthetic facts."""

import json
from collections import Counter
from datetime import date
from decimal import Decimal
from uuid import UUID

BILLING = "BILLING_FEE", "service-account-openbank-billing"
INTEREST = "INTEREST_CAPITALIZATION", "service-account-openbank-interest"
TRUSTED_ORIGIN = {BILLING: "DEBIT", INTEREST: "CREDIT"}


def classify(finding, journal, lookup):
    if lookup == "SAME_POCKET_FX":
        return "FX_REPRESENTATION"
    if lookup == "EXISTING":
        return "EXISTING_TRANSACTION_REVIEW"
    if lookup != "ABSENT":
        return "INCOMPLETE"
    p = finding["posting"]
    if not journal or not isinstance(journal.get("synthetic"), bool):
        return "INCOMPLETE"
    if (
        journal["status"] != "POSTED"
        or journal["id"] != p["journalEntryId"]
        or journal["transactionId"] != p["transactionId"]
        or journal["entryDate"] != p["entryDate"]
    ):
        return "JOURNAL_MISMATCH"
    if journal["synthetic"]:
        return "SYNTHETIC_CANARY_EXCLUDED"
    delta = Decimal(p["delta"])
    side = "DEBIT" if delta < 0 else "CREDIT"
    if (
        delta == 0
        or sum(
            line["subAccountId"] == finding["accountId"]
            and line["currencyCode"] == finding["currency"]
            and line["side"] == side
            and Decimal(line["amount"]) == abs(delta)
            for line in journal["lines"]
        )
        != 1
    ):
        return "JOURNAL_MISMATCH"
    origin = journal["origin"]
    if not origin:
        return "OWNER_REVIEW_REQUIRED"
    expected_side = TRUSTED_ORIGIN.get((origin["kind"], origin["submitter"]))
    if not expected_side:
        return "FOREIGN_OR_UNSUPPORTED_ORIGIN"
    if side != expected_side:
        # JournalEntryResponse does not expose a compensating journal's link to its original.
        return "OWNER_REVIEW_REQUIRED"
    return "ELIGIBLE_FOR_OWNER_REVIEW"  # The owner still verifies description and authorization.


def report(sweep, journal_reads, transaction_lookups, start, end):
    findings = sweep["unbacked"]
    counts = Counter()
    identity_counts = Counter(p["posting"]["transactionId"] for p in findings)
    for row in findings:
        p = row["posting"]
        if not start <= date.fromisoformat(p["entryDate"]) <= end:
            counts["OUTSIDE_WINDOW"] += 1
        elif identity_counts[p["transactionId"]] != 1:
            counts["AMBIGUOUS_TRANSACTION_ID"] += 1
        else:
            counts[
                classify(
                    row,
                    journal_reads.get(p["journalEntryId"]),
                    transaction_lookups.get(p["transactionId"], "UNREAD"),
                )
            ] += 1
    complete = sweep["pocketErrors"] == 0 and not (
        counts["OUTSIDE_WINDOW"] or counts["INCOMPLETE"] or not sweep["pocketsChecked"]
    )
    return {
        "fixtureReadsComplete": complete,
        "pocketsChecked": sweep["pocketsChecked"],
        "pocketErrors": sweep["pocketErrors"],
        "findings": len(findings),
        "counts": {key: value for key, value in sorted(counts.items()) if value},
        "applyAuthorized": False,
        "admitted": 0,
    }


def fixture():
    # Mirrors UnbackedCheckResult and Ledger's journal read. Outcomes model independently read transaction existence.
    matches = [
        ("FEE", "DEBIT", BILLING, "ABSENT"),
        ("INTEREST", "CREDIT", INTEREST, "ABSENT"),
        ("FX", "DEBIT", None, "SAME_POCKET_FX"),
        ("LEGACY", "DEBIT", None, "ABSENT"),
        ("FOREIGN", "DEBIT", (BILLING[0], INTEREST[1]), "ABSENT"),
        ("MISMATCH", "DEBIT", BILLING, "ABSENT"),
        ("EXISTING", "DEBIT", BILLING, "EXISTING"),
        ("UNREAD", "DEBIT", BILLING, "UNREAD"),
        ("POSSIBLE_REVERSAL", "CREDIT", BILLING, "ABSENT"),
    ]
    rows, journals, lookups = [], {}, {}
    for idx, (kind, side, origin, lookup) in enumerate(matches, start=1):
        aid, jid, tid = (str(UUID(int=idx + i)) for i in (0, 100, 200))
        posting = {
            "journalEntryId": jid,
            "transactionId": tid,
            "entryDate": "2026-10-19",
            "delta": "-4.20" if side == "DEBIT" else "4.20",
        }
        rows.append({"accountId": aid, "currency": "CZK", "posting": posting})
        journals[jid] = {
            "id": jid,
            "status": "POSTED",
            "transactionId": tid,
            "entryDate": "2026-10-19",
            "lines": [
                {
                    "subAccountId": aid,
                    "side": side,
                    "currencyCode": "CZK",
                    "amount": "4.19" if kind == "MISMATCH" else "4.20",
                }
            ],
            "origin": {"kind": origin[0], "submitter": origin[1]} if origin else None,
            "synthetic": False,
        }
        lookups[tid] = lookup
    return (
        {"pocketsChecked": len(matches), "pocketErrors": 0, "unbacked": rows},
        journals,
        lookups,
    )


if __name__ == "__main__":
    if not __debug__:
        raise SystemExit("Run the fixture without Python optimization.")
    sweep, ledger, lookups = fixture()
    start, end = date(2026, 8, 1), date(2026, 11, 30)
    check = report(sweep, ledger, lookups, start, end)
    assert check["counts"] == {
        "ELIGIBLE_FOR_OWNER_REVIEW": 2,
        "EXISTING_TRANSACTION_REVIEW": 1,
        "FOREIGN_OR_UNSUPPORTED_ORIGIN": 1,
        "FX_REPRESENTATION": 1,
        "INCOMPLETE": 1,
        "JOURNAL_MISMATCH": 1,
        "OWNER_REVIEW_REQUIRED": 2,
    }
    assert not check["fixtureReadsComplete"]
    lookups[sweep["unbacked"][-2]["posting"]["transactionId"]] = "EXISTING"
    first = ledger[sweep["unbacked"][0]["posting"]["journalEntryId"]]
    first["synthetic"] = True
    canary = report(sweep, ledger, lookups, start, end)
    assert canary["counts"]["SYNTHETIC_CANARY_EXCLUDED"] == 1
    assert canary["fixtureReadsComplete"]
    first["synthetic"] = False
    assert report(sweep, ledger, lookups, start, end)["fixtureReadsComplete"]
    first = ledger[sweep["unbacked"][0]["posting"]["journalEntryId"]]
    del first["synthetic"]
    assert not report(sweep, ledger, lookups, start, end)["fixtureReadsComplete"]
    first["synthetic"] = False
    sweep["pocketErrors"] = 1
    assert not report(sweep, ledger, lookups, start, end)["fixtureReadsComplete"]
    sweep["unbacked"].append(sweep["unbacked"][0])
    assert (
        report(sweep, ledger, lookups, start, end)["counts"]["AMBIGUOUS_TRANSACTION_ID"]
        == 2
    )
    assert not check["applyAuthorized"] and check["admitted"] == 0
    print(json.dumps(check, sort_keys=True))
