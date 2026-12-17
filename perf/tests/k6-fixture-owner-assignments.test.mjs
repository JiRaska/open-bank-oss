// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import assert from "node:assert/strict";
import test from "node:test";
import { buildFixtureOwnerAssignments } from "../k6/fixture-owner-assignments.mjs";

const PARTY_A = "11111111-1111-4111-8111-111111111111";
const PARTY_B = "11111111-1111-4111-8111-111111111112";
const IDS = [
  "22222222-2222-4222-8222-222222222221",
  "22222222-2222-4222-8222-222222222222",
  "22222222-2222-4222-8222-222222222223",
  "22222222-2222-4222-8222-222222222224",
  "22222222-2222-4222-8222-222222222225",
  "22222222-2222-4222-8222-222222222226",
];

function plan() {
  return {
    schema_version: 1,
    independent_parties: [
      { party_id: PARTY_A, account_count: 2 },
      { party_id: PARTY_B, account_count: 2 },
    ],
    contention_parties: [{ party_id: PARTY_B, account_count: 2 }],
  };
}

test("maps separate Party groups to exact independent and contention pools", () => {
  const result = buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), plan());
  assert.deepEqual(result, {
    schema_version: 1,
    source: "open-bank-oss/perf/k6/money-path-write-benchmark",
    independent_groups: [
      { party_id: PARTY_A, account_ids: IDS.slice(0, 2) },
      { party_id: PARTY_B, account_ids: IDS.slice(2, 4) },
    ],
    contention_groups: [{ party_id: PARTY_B, account_ids: IDS.slice(4) }],
  });
});

test("fails closed for missing, repeated, or incomplete Party assignments", () => {
  assert.throws(() => buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), {
    ...plan(), independent_parties: [],
  }), /prepared Party groups/);
  assert.throws(() => buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), {
    ...plan(), independent_parties: [{ party_id: PARTY_A, account_count: 2 }, { party_id: PARTY_A, account_count: 2 }],
  }), /repeat a Party/);
  assert.throws(() => buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), {
    ...plan(), contention_parties: [{ party_id: PARTY_B, account_count: 3 }],
  }), /exactly cover/);
  assert.throws(() => buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), {
    ...plan(), independent_parties: [{ party_id: PARTY_A, account_count: 1 }, { party_id: PARTY_B, account_count: 3 }],
  }), /at least two accounts/);
});

test("rejects duplicate or noncanonical account identities across pools", () => {
  assert.throws(() => buildFixtureOwnerAssignments(IDS.slice(0, 4), [IDS[0], IDS[5]], plan()), /unique across both pools/);
  assert.throws(() => buildFixtureOwnerAssignments(["not-an-account-id", ...IDS.slice(1, 4)], IDS.slice(4), plan()), /canonical UUIDs/);
});
