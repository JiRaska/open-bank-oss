// SPDX-License-Identifier: Apache-2.0
// A deliberately small handoff contract: only locally-generated fixture IDs leave k6 setup.

const MAX_FIXTURE_IDS = 23;
const MAX_BODY_BYTES = 16 * 1024;

function localEndpoint(origin) {
  const match = /^(http):\/\/(localhost|127\.0\.0\.1|\[::1\])(?::([1-9][0-9]{0,4}))?$/.exec(origin ?? "");
  if (!match || match[0] !== origin || (match[3] && Number(match[3]) > 65535)) {
    throw new Error("FIXTURE_HANDOFF_URL must be a loopback HTTP origin");
  }
  return `http://${match[2] === "localhost" ? "127.0.0.1" : match[2]}${match[3] ? `:${match[3]}` : ""}/v1/k6-fixtures`;
}

export function validateFixtureOrigin(origin) {
  return localEndpoint(origin);
}

export function validateFixturePoolSizes(independentCount, contentionCount) {
  if (!Number.isInteger(independentCount) || !Number.isInteger(contentionCount) || independentCount < 2 || contentionCount < 2 || independentCount + contentionCount > MAX_FIXTURE_IDS) {
    throw new Error(`fixture handoff requires at least two IDs per pool and at most ${MAX_FIXTURE_IDS} IDs in total`);
  }
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

export function readFixtureOpeningInputs(productId, partiesJson, accountCount) {
  if (typeof productId !== "string" || productId.length !== 36 || !UUID.test(productId)) {
    throw new Error("fixture handoff requires a local product UUID");
  }
  let parties;
  try {
    parties = JSON.parse(partiesJson);
  } catch {
    throw new Error("fixture handoff requires a JSON array of synthetic parties");
  }
  if (!Array.isArray(parties) || parties.length !== accountCount ||
    parties.some((party) => !party || Object.keys(party).length !== 2 ||
      typeof party.id !== "string" || party.id.length !== 36 || !UUID.test(party.id) ||
      typeof party.legalName !== "string" || !party.legalName.trim() || party.legalName.length > 200)) {
    throw new Error("fixture handoff requires one synthetic party UUID and legal name per account");
  }
  if (new Set(parties.map((party) => party.id)).size !== parties.length) {
    throw new Error("fixture handoff requires distinct synthetic party UUIDs");
  }
  return { productId, parties };
}

export function buildFixtureManifest(independentAccounts, contentionAccounts, currency, fundingAmount) {
  validateFixturePoolSizes(independentAccounts.length, contentionAccounts.length);
  const ids = [...independentAccounts, ...contentionAccounts];
  if (ids.some((id) => typeof id !== "string" || id.length < 1 || id.length > 128)) {
    throw new Error("fixture handoff account IDs must be bounded non-empty strings");
  }
  if (new Set(ids).size !== ids.length) {
    throw new Error("fixture handoff account IDs must be unique");
  }
  if (!/^[A-Z]{3}$/.test(currency) || !/^[0-9]+\.[0-9]{2}$/.test(fundingAmount)) {
    throw new Error("fixture handoff currency or funding amount is invalid");
  }
  return {
    schema_version: 1,
    source: "open-bank-oss/perf/k6/money-path-write-benchmark",
    currency,
    funding_amount: fundingAmount,
    independent_account_ids: [...independentAccounts],
    contention_account_ids: [...contentionAccounts],
  };
}

// post is injected so this contract can be tested using Node's local HTTP client while k6
// supplies k6/http. The function intentionally has no token or headers parameter.
export function fixtureHandoffRequest(origin, manifest) {
  const url = localEndpoint(origin);
  const keys = ["schema_version", "source", "currency", "funding_amount", "independent_account_ids", "contention_account_ids"];
  if (!manifest || Object.keys(manifest).sort().join(",") !== keys.slice().sort().join(",") || manifest.schema_version !== 1) {
    throw new Error("fixture handoff manifest does not match schema version 1");
  }
  const body = JSON.stringify(manifest);
  // IDs are capped at 128 JS characters each and only 23 are accepted, so even the
  // worst-case UTF-8 representation remains below this conservative byte ceiling.
  if (body.length * 4 > MAX_BODY_BYTES) {
    throw new Error(`fixture handoff body exceeds ${MAX_BODY_BYTES} bytes`);
  }
  return {
    url,
    body,
    params: {
      redirects: 0,
      headers: { "Content-Type": "application/json" },
      timeout: "5s",
    },
  };
}

export function handoffFixtureManifest(post, origin, manifest) {
  const { url, body, params } = fixtureHandoffRequest(origin, manifest);
  const response = post(url, body, {
    ...params,
  });
  if (response.status !== 201 && response.status !== 204) {
    throw new Error(`fixture handoff failed: HTTP ${response.status}`);
  }
}
