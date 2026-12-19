// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

const MAX_FIXTURE_IDS = 23;
const SOURCE = "open-bank-oss/perf/k6/money-path-write-benchmark";
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;

function accountPool(ids, name) {
  if (!Array.isArray(ids) || ids.length < 2) {
    throw new Error(`${name} account pool must contain at least two IDs`);
  }
  if (ids.some((id) => typeof id !== "string" || !UUID.test(id))) {
    throw new Error(`${name} account IDs must be canonical UUIDs`);
  }
  if (new Set(ids).size !== ids.length) {
    throw new Error("fixture account IDs must be unique across both pools");
  }
  return ids;
}

function partyGroups(rawGroups, field, accountIds) {
  if (!Array.isArray(rawGroups) || rawGroups.length === 0) {
    throw new Error(`${field} must contain prepared Party groups`);
  }
  let requiredIds = 0;
  const seenParties = new Set();
  for (const group of rawGroups) {
    if (!group || Object.keys(group).sort().join(",") !== "account_count,party_id") {
      throw new Error(`${field} entries must contain only party_id and account_count`);
    }
    if (typeof group.party_id !== "string" || !UUID.test(group.party_id)) {
      throw new Error(`${field} Party IDs must be canonical UUIDs`);
    }
    if (seenParties.has(group.party_id)) {
      throw new Error(`${field} must not repeat a Party assignment`);
    }
    seenParties.add(group.party_id);
    if (!Number.isInteger(group.account_count) || group.account_count < 2) {
      throw new Error(`${field} requires at least two accounts per used Party`);
    }
    requiredIds += group.account_count;
  }
  if (requiredIds !== accountIds.length) {
    throw new Error(`${field} account counts must exactly cover its fixture pool`);
  }

  let offset = 0;
  return rawGroups.map(({ party_id, account_count }) => {
    const assigned = accountIds.slice(offset, offset + account_count);
    offset += account_count;
    return { party_id, account_ids: assigned };
  });
}

export function validateFixtureOwnerPlan(plan, independentCount, contentionCount) {
  if (!Number.isInteger(independentCount) || !Number.isInteger(contentionCount)
      || independentCount < 2 || contentionCount < 2
      || independentCount + contentionCount > MAX_FIXTURE_IDS) {
    throw new Error(`fixture owner plan requires 1-${MAX_FIXTURE_IDS} bounded account IDs`);
  }
  if (!plan || Object.keys(plan).sort().join(",") !== "contention_parties,independent_parties,schema_version"
      || plan.schema_version !== 1) {
    throw new Error("Party plan does not match schema version 1");
  }
  const validateCounts = (rawGroups, field, expectedCount) => {
    if (!Array.isArray(rawGroups) || rawGroups.length === 0) {
      throw new Error(`${field} must contain prepared Party groups`);
    }
    let accountCount = 0;
    const seenParties = new Set();
    for (const group of rawGroups) {
      if (!group || Object.keys(group).sort().join(",") !== "account_count,party_id") {
        throw new Error(`${field} entries must contain only party_id and account_count`);
      }
      if (typeof group.party_id !== "string" || !UUID.test(group.party_id)) {
        throw new Error(`${field} Party IDs must be canonical UUIDs`);
      }
      if (seenParties.has(group.party_id)) {
        throw new Error(`${field} must not repeat a Party assignment`);
      }
      seenParties.add(group.party_id);
      if (!Number.isInteger(group.account_count) || group.account_count < 2) {
        throw new Error(`${field} requires at least two accounts per used Party`);
      }
      accountCount += group.account_count;
    }
    if (accountCount !== expectedCount) {
      throw new Error(`${field} account counts must exactly cover its fixture pool`);
    }
    return rawGroups.map(({ party_id, account_count }) => ({ party_id, account_count }));
  };
  const independentParties = validateCounts(plan.independent_parties, "independent_parties", independentCount);
  const contentionParties = validateCounts(plan.contention_parties, "contention_parties", contentionCount);
  return { schema_version: 1, independent_parties: independentParties, contention_parties: contentionParties };
}

/**
 * Map opened account IDs to Party groups from a separately prepared local fixture.
 * This records the requested assignment only; the read-only Edge observer must still
 * prove each relationship and funded Balance before the k6 setup proceeds.
 */
export function buildFixtureOwnerAssignments(independentAccountIds, contentionAccountIds, plan) {
  const independent = accountPool(independentAccountIds, "independent");
  const contention = accountPool(contentionAccountIds, "contention");
  if (new Set([...independent, ...contention]).size !== independent.length + contention.length) {
    throw new Error("fixture account IDs must be unique across both pools");
  }
  if (independent.length + contention.length > MAX_FIXTURE_IDS) {
    throw new Error(`fixture owner assignment accepts at most ${MAX_FIXTURE_IDS} accounts`);
  }
  const validatedPlan = validateFixtureOwnerPlan(plan, independent.length, contention.length);
  return {
    schema_version: 1,
    source: SOURCE,
    independent_groups: partyGroups(validatedPlan.independent_parties, "independent_parties", independent),
    contention_groups: partyGroups(validatedPlan.contention_parties, "contention_parties", contention),
  };
}

function localOwnerEndpoint(origin) {
  const match = /^(http):\/\/(localhost|127\.0\.0\.1|\[::1\])(?::([1-9][0-9]{0,4}))?$/.exec(origin ?? "");
  if (!match || match[0] !== origin || (match[3] && Number(match[3]) > 65535)) {
    throw new Error("FIXTURE_OWNER_VERIFICATION_URL must be a loopback HTTP origin");
  }
  const host = ["localhost", "[::1]"].includes(match[2]) ? "127.0.0.1" : match[2];
  return `http://${host}${match[3] ? `:${match[3]}` : ""}/v1/k6-fixture-owners`;
}

export function validateFixtureOwnerOrigin(origin) {
  return localOwnerEndpoint(origin);
}

export function fixtureOwnerVerificationRequest(origin, assignments) {
  const url = localOwnerEndpoint(origin);
  if (!assignments || Object.keys(assignments).sort().join(",") !== "contention_groups,independent_groups,schema_version,source"
      || assignments.schema_version !== 1 || assignments.source !== SOURCE) {
    throw new Error("fixture owner assignment does not match schema version 1");
  }
  const body = JSON.stringify(assignments);
  if (body.length * 4 > 16 * 1024) {
    throw new Error("fixture owner assignment exceeds the local request limit");
  }
  return {
    url,
    body,
    params: {
      redirects: 0,
      headers: { "Content-Type": "application/json" },
      timeout: "65s",
    },
  };
}

export function handoffFixtureOwnerAssignments(post, origin, assignments) {
  const request = fixtureOwnerVerificationRequest(origin, assignments);
  const response = post(request.url, request.body, request.params);
  if (response.status !== 204) {
    throw new Error(`fixture owner verification failed: HTTP ${response.status}`);
  }
}
