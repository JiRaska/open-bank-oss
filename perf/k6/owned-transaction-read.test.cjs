// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const source = readFileSync(join(__dirname, "owned-transaction-read.js"), "utf8")
  .replace(/^import .*$/gm, "")
  .replace(/^export default function /m, "function sample")
  .replace(/^export /gm, "");

const partyId = "22222222-2222-4222-8222-222222222222";
const accountId = "33333333-3333-4333-8333-333333333333";
const transferId = "44444444-4444-4444-8444-444444444444";
const clientId = "openbank-synthetic-owned-read";
const origin = "https://sandbox.example.invalid";
const account = { id: accountId, partyId, status: "ACTIVE", currencyCode: "CZK" };
const transfer = { id: transferId, sourceAccountId: accountId, type: "TRANSFER", status: "COMPLETED", currencyCode: "CZK" };

function runner({ overrides = {}, tokenClaims = {}, responses = [] } = {}) {
  const claims = {
    azp: clientId, preferred_username: `service-account-${clientId}`, party_id: partyId,
    realm_access: { roles: ["ROLE_CUSTOMER"] }, exp: Math.floor(Date.now() / 1000) + 600,
    ...tokenClaims,
  };
  const token = `header.${Buffer.from(JSON.stringify(claims)).toString("base64url")}.signature`;
  const requests = [];
  const context = vm.createContext({
    __ENV: {
      OWNED_READ_EDGE_URL: origin, OWNED_READ_CLIENT_ID: clientId, OWNED_READ_PARTY_ID: partyId,
      OWNED_READ_ACCOUNT_ID: accountId, OWNED_READ_TRANSFER_ID: transferId, PERF_READ_TOKEN: token, ...overrides,
    },
    b64decode: (encoded) => Buffer.from(encoded, "base64url").toString(),
    exec: { test: { abort: (message) => { throw new Error(message); } } },
    http: {
      get(url, params) {
        requests.push({ url, params });
        const response = responses.shift();
        assert.ok(response, "No unexpected request");
        return { status: response.status, json: () => response.body };
      },
    },
  });
  vm.runInContext(`${source}\nObject.assign(globalThis, { setup, sample, options });`, context);
  return { ...context, requests, token };
}

const ok = (body) => ({ status: 200, body });

test("the approved actor samples only the owned account history at a fixed low arrival rate", () => {
  const { setup, sample, options, requests, token } = runner({
    responses: [ok(account), ok({ data: [transfer] }), ok({ data: [transfer] })],
  });
  const scenario = options.scenarios.owned_transaction_read;
  assert.equal(scenario.executor, "constant-arrival-rate");
  assert.equal(scenario.rate, 1);
  assert.equal(scenario.timeUnit, "1s");
  assert.equal(scenario.duration, "30s");
  assert.equal(scenario.preAllocatedVUs, 1);
  assert.equal(scenario.maxVUs, 1);
  assert.equal(options.thresholds.iterations[0], "count==30");
  const fixture = setup();
  assert.equal(Object.values(fixture).includes(token), false);
  sample(fixture);

  const history = `${origin}/customer/v1/transactions?accountId=${accountId}&limit=1`;
  assert.deepEqual(requests.map(({ url }) => url), [`${origin}/customer/v1/accounts/${accountId}`, history, history]);
  for (const { params } of requests) {
    assert.equal(params.headers.Authorization, `Bearer ${token}`);
    assert.equal(params.headers["x-openbank-synthetic"], "true");
    assert.equal(params.redirects, 0);
    assert.equal(params.timeout, "5s");
  }
});

test("wrong actor, owner, delegation, privilege or expiry stops before network", () => {
  for (const tokenClaims of [
    { azp: "openbank-synthetic-other" }, { party_id: transferId }, { act: {} },
    { realm_access: { roles: ["ROLE_CUSTOMER", "ROLE_OPERATOR"] } }, { exp: 0 },
  ]) {
    const { setup, requests } = runner({ tokenClaims });
    assert.throws(setup, /fixture token/i);
    assert.equal(requests.length, 0);
  }
});

test("unapproved URL forms and wrong fixture format stop before sending a bearer token", () => {
  for (const o of ["http://sandbox.example.invalid", origin + "/x", origin + "\n", origin + "@example.invalid"]) {
    const { setup, requests } = runner({ overrides: { OWNED_READ_EDGE_URL: o } });
    assert.throws(setup, /approved HTTPS Edge origin/i);
    assert.equal(requests.length, 0);
  }
  const { setup, requests } = runner({ overrides: { OWNED_READ_ACCOUNT_ID: accountId + "\n" } });
  assert.throws(setup, /Fixture IDs must be UUIDs/);
  assert.equal(requests.length, 0);
});

test("wrong ownership prevents history requests even if the account request was authenticated", () => {
  const { setup, requests } = runner({ responses: [ok({ ...account, partyId: transferId })] });
  assert.throws(setup, /expected active owned CZK account/);
  assert.equal(requests.length, 1);
});

test("a redirect, error or unexpected transaction aborts rather than contributing a passing timing", () => {
  for (const response of [{ status: 302 }, { status: 503 }, ok({ data: [{ ...transfer, id: partyId }] })]) {
    const { setup, sample, requests } = runner({
      responses: [ok(account), ok({ data: [transfer] }), response],
    });
    const fixture = setup();
    assert.throws(() => sample(fixture), /HTTP 200|approved completed CZK fixture transfer/);
    assert.equal(requests.length, 3);
  }
});
