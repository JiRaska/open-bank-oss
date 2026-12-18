// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

const PARTY_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const ACCOUNT_UUID = PARTY_UUID;
// Validate the compact signed-JWT wire shape before k6 sends any setup requests. Signature,
// issuer and audience verification remain the Customer Edge's responsibility.
const COMPACT_SIGNED_JWT = /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/;

export function validateCustomerEdgeOrigin(origin) {
  const match = /^http:\/\/127\.0\.0\.1:([1-9][0-9]{0,4})$/.exec(origin ?? "");
  if (!match || Number(match[1]) > 65535) {
    throw new Error("FIXTURE_CUSTOMER_EDGE_URL must be an explicit loopback HTTP origin");
  }
  return origin;
}

export function parseCustomerPartyTokens(raw, assignments) {
  let document;
  try {
    document = typeof raw === "string" ? JSON.parse(raw) : raw;
  } catch {
    throw new Error("customer token file is invalid JSON");
  }
  if (!document || Object.keys(document).sort().join(",") !== "party_tokens,schema_version"
      || document.schema_version !== 1 || typeof document.party_tokens !== "object"
      || document.party_tokens === null || Array.isArray(document.party_tokens)) {
    throw new Error("customer token file does not match schema version 1");
  }
  const expectedParties = new Set([
    ...assignments.independent_groups.map(({ party_id }) => party_id),
    ...assignments.contention_groups.map(({ party_id }) => party_id),
  ]);
  const tokens = document.party_tokens;
  if (Object.keys(tokens).sort().join(",") !== [...expectedParties].sort().join(",")) {
    throw new Error("customer token file must match the verified Party groups exactly");
  }
  for (const [partyId, token] of Object.entries(tokens)) {
    if (!PARTY_UUID.test(partyId) || typeof token !== "string" || !COMPACT_SIGNED_JWT.test(token)) {
      throw new Error("customer token file contains an invalid Party bearer");
    }
  }
  return tokens;
}

export function buildSamePartyTransferPairs(groups) {
  if (!Array.isArray(groups) || groups.length === 0) {
    throw new Error("customer write mode needs verified Party account groups");
  }
  const seenAccounts = new Set();
  return groups.map((group) => {
    if (!group || !PARTY_UUID.test(group.party_id) || !Array.isArray(group.account_ids)
        || group.account_ids.length < 2
        || group.account_ids.some((accountId) => typeof accountId !== "string" || !ACCOUNT_UUID.test(accountId))) {
      throw new Error("customer write mode requires at least two canonical accounts per Party");
    }
    for (const accountId of group.account_ids) {
      if (seenAccounts.has(accountId)) throw new Error("customer write account appears in more than one group");
      seenAccounts.add(accountId);
    }
    const pairs = [];
    for (let source = 0; source < group.account_ids.length; source++) {
      for (let target = 0; target < group.account_ids.length; target++) {
        if (source !== target) {
          pairs.push({ source_account_id: group.account_ids[source], target_account_id: group.account_ids[target] });
        }
      }
    }
    return { party_id: group.party_id, pairs };
  });
}

export function customerTransferRequest(origin, partyId, token, pair, idempotencyKey, amount) {
  validateCustomerEdgeOrigin(origin);
  if (!PARTY_UUID.test(partyId) || typeof token !== "string" || !COMPACT_SIGNED_JWT.test(token)
      || !pair || !ACCOUNT_UUID.test(pair.source_account_id) || !ACCOUNT_UUID.test(pair.target_account_id)
      || pair.source_account_id === pair.target_account_id
      || typeof idempotencyKey !== "string" || !PARTY_UUID.test(idempotencyKey)
      || typeof amount !== "string" || !/^[0-9]+\.[0-9]{2}$/.test(amount)) {
    throw new Error("customer transfer request is invalid");
  }
  return {
    url: `${origin}/customer/v1/transfers`,
    body: JSON.stringify({
      sourceAccountId: pair.source_account_id,
      targetAccountId: pair.target_account_id,
      amount,
      currency: "CZK",
      description: "Isolated local Customer Edge write-mode proof",
    }),
    params: {
      redirects: 0,
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
        "Idempotency-Key": idempotencyKey,
      },
      timeout: "30s",
    },
  };
}
