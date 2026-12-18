// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import test from "node:test";
import {
  buildFixtureOwnerAssignments,
  fixtureOwnerVerificationRequest,
  handoffFixtureOwnerAssignments,
  validateFixtureOwnerOrigin,
  validateFixtureOwnerPlan,
} from "../k6/fixture-owner-assignments.mjs";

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

test("preflights the exact Party plan before fixture creation and permits a shared Party across pools", () => {
  assert.deepEqual(validateFixtureOwnerPlan(plan(), 4, 2), plan());
  assert.throws(() => validateFixtureOwnerPlan({ ...plan(), contention_parties: [] }, 4, 2), /prepared Party groups/);
  assert.throws(() => validateFixtureOwnerPlan(plan(), 4, 3), /exactly cover/);
  assert.throws(() => validateFixtureOwnerPlan({ ...plan(), extra: "token" }, 4, 2), /Party plan/);
  assert.throws(() => validateFixtureOwnerPlan({
    ...plan(),
    independent_parties: [{ party_id: PARTY_A, account_count: 2 }, { party_id: PARTY_A, account_count: 2 }],
  }, 4, 2), /repeat a Party/);
});

test("owner-verification handoff is loopback-only, carries no credentials, and requires verified 204", async (t) => {
  let received;
  const server = createServer((request, response) => {
    assert.equal(request.method, "POST");
    assert.equal(request.url, "/v1/k6-fixture-owners");
    assert.equal(request.headers.authorization, undefined);
    assert.equal(request.headers["content-type"], "application/json");
    let body = "";
    request.setEncoding("utf8");
    request.on("data", (part) => { body += part; });
    request.on("end", () => {
      received = JSON.parse(body);
      response.writeHead(204).end();
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());

  const origin = `http://127.0.0.1:${server.address().port}`;
  const assignments = buildFixtureOwnerAssignments(IDS.slice(0, 4), IDS.slice(4), plan());
  const request = fixtureOwnerVerificationRequest(origin, assignments);
  assert.equal(request.url, `${origin}/v1/k6-fixture-owners`);
  assert.equal(request.params.redirects, 0);
  assert.deepEqual(request.params.headers, { "Content-Type": "application/json" });
  assert.equal(validateFixtureOwnerOrigin(origin), request.url);
  assert.equal(validateFixtureOwnerOrigin("http://[::1]:8766"), "http://127.0.0.1:8766/v1/k6-fixture-owners");

  const response = await fetch(request.url, {
    method: "POST",
    body: request.body,
    headers: request.params.headers,
    redirect: "manual",
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, 204);
  assert.deepEqual(received, assignments);
  assert.equal(JSON.stringify(received).includes("token"), false);
  assert.equal(JSON.stringify(received).includes("secret"), false);
  assert.throws(() => fixtureOwnerVerificationRequest("http://example.test", assignments), /loopback/);
  assert.throws(() => fixtureOwnerVerificationRequest("http://127.0.0.1:8081\n", assignments), /loopback/);
  assert.throws(() => handoffFixtureOwnerAssignments(() => ({ status: 201 }), origin, assignments), /HTTP 201/);
});
