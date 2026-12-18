// SPDX-License-Identifier: Apache-2.0
// A deliberately small handoff contract: only locally-generated fixture IDs leave k6 setup.

const MAX_FIXTURE_IDS = 23;
const MAX_BODY_BYTES = 16 * 1024;
const FIXTURE_SOURCE = "open-bank-oss/perf/k6/money-path-write-benchmark";
const FIXTURE_ACCOUNT_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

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
    throw new Error(`fixture handoff requires 1-${MAX_FIXTURE_IDS} bounded account IDs`);
  }
}

export function buildFixtureManifest(independentAccounts, contentionAccounts, currency, fundingAmount) {
  const ids = [...independentAccounts, ...contentionAccounts];
  if (independentAccounts.length < 2 || contentionAccounts.length < 2 || ids.length > MAX_FIXTURE_IDS || ids.some((id) => typeof id !== "string" || id.length < 1 || id.length > 128)) {
    throw new Error(`fixture handoff requires 1-${MAX_FIXTURE_IDS} bounded account IDs`);
  }
  if (new Set(ids).size !== ids.length) {
    throw new Error("fixture handoff account IDs must be unique");
  }
  if (!/^[A-Z]{3}$/.test(currency) || !/^[0-9]+\.[0-9]{2}$/.test(fundingAmount)) {
    throw new Error("fixture handoff currency or funding amount is invalid");
  }
  return {
    schema_version: 1,
    source: FIXTURE_SOURCE,
    currency,
    funding_amount: fundingAmount,
    independent_account_ids: [...independentAccounts],
    contention_account_ids: [...contentionAccounts],
  };
}

/**
 * Validate an immutable manifest from an already prepared local fixture. This path is used
 * only by the owner-preflight-only mode; the separate Edge observer still proves ownership
 * and booked/available funding before the setup returns.
 */
export function parsePreparedFixtureManifest(manifest, independentCount, contentionCount) {
  const keys = ["schema_version", "source", "currency", "funding_amount", "independent_account_ids", "contention_account_ids"];
  if (!manifest || Object.keys(manifest).sort().join(",") !== keys.slice().sort().join(",")
      || manifest.schema_version !== 1 || manifest.source !== FIXTURE_SOURCE) {
    throw new Error("prepared fixture manifest does not match schema version 1");
  }
  if (manifest.currency !== "CZK" || manifest.funding_amount !== "1000000.00") {
    throw new Error("prepared fixture funding metadata does not match the local k6 contract");
  }
  const independent = manifest.independent_account_ids;
  const contention = manifest.contention_account_ids;
  if (!Array.isArray(independent) || !Array.isArray(contention)
      || independent.length !== independentCount || contention.length !== contentionCount
      || independent.length < 2 || contention.length < 2
      || independent.length + contention.length > MAX_FIXTURE_IDS) {
    throw new Error("prepared fixture account pools do not match the configured bounded sizes");
  }
  const ids = [...independent, ...contention];
  if (ids.some((id) => typeof id !== "string" || !FIXTURE_ACCOUNT_UUID.test(id))) {
    throw new Error("prepared fixture account IDs must be canonical UUIDs");
  }
  if (new Set(ids).size !== ids.length) {
    throw new Error("prepared fixture account IDs must be unique across both pools");
  }
  return {
    schema_version: 1,
    source: FIXTURE_SOURCE,
    currency: manifest.currency,
    funding_amount: manifest.funding_amount,
    independent_account_ids: [...independent],
    contention_account_ids: [...contention],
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
