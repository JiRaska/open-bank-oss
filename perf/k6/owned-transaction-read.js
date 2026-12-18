// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import { b64decode } from "k6/encoding";
import exec from "k6/execution";
import http from "k6/http";

const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const httpsOrigin = /^https:\/\/(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/;
const clientIdFormat = /^openbank-synthetic-[a-z0-9-]+$/;

export const options = {
  systemTags: ["status", "method", "name", "scenario"],
  scenarios: {
    owned_transaction_read: {
      executor: "constant-arrival-rate",
      rate: 1,
      timeUnit: "1s",
      duration: "30s",
      preAllocatedVUs: 1,
      maxVUs: 1,
      gracefulStop: "5s",
    },
  },
  thresholds: {
    http_req_failed: [{ threshold: "rate==0", abortOnFail: true }],
    iterations: ["count==30"],
  },
};

function requireFixture(ok, message) {
  if (!ok) exec.test.abort(message);
}

function fixture() {
  const {
    OWNED_READ_EDGE_URL: origin, OWNED_READ_CLIENT_ID: clientId, OWNED_READ_PARTY_ID: partyId,
    OWNED_READ_ACCOUNT_ID: accountId, OWNED_READ_TRANSFER_ID: transferId, PERF_READ_TOKEN: token,
  } = __ENV;
  requireFixture(origin === origin?.trim() && httpsOrigin.test(origin || ""), "An approved HTTPS Edge origin is required.");
  requireFixture(clientIdFormat.test(clientId || ""), "An approved synthetic customer client is required.");
  requireFixture([partyId, accountId, transferId].every((id) => id?.length === 36 && uuid.test(id)), "Fixture IDs must be UUIDs.");

  let claims;
  try {
    claims = JSON.parse(b64decode((token || "").split(".")[1], "rawurl", "s"));
  } catch (_) {
    exec.test.abort("A fresh fixture access token is required.");
  }
  requireFixture(claims && typeof claims === "object", "The fixture access token has no claims.");
  const customerRoles = claims.realm_access?.roles;
  const boundActor = claims.azp === clientId && claims.preferred_username === `service-account-${clientId}`;
  const customerOnly = Array.isArray(customerRoles) && customerRoles.includes("ROLE_CUSTOMER") &&
    customerRoles.every((role) => typeof role === "string" && (!role.startsWith("ROLE_") || role === "ROLE_CUSTOMER"));
  requireFixture(boundActor && customerOnly && claims.party_id === partyId && !claims.act &&
    Number.isInteger(claims.exp) && claims.exp >= Math.floor(Date.now() / 1000) + 60,
  "The fixture token must match the configured synthetic customer, owner and minimum lifetime.");

  return { origin, partyId, accountId, transferId };
}

function getFixtureJson(path, name) {
  const res = http.get(path, {
    headers: { Authorization: `Bearer ${__ENV.PERF_READ_TOKEN}`, "x-openbank-synthetic": "true" },
    redirects: 0,
    timeout: "5s",
    tags: { name },
  });
  requireFixture(res.status === 200, `${name} must return HTTP 200.`);
  try {
    return res.json();
  } catch (_) {
    exec.test.abort(`${name} returned invalid JSON.`);
  }
}

function readExpectedTransfer(f) {
  const page = getFixtureJson(
    `${f.origin}/customer/v1/transactions?accountId=${encodeURIComponent(f.accountId)}&limit=1`,
    "owned_transaction_history",
  );
  const row = Array.isArray(page?.data) && page.data.length === 1 ? page.data[0] : null;
  const boundAccount = row?.sourceAccountId === f.accountId || row?.targetAccountId === f.accountId;
  requireFixture(row?.id === f.transferId && row.type === "TRANSFER" && row.status === "COMPLETED" &&
    row.currencyCode === "CZK" && boundAccount, "History must return the approved completed CZK fixture transfer.");
}

export function setup() {
  const f = fixture();
  const account = getFixtureJson(`${f.origin}/customer/v1/accounts/${f.accountId}`, "owned_account_preflight");
  requireFixture(account?.id === f.accountId && account.partyId === f.partyId &&
    account.status === "ACTIVE" && account.currencyCode === "CZK", "The fixture must be the expected active owned CZK account.");
  readExpectedTransfer(f);
  return f;
}

export default function (f) {
  readExpectedTransfer(f);
}
