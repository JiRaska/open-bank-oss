# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

from __future__ import annotations

import hashlib
import pathlib
import sys
import unittest
from decimal import Decimal
from types import SimpleNamespace

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "perf/scripts"))

from adr_0356_verified_fixture import FixtureVerificationError, verify_owned_funded_binding

PARTY_A = "11111111-1111-4111-8111-111111111111"
PARTY_B = "11111111-1111-4111-8111-111111111112"
IDS = (
    "22222222-2222-4222-8222-222222222221",
    "22222222-2222-4222-8222-222222222222",
    "22222222-2222-4222-8222-222222222223",
    "22222222-2222-4222-8222-222222222224",
    "22222222-2222-4222-8222-222222222225",
    "22222222-2222-4222-8222-222222222226",
)


def binding(ids: tuple[str, ...] = IDS):
    return SimpleNamespace(
        run_id="33333333-3333-4333-8333-333333333333",
        manifest_sha256=hashlib.sha256(b"owned local manifest").hexdigest(),
        currency="CZK",
        funding_amount="1000000.00",
        independent_account_ids=ids[:4],
        contention_account_ids=ids[4:],
    )


def observation(account_id: str, *, party_id: str = PARTY_A, booked: str = "1000000.00", available: str = "1000000.00"):
    return {
        "account_http_status": 200,
        "account": {"id": account_id, "partyId": party_id, "currencyCode": "CZK", "status": "ACTIVE"},
        "access_http_status": 200,
        "access": [{"source": "OWNER", "partyId": party_id}],
        "balance_http_status": 200,
        "balance": {"balances": [{
            "accountId": account_id,
            "currency": "CZK",
            "bookedAmount": booked,
            "availableAmount": available,
            "reservedAmount": "0.00",
            "pendingAmount": "0.00",
        }]},
    }


def owner_assignments(ids: tuple[str, ...] = IDS):
    return {
        "schema_version": 1,
        "source": "open-bank-oss/perf/k6/money-path-write-benchmark",
        "independent_groups": [
            {"party_id": PARTY_A, "account_ids": list(ids[:2])},
            {"party_id": PARTY_B, "account_ids": list(ids[2:4])},
        ],
        "contention_groups": [{"party_id": PARTY_B, "account_ids": list(ids[4:6])}],
    }


def observations(ids: tuple[str, ...] = IDS):
    parties = {**{account_id: PARTY_A for account_id in ids[:2]}, **{account_id: PARTY_B for account_id in ids[2:]}}
    return {account_id: observation(account_id, party_id=parties[account_id]) for account_id in ids}


class VerifiedFixtureTest(unittest.TestCase):
    def test_binds_multiple_party_groups_only_after_owner_and_funding_checks(self):
        verified = verify_owned_funded_binding(
            binding(), owner_assignments=owner_assignments(), observations=observations(),
            required_funding=Decimal("1000000.00"),
        )
        self.assertEqual(verified.independent_account_ids, IDS[:4])
        self.assertEqual(verified.contention_account_ids, IDS[4:])
        self.assertEqual(verified.independent_groups[0].party_id, PARTY_A)
        self.assertEqual(verified.independent_groups[1].party_id, PARTY_B)
        self.assertEqual(verified.contention_groups[0].party_id, PARTY_B)
        self.assertEqual(len(verified.account_evidence), len(IDS))
        self.assertEqual({item.party_id for item in verified.account_evidence}, {PARTY_A, PARTY_B})

    def test_rejects_distinct_owner_inside_declared_party_group(self):
        evidence = observations()
        evidence[IDS[2]] = observation(IDS[2], party_id=PARTY_A)
        with self.assertRaisesRegex(FixtureVerificationError, "all belong to the authenticated Party"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )

    def test_rejects_missing_booked_funding(self):
        evidence = observations()
        evidence[IDS[0]] = observation(IDS[0], booked="999999.99")
        with self.assertRaisesRegex(FixtureVerificationError, "booked Balance is below"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )

    def test_rejects_missing_available_funding_even_when_booked_is_sufficient(self):
        evidence = observations()
        evidence[IDS[0]] = observation(IDS[0], available="999999.99")
        with self.assertRaisesRegex(FixtureVerificationError, "available Balance is below"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )

    def test_rejects_duplicate_accounts_across_manifest_pools(self):
        duplicate_ids = (IDS[0], IDS[1], IDS[2], IDS[3], IDS[0], IDS[5])
        with self.assertRaisesRegex(FixtureVerificationError, "unique across both pools"):
            verify_owned_funded_binding(
                binding(duplicate_ids), owner_assignments=owner_assignments(), observations=observations(),
                required_funding="1000000.00",
            )

    def test_rejects_incomplete_edge_observation(self):
        evidence = observations()
        evidence.pop(IDS[5])
        with self.assertRaisesRegex(FixtureVerificationError, "exactly one fresh Edge observation"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )

    def test_rejects_pending_or_reserved_credit(self):
        evidence = observations()
        evidence[IDS[1]]["balance"]["balances"][0]["reservedAmount"] = "0.01"
        with self.assertRaisesRegex(FixtureVerificationError, "no pending or reserved"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )

    def test_rejects_owner_access_from_another_party(self):
        evidence = observations()
        evidence[IDS[1]]["access"] = [{"source": "OWNER", "partyId": PARTY_B}]
        with self.assertRaisesRegex(FixtureVerificationError, "does not prove"):
            verify_owned_funded_binding(
                binding(), owner_assignments=owner_assignments(), observations=evidence,
                required_funding="1000000.00",
            )


if __name__ == "__main__":
    unittest.main()
