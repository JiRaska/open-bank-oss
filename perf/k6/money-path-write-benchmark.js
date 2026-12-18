// SPDX-License-Identifier: Apache-2.0
// k6 money-path WRITE benchmark (issue #669 scope item 1 — "money-path load benchmark").
//
// money-path-smoke.js is deliberately read-only ("Authenticated write baselines are a
// separate, carefully-scoped follow-up"). This is that follow-up: it drives real concurrent
// postings through account-service -> transaction-service -> [Temporal PaymentWorkflow] ->
// balance-service (hold) + ledger-service (journal), and records TPS + latency percentiles.
//
// LOCAL ONLY BY DESIGN. This mutates money-path state (creates accounts, posts real ledger
// journals) — it must never run against a shared cluster where other work depends on that
// data. Target the docker-compose stack (openbank-infra/docker-compose.yml), never the
// sandbox EKS PERF_LEDGER_URL/PERF_TXN_URL used by money-path-smoke.js's perf-baseline.yml.
// Origins are restricted to loopback and HTTP redirects are refused before following them.
//
// Prerequisites (see perf/reports/ for the exact command + versions used for the committed
// baseline numbers, and the real gaps this run surfaced):
//   cd openbank-infra && cp .env.example .env && docker compose up -d \
//     postgres kafka schema-registry keycloak opa temporal sanctions-service \
//     account-service balance-service ledger-service transaction-service
//   docker compose run --rm kafka-init   # topics must exist BEFORE any account is created —
//                                         # balance-service learns an account exists only via
//                                         # its account.opened Kafka consumer; an account
//                                         # created before kafka-init 404s on its first hold.
//   (temporal must be present — POST /api/v1/transactions blocks on a PaymentWorkflow that
//   never runs without it; sanctions-service must be present — account-service's screening
//   adapter fails CLOSED, unlike product-catalog's fail-open lookup, so account creation is
//   blocked without it. sanctions-service additionally needs AUTHZ_ENFORCE=false — matching
//   its real gitops deployment today — because OPA's rest.rego has no allow rule for a
//   resourceless M2M `sanctions.create` call yet, see the linked follow-up issue.)
//
// Run:
//   ACCOUNT_URL=http://localhost:8100 TXN_URL=http://localhost:8102 \
//   KEYCLOAK_URL=http://localhost:8080 \
//   k6 run perf/k6/money-path-write-benchmark.js
//
// Thresholds are ADVISORY, same convention as money-path-smoke.js (issue #334) — a breach is
// the tripwire to investigate, not a build failure; run with --no-thresholds-fail in CI.
import http from "k6/http";
import execution from "k6/execution";
import { check, sleep } from "k6";
import { Trend, Counter } from "k6/metrics";
import { buildFixtureManifest, handoffFixtureManifest, parsePreparedFixtureManifest, validateFixtureOrigin, validateFixturePoolSizes } from "./fixture-handoff.mjs";
import {
  buildFixtureOwnerAssignments,
  handoffFixtureOwnerAssignments,
  validateFixtureOwnerPlan,
  validateFixtureOwnerOrigin,
} from "./fixture-owner-assignments.mjs";
import {
  buildSamePartyTransferPairs,
  customerTransferRequest,
  parseCustomerPartyTokens,
  validateCustomerEdgeOrigin,
} from "./customer-edge-write-mode.mjs";

function loopbackOrigin(variable, fallback) {
  const match = /^(https?):\/\/(localhost|127\.0\.0\.1|\[::1\])(?::([1-9][0-9]{0,4}))?\/?$/
    .exec(__ENV[variable] ?? fallback);
  if (!match || (match[3] && Number(match[3]) > 65535)) {
    throw new Error(`${variable} must be a loopback HTTP(S) origin with no path, credentials or query`);
  }
  const [, scheme, hostname, port] = match;
  const address = hostname === "localhost" ? "127.0.0.1" : hostname;
  return `${scheme}://${address}${port ? `:${port}` : ""}`;
}

const ACCOUNT_URL = loopbackOrigin("ACCOUNT_URL", "http://localhost:8100");
const TXN_URL = loopbackOrigin("TXN_URL", "http://localhost:8102");
const KEYCLOAK_URL = loopbackOrigin("KEYCLOAK_URL", "http://localhost:8080");
// Dev-only confidential client, service-account role ROLE_OPERATOR (openbank-realm.json).
// NEVER a real credential — same value as openbank-infra/docker/keycloak/realm/openbank-realm.json.
const CLIENT_ID = __ENV.CLIENT_ID || "openbank-services";
const CLIENT_SECRET = __ENV.CLIENT_SECRET || "CHANGE_ME_LOCAL_DEV_ONLY";

// Independent-pairs pool: each VU picks two distinct accounts at random — models steady,
// uncontended traffic. Contention pool: deliberately tiny, so many concurrent VUs fight over
// the SAME few accounts' optimistic-lock version — models the exact class of bug the 2026-07
// test-stack audit found (lost updates, double-open, no-@Version races; issue #465/#527).
const INDEPENDENT_POOL_SIZE = Number(__ENV.INDEPENDENT_POOL_SIZE || 20);
const CONTENTION_POOL_SIZE = Number(__ENV.CONTENTION_POOL_SIZE || 3);
const CURRENCY = "CZK";
const FUNDING_AMOUNT = "1000000.00";
const TRANSFER_AMOUNT = "10.00";
const OWNER_VERIFICATION_ENABLED = Boolean(__ENV.FIXTURE_OWNER_VERIFICATION_URL || __ENV.FIXTURE_OWNER_GROUP_PLAN);
const OWNER_PREFLIGHT_ONLY = __ENV.FIXTURE_OWNER_PREFLIGHT_ONLY === "true";
const PREPARED_FIXTURE_MANIFEST_CONFIGURED = Boolean(__ENV.FIXTURE_PREPARED_MANIFEST_FILE);
const PREPARED_FIXTURE_MANIFEST_JSON = PREPARED_FIXTURE_MANIFEST_CONFIGURED
  ? open(__ENV.FIXTURE_PREPARED_MANIFEST_FILE)
  : null;
const CUSTOMER_EDGE_WRITE_ENABLED = __ENV.FIXTURE_CUSTOMER_EDGE_WRITE_MODE === "true";
const CUSTOMER_EDGE_WRITE_SMOKE = __ENV.FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE === "true";
if (CUSTOMER_EDGE_WRITE_ENABLED && __ENV.FIXTURE_CUSTOMER_TOKENS_FILE
    && !__ENV.FIXTURE_CUSTOMER_TOKENS_FILE.startsWith("/")) {
  // A relative path resolves against this script, i.e. inside the public repository. An absolute
  // path inside the repository cannot be detected from k6; the operator keeps it out.
  throw new Error("FIXTURE_CUSTOMER_TOKENS_FILE must be an absolute path outside the repository");
}
const CUSTOMER_TOKENS_JSON = CUSTOMER_EDGE_WRITE_ENABLED && __ENV.FIXTURE_CUSTOMER_TOKENS_FILE
  ? open(__ENV.FIXTURE_CUSTOMER_TOKENS_FILE)
  : null;
if (__ENV.FIXTURE_CUSTOMER_EDGE_WRITE_MODE && !["true", "false"].includes(__ENV.FIXTURE_CUSTOMER_EDGE_WRITE_MODE)) {
  throw new Error("FIXTURE_CUSTOMER_EDGE_WRITE_MODE must be 'true' or 'false'");
}
if (__ENV.FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE && !["true", "false"].includes(__ENV.FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE)) {
  throw new Error("FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE must be 'true' or 'false'");
}
if (CUSTOMER_EDGE_WRITE_SMOKE && !CUSTOMER_EDGE_WRITE_ENABLED) {
  throw new Error("FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE requires FIXTURE_CUSTOMER_EDGE_WRITE_MODE=true");
}
if (CUSTOMER_EDGE_WRITE_ENABLED && !CUSTOMER_EDGE_WRITE_SMOKE) {
  throw new Error("customer Edge write mode currently requires the bounded one-iteration smoke");
}
if (CUSTOMER_EDGE_WRITE_ENABLED) {
  if (!PREPARED_FIXTURE_MANIFEST_CONFIGURED || !__ENV.FIXTURE_CUSTOMER_TOKENS_FILE
      || CUSTOMER_TOKENS_JSON === null || !__ENV.FIXTURE_CUSTOMER_EDGE_URL
      || !OWNER_VERIFICATION_ENABLED || !__ENV.FIXTURE_HANDOFF_URL
      || OWNER_PREFLIGHT_ONLY) {
    throw new Error("customer Edge write mode requires a prepared manifest, Party tokens, owner verification, handoff, and write-mode execution");
  }
  validateCustomerEdgeOrigin(__ENV.FIXTURE_CUSTOMER_EDGE_URL);
}
if (__ENV.FIXTURE_OWNER_PREFLIGHT_ONLY && !["true", "false"].includes(__ENV.FIXTURE_OWNER_PREFLIGHT_ONLY)) {
  throw new Error("FIXTURE_OWNER_PREFLIGHT_ONLY must be 'true' or 'false'");
}
if (PREPARED_FIXTURE_MANIFEST_CONFIGURED && !PREPARED_FIXTURE_MANIFEST_JSON.trim()) {
  throw new Error("FIXTURE_PREPARED_MANIFEST_FILE must contain a prepared manifest");
}
if (PREPARED_FIXTURE_MANIFEST_JSON !== null && !OWNER_PREFLIGHT_ONLY && !CUSTOMER_EDGE_WRITE_ENABLED) {
  throw new Error("FIXTURE_PREPARED_MANIFEST_FILE requires FIXTURE_OWNER_PREFLIGHT_ONLY=true");
}

const postLatency = new Trend("txn_post_ms", true);
const postSuccess = new Counter("txn_post_success");
const postFailure = new Counter("txn_post_failure");
const customerEdgePostLatency = new Trend("customer_edge_transfer_ms", true);
const customerEdgePostSuccess = new Counter("customer_edge_transfer_success");
const customerEdgePostFailure = new Counter("customer_edge_transfer_failure");

// k6 v0.53+ exposes the WebCrypto API as a global (no import) — no remote jslib dependency,
// no hand-rolled Math.random() UUID (CodeQL correctly flags Math.random() feeding anything
// named like a UUID/token as js/insecure-randomness; crypto.randomUUID() is the real fix, not
// a suppression — idempotency keys benefit from genuine uniqueness under concurrent VUs too).
function uuidv4() {
  return crypto.randomUUID();
}

function getToken() {
  const res = http.post(
    `${KEYCLOAK_URL}/realms/openbank/protocol/openid-connect/token`,
    { grant_type: "client_credentials", client_id: CLIENT_ID, client_secret: CLIENT_SECRET },
    { headers: { "Content-Type": "application/x-www-form-urlencoded" }, redirects: 0 },
  );
  if (res.status !== 200) {
    throw new Error(`token request failed: HTTP ${res.status}`);
  }
  return res.json("access_token");
}

function openAccount(token, partyId = uuidv4()) {
  const res = http.post(
    `${ACCOUNT_URL}/api/v1/accounts`,
    JSON.stringify({
      partyId,
      // product-catalog is not part of this local subset — account-service's ProductCatalogPort
      // is fail-OPEN (issue #668/PR #727) so an unreachable lookup still allows account
      // creation; an arbitrary UUID here is intentional, not a shortcut around a real check.
      productId: uuidv4(),
      accountType: "CURRENT",
      // CZK, not EUR: PaymentJournalFactory's cash-clearing leg for a one-sided (non-
      // internal-transfer) payment is hardcoded to a CZK-only GL account regardless of the
      // transaction's actual currency — a real bug found while building this benchmark
      // (flagged separately, see perf/reports/ for the exact symptom). A non-CZK funding
      // CREDIT gets a 422 from ledger-service and the transaction ends FAILED. CZK is the
      // only currency the seeded GL chart of accounts actually supports end-to-end today.
      currencyCode: CURRENCY,
      legalName: "K6 Benchmark Account",
    }),
    {
      redirects: 0,
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
        "Idempotency-Key": uuidv4(),
      },
    },
  );
  if (res.status !== 201) {
    throw new Error(`account creation failed: HTTP ${res.status}`);
  }
  return res.json("id");
}

function postTransaction(token, type, sourceAccountId, targetAccountId, amount) {
  const start = Date.now();
  const res = http.post(
    `${TXN_URL}/api/v1/transactions`,
    JSON.stringify({
      idempotencyKey: uuidv4(),
      type,
      sourceAccountId,
      targetAccountId,
      amount,
      currencyCode: CURRENCY,
      valueDate: new Date().toISOString().slice(0, 10),
      description: "k6 money-path write benchmark",
    }),
    {
      redirects: 0,
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${token}`,
      },
      tags: { name: `txn_${type.toLowerCase()}` },
      timeout: "30s", // PaymentWorkflow round-trip, not a plain HTTP call — generous budget.
    },
  );
  postLatency.add(Date.now() - start);
  const ok = res.status === 201;
  ok ? postSuccess.add(1) : postFailure.add(1);
  check(res, { "transaction 201": () => ok });
  return ok;
}

function postCustomerEdgeTransfer(group, pair) {
  const token = group.token;
  const request = customerTransferRequest(
    __ENV.FIXTURE_CUSTOMER_EDGE_URL,
    group.party_id,
    token,
    pair,
    uuidv4(),
    TRANSFER_AMOUNT,
  );
  const start = Date.now();
  const response = http.post(request.url, request.body, {
    ...request.params,
    tags: { name: "customer_edge_transfer" },
  });
  customerEdgePostLatency.add(Date.now() - start);
  const ok = response.status === 201;
  ok ? customerEdgePostSuccess.add(1) : customerEdgePostFailure.add(1);
  check(response, { "customer Edge transfer 201": () => ok });
  return ok;
}

export function setup() {
  if (CUSTOMER_EDGE_WRITE_ENABLED) {
    // CLI shortcuts such as --iterations, --vus or --duration replace the scenarios declared below.
    // Refuse to run the write path under anything but the declared one-iteration smoke.
    const scenarios = execution.test.options.scenarios || {};
    const names = Object.keys(scenarios);
    const smoke = scenarios.customer_edge_write_smoke;
    if (names.length !== 1 || !smoke || smoke.executor !== "shared-iterations"
        || smoke.iterations !== 1 || smoke.vus !== 1 || smoke.exec !== "customerEdgeWriteSmoke") {
      throw new Error("customer Edge write mode runs only as the declared one-iteration smoke; drop CLI execution overrides");
    }
  }
  const handoffEnabled = Boolean(__ENV.FIXTURE_HANDOFF_URL);
  const ownerUrl = __ENV.FIXTURE_OWNER_VERIFICATION_URL;
  const ownerPlanJson = __ENV.FIXTURE_OWNER_GROUP_PLAN;
  const ownerEnabled = Boolean(ownerUrl || ownerPlanJson);
  let ownerPlan = null;
  if (OWNER_PREFLIGHT_ONLY && !ownerEnabled) {
    throw new Error("FIXTURE_OWNER_PREFLIGHT_ONLY requires authenticated owner verification");
  }
  // Fail before requesting a token or creating accounts if the receiver's contract cannot
  // represent this pool. Without handoff, the existing benchmark sizing remains unchanged.
  if (handoffEnabled) {
    validateFixturePoolSizes(INDEPENDENT_POOL_SIZE, CONTENTION_POOL_SIZE);
    validateFixtureOrigin(__ENV.FIXTURE_HANDOFF_URL);
  }
  if (ownerEnabled) {
    if (!ownerUrl || !ownerPlanJson || !handoffEnabled) {
      throw new Error("owner verification requires FIXTURE_HANDOFF_URL, FIXTURE_OWNER_VERIFICATION_URL and FIXTURE_OWNER_GROUP_PLAN");
    }
    ownerPlan = validateFixtureOwnerPlan(
      JSON.parse(ownerPlanJson),
      INDEPENDENT_POOL_SIZE,
      CONTENTION_POOL_SIZE,
    );
    validateFixtureOwnerOrigin(ownerUrl);
  }
  const preparedManifest = PREPARED_FIXTURE_MANIFEST_JSON !== null
    ? parsePreparedFixtureManifest(
      JSON.parse(PREPARED_FIXTURE_MANIFEST_JSON),
      INDEPENDENT_POOL_SIZE,
      CONTENTION_POOL_SIZE,
    )
    : null;
  const token = preparedManifest ? null : getToken();
  const independentAccounts = preparedManifest ? [...preparedManifest.independent_account_ids] : [];
  const contentionAccounts = preparedManifest ? [...preparedManifest.contention_account_ids] : [];
  if (!preparedManifest) {
    function fund(id) {
      if (!postTransaction(token, "CREDIT", null, id, FUNDING_AMOUNT)) {
        throw new Error("account funding failed; no benchmark scenarios were started");
      }
    }

    const independentPartyIds = ownerPlan
      ? ownerPlan.independent_parties.flatMap(({ party_id, account_count }) => Array(account_count).fill(party_id))
      : [];
    for (let i = 0; i < INDEPENDENT_POOL_SIZE; i++) {
      const id = openAccount(token, ownerPlan ? independentPartyIds[i] : undefined);
      fund(id);
      independentAccounts.push(id);
    }

    const contentionPartyIds = ownerPlan
      ? ownerPlan.contention_parties.flatMap(({ party_id, account_count }) => Array(account_count).fill(party_id))
      : [];
    for (let i = 0; i < CONTENTION_POOL_SIZE; i++) {
      const id = openAccount(token, ownerPlan ? contentionPartyIds[i] : undefined);
      fund(id);
      contentionAccounts.push(id);
    }
  }

  const assignments = ownerPlan
    ? buildFixtureOwnerAssignments(independentAccounts, contentionAccounts, ownerPlan)
    : null;
  let customerEdgeGroups = null;
  if (CUSTOMER_EDGE_WRITE_ENABLED) {
    const tokens = parseCustomerPartyTokens(CUSTOMER_TOKENS_JSON, assignments);
    customerEdgeGroups = buildSamePartyTransferPairs([
      ...assignments.independent_groups,
      ...assignments.contention_groups,
    ]).map((group) => ({
      ...group,
      token: tokens[group.party_id],
    }));
  }

  // Optional fixture bridge for a separately-run local harness. It receives only synthetic
  // account IDs and funding metadata; the Keycloak token and client secret stay inside k6.
  // Leaving FIXTURE_HANDOFF_URL unset preserves the original benchmark behavior.
  if (handoffEnabled) {
    const manifest = preparedManifest ?? buildFixtureManifest(independentAccounts, contentionAccounts, CURRENCY, FUNDING_AMOUNT);
    handoffFixtureManifest((url, body, params) => http.post(url, body, params), __ENV.FIXTURE_HANDOFF_URL, manifest);
  }
  if (ownerPlan) {
    handoffFixtureOwnerAssignments(
      (url, body, params) => http.post(url, body, params),
      ownerUrl,
      assignments,
    );
  }

  return { token, independentAccounts, contentionAccounts, customerEdgeGroups };
}

export const options = {
  // Owner verification is bounded by the local observer. Customer Edge writes are a separate,
  // explicit one-iteration smoke; they consume a prepared fixture and never create or fund data.
  setupTimeout: CUSTOMER_EDGE_WRITE_ENABLED ? "120s" : OWNER_VERIFICATION_ENABLED ? "15m" : "60s",
  scenarios: OWNER_PREFLIGHT_ONLY ? {
    // Setup verifies each Party/account through Customer Edge. It may create/fund a fixture or
    // consume an already prepared manifest; this mode never dispatches transfer workload.
    owner_fixture_preflight: {
      executor: "shared-iterations",
      vus: 1,
      iterations: 1,
      exec: "ownerFixturePreflight",
    },
  } : CUSTOMER_EDGE_WRITE_SMOKE ? {
    customer_edge_write_smoke: {
      executor: "shared-iterations",
      vus: 1,
      iterations: 1,
      maxDuration: "60s",
      exec: "customerEdgeWriteSmoke",
    },
  } : {
    // Uncontended baseline: each iteration picks a random distinct pair from a pool large
    // enough that two VUs rarely touch the same account at once.
    steady_writes: {
      executor: "ramping-vus",
      exec: "steadyWrites",
      startVUs: 1,
      stages: [
        { duration: "20s", target: 10 },
        { duration: "40s", target: 10 },
        { duration: "10s", target: 0 },
      ],
      gracefulStop: "15s",
    },
    // Deliberate contention: many VUs transferring between the SAME 3 accounts — every
    // posting races another for the same account's optimistic-lock version. Starts after
    // steady_writes finishes so the two don't confound each other's latency numbers.
    contention_writes: {
      executor: "ramping-vus",
      exec: "contentionWrites",
      startVUs: 1,
      startTime: "75s",
      stages: [
        { duration: "10s", target: 15 },
        { duration: "30s", target: 15 },
        { duration: "10s", target: 0 },
      ],
      gracefulStop: "15s",
    },
  },
  thresholds: {
    // Advisory tripwires — run with --no-thresholds-fail (money-path-smoke.js convention).
    "txn_post_ms": ["p(95)<3000"],
    "txn_post_failure": ["count<1"],
  },
};

// CodeQL's js/insecure-randomness taint tracking merges this pool index with the
// Idempotency-Key header built in the same postTransaction() call (same pattern as
// uuidv4() above) — crypto.getRandomValues() over Math.random() closes that flow too,
// not just satisfies the query literally.
function randomPoolIndex(length) {
  // Plain `% length` on a uint32 is biased toward low indices whenever length doesn't evenly
  // divide 2^32 (CodeQL js/biased-cryptographic-random). Rejection sampling over the largest
  // multiple of length below 2^32 keeps the distribution uniform.
  const range = Math.floor(0x100000000 / length) * length;
  let x;
  do {
    x = crypto.getRandomValues(new Uint32Array(1))[0];
  } while (x >= range);
  return x % length;
}

function randomDistinctPair(pool) {
  const a = pool[randomPoolIndex(pool.length)];
  let b = pool[randomPoolIndex(pool.length)];
  while (b === a && pool.length > 1) {
    b = pool[randomPoolIndex(pool.length)];
  }
  return [a, b];
}

export function steadyWrites(data) {
  const [from, to] = randomDistinctPair(data.independentAccounts);
  postTransaction(data.token, "TRANSFER", from, to, TRANSFER_AMOUNT);
  sleep(0.2);
}

export function contentionWrites(data) {
  const [from, to] = randomDistinctPair(data.contentionAccounts);
  postTransaction(data.token, "TRANSFER", from, to, TRANSFER_AMOUNT);
}

export function ownerFixturePreflight() {
  check(true, { "owned fixture verification completed": (verified) => verified === true });
}

export function customerEdgeWriteSmoke(data) {
  if (!data.customerEdgeGroups || data.customerEdgeGroups.length === 0) {
    throw new Error("customer Edge write smoke requires verified Party account groups");
  }
  const group = data.customerEdgeGroups[0];
  const pair = group.pairs[0];
  if (!postCustomerEdgeTransfer(group, pair)) {
    throw new Error("customer Edge write smoke did not receive HTTP 201");
  }
}
