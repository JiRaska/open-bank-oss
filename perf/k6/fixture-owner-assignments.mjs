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
  if (!plan || Object.keys(plan).sort().join(",") !== "contention_parties,independent_parties,schema_version"
      || plan.schema_version !== 1) {
    throw new Error("Party plan does not match schema version 1");
  }
  return {
    schema_version: 1,
    source: SOURCE,
    independent_groups: partyGroups(plan.independent_parties, "independent_parties", independent),
    contention_groups: partyGroups(plan.contention_parties, "contention_parties", contention),
  };
}
