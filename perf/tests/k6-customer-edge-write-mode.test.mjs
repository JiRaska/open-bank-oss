// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import test from "node:test";
import {
  buildSamePartyTransferPairs,
  customerTransferRequest,
  parseCustomerPartyTokens,
  validateCustomerEdgeOrigin,
} from "../k6/customer-edge-write-mode.mjs";

const PARTY_ONE = "11111111-1111-4111-8111-111111111111";
const PARTY_TWO = "22222222-2222-4222-8222-222222222222";
const ACCOUNTS_ONE = [
  "33333333-3333-4333-8333-333333333331",
  "33333333-3333-4333-8333-333333333332",
];
const ACCOUNTS_TWO = [
  "44444444-4444-4444-8444-444444444441",
  "44444444-4444-4444-8444-444444444442",
];
const TOKEN_ONE = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiIxIn0.dGVzdHNpZw";
const TOKEN_TWO = "eyJhbGciOiJFUzI1NiJ9.eyJzdWIiOiIyIn0.dGVzdHNpZw";

const assignments = {
  schema_version: 1,
  source: "open-bank-oss/perf/k6/money-path-write-benchmark",
  independent_groups: [{ party_id: PARTY_ONE, account_ids: ACCOUNTS_ONE }],
  contention_groups: [{ party_id: PARTY_TWO, account_ids: ACCOUNTS_TWO }],
};

test("customer write mode pairs only accounts within the same verified Party group", () => {
  const independent = buildSamePartyTransferPairs(assignments.independent_groups);
  const contention = buildSamePartyTransferPairs(assignments.contention_groups);
  assert.equal(independent.length, 1);
  assert.equal(contention.length, 1);
  assert.equal(independent[0].party_id, PARTY_ONE);
  assert.equal(contention[0].party_id, PARTY_TWO);
  for (const [partyId, own, other, groups] of [
    [PARTY_ONE, ACCOUNTS_ONE, ACCOUNTS_TWO, independent],
    [PARTY_TWO, ACCOUNTS_TWO, ACCOUNTS_ONE, contention],
  ]) {
    for (const group of groups) {
      assert.equal(group.party_id, partyId);
      assert.ok(group.pairs.length > 0);
      for (const pair of group.pairs) {
        // Both legs belong to this Party's own verified accounts, never another Party's.
        assert.ok(own.includes(pair.source_account_id), `foreign source ${pair.source_account_id}`);
        assert.ok(own.includes(pair.target_account_id), `foreign target ${pair.target_account_id}`);
        assert.ok(!other.includes(pair.source_account_id) && !other.includes(pair.target_account_id));
        assert.notEqual(pair.source_account_id, pair.target_account_id);
      }
    }
  }
});

test("customer token map must cover exactly the verified Party groups", () => {
  const valid = { schema_version: 1, party_tokens: { [PARTY_ONE]: TOKEN_ONE, [PARTY_TWO]: TOKEN_TWO } };
  assert.deepEqual(parseCustomerPartyTokens(JSON.stringify(valid), assignments), valid.party_tokens);
  assert.throws(() => parseCustomerPartyTokens({ schema_version: 1, party_tokens: { [PARTY_ONE]: TOKEN_ONE } }, assignments), /match the verified Party groups/);
  assert.throws(() => parseCustomerPartyTokens({ schema_version: 1, party_tokens: { [PARTY_ONE]: TOKEN_ONE, [PARTY_TWO]: TOKEN_TWO, ["55555555-5555-4555-8555-555555555555"]: "extra" } }, assignments), /match the verified Party groups/);
  assert.throws(() => parseCustomerPartyTokens({ schema_version: 1, party_tokens: { [PARTY_ONE]: "not a token", [PARTY_TWO]: TOKEN_TWO } }, assignments), /invalid Party bearer/);
  assert.throws(() => parseCustomerPartyTokens("", assignments), /invalid JSON/);
});

test("malformed bearers are rejected before a customer request can be constructed", () => {
  const pair = buildSamePartyTransferPairs(assignments.independent_groups)[0].pairs[0];
  const malformed = [
    "arbitrary-input",
    "one.two",
    "one.two.three.four",
    "one..three",
    "one.two.",
    "one.two.bad$",
  ];
  for (const token of malformed) {
    assert.throws(() => parseCustomerPartyTokens({
      schema_version: 1,
      party_tokens: { [PARTY_ONE]: token, [PARTY_TWO]: TOKEN_TWO },
    }, assignments), /invalid Party bearer/);
    assert.throws(() => customerTransferRequest(
      "http://127.0.0.1:8123", PARTY_ONE, token, pair,
      "66666666-6666-4666-8666-666666666661", "10.00",
    ), /request is invalid/);
  }
});

test("customer transfer requests are explicit loopback Edge calls with per-operation idempotency", () => {
  const pairs = buildSamePartyTransferPairs(assignments.independent_groups)[0].pairs;
  const firstKey = "66666666-6666-4666-8666-666666666661";
  const secondKey = "66666666-6666-4666-8666-666666666662";
  const first = customerTransferRequest("http://127.0.0.1:8123", PARTY_ONE, TOKEN_ONE, pairs[0], firstKey, "10.00");
  const second = customerTransferRequest("http://127.0.0.1:8123", PARTY_ONE, TOKEN_ONE, pairs[0], secondKey, "10.00");
  assert.equal(first.url, "http://127.0.0.1:8123/customer/v1/transfers");
  assert.equal(first.params.redirects, 0);
  assert.equal(first.params.headers.Authorization, `Bearer ${TOKEN_ONE}`);
  assert.equal(first.params.headers["Idempotency-Key"], firstKey);
  assert.notEqual(first.params.headers["Idempotency-Key"], second.params.headers["Idempotency-Key"]);
  assert.deepEqual(JSON.parse(first.body), {
    sourceAccountId: ACCOUNTS_ONE[0], targetAccountId: ACCOUNTS_ONE[1], amount: "10.00",
    currency: "CZK", description: "Isolated local Customer Edge write-mode proof",
  });
  assert.equal(first.body.includes(TOKEN_ONE), false);
  assert.equal(validateCustomerEdgeOrigin("http://127.0.0.1:8123"), "http://127.0.0.1:8123");
});

test("customer write mode rejects non-loopback origins and invalid pair data", () => {
  for (const origin of ["http://localhost:8123", "http://127.0.0.1", "https://127.0.0.1:8123", "http://127.0.0.1:8123/path", "http://127.0.0.1:8123\n"]) {
    assert.throws(() => validateCustomerEdgeOrigin(origin), /explicit loopback HTTP origin/);
  }
  assert.throws(() => buildSamePartyTransferPairs([{ party_id: PARTY_ONE, account_ids: [ACCOUNTS_ONE[0]] }]), /at least two canonical accounts/);
  assert.throws(() => buildSamePartyTransferPairs([{ party_id: PARTY_ONE, account_ids: [...ACCOUNTS_ONE, ACCOUNTS_ONE[0]] }]), /more than one group/);
  assert.throws(() => customerTransferRequest("http://127.0.0.1:8123", PARTY_ONE, TOKEN_ONE,
    { source_account_id: ACCOUNTS_ONE[0], target_account_id: ACCOUNTS_ONE[0] },
    "66666666-6666-4666-8666-666666666661", "10.00"), /request is invalid/);
});
