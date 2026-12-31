// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
//
// Runs the account-overview journey exactly as the CronJob mounts it, with the CronJob's own fixture
// values, against a simulated customer edge. The listed extra accounts may hold any amount; an
// unlisted account with money, or a listed one without a readable balance, must fail the run.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

const MANIFEST = new URL(
  '../../openbank-infra/gitops/components/observability/cronjob-journey-account-overview.yaml',
  import.meta.url,
);
const manifest = readFileSync(MANIFEST, 'utf8');
const LISTING = 'the canary lists exactly its own ACTIVE fixture account';
const SAVINGS = '01a2a84e-7261-7422-af37-7648dc121042';
const BILLING = '01a2cb38-2558-7320-aee4-add415becec6';
const UNLISTED = '01a2ffff-0000-7000-8000-000000000001';
const PARTY = 'canary-party';

function cronJobEnv(name) {
  const found = [...manifest.matchAll(new RegExp(`- name: ${name}\\n\\s+value: "([^"]*)"`, 'g'))];
  assert.equal(found.length, 1, `${name} must be set exactly once on the CronJob`);
  return found[0][1];
}

function journeySource() {
  const block = manifest.match(/\n {2}journey\.js: \|\n([\s\S]*?)\n---\n/);
  assert.ok(block, 'the ConfigMap must carry journey.js');
  return block[1].replace(/^ {4}/gm, '').replace(/^import .*;$/gm, '').replace(/^export (default )?/gm, '');
}

const FIXTURE = cronJobEnv('FIXTURE_ACCOUNT_ID');
const ENV = {
  SYNTHETIC_CLIENT_SECRET: 'simulated',
  FIXTURE_ACCOUNT_ID: FIXTURE,
  FIXTURE_BALANCE: cronJobEnv('FIXTURE_BALANCE'),
  FIXTURE_CURRENCY: cronJobEnv('FIXTURE_CURRENCY'),
  KNOWN_EXTRA_ACCOUNT_IDS: cronJobEnv('KNOWN_EXTRA_ACCOUNT_IDS'),
};

/**
 * Runs one iteration and returns the names of the failed checks. `extras` maps an account id to its booked
 * CZK amount, to an object with one booked amount per currency, or to null for a balance that cannot be read.
 */
function failedChecks(extras, env = {}) {
  const settings = { ...ENV, ...env };
  const amounts = { [FIXTURE]: Number(ENV.FIXTURE_BALANCE), ...extras };
  const reply = (status, body) => ({
    status,
    json: (key) => (key ? body[key] : body),
  });
  const http = {
    post: () => reply(200, { access_token: 'simulated' }),
    get: (url, params) => {
      if (!params.headers) return reply(401, {});
      const [, kind, id] = url.match(/\/customer\/v1\/(accounts|balances)(?:\/(.+))?$/);
      const account = (accountId) => ({ id: accountId, status: 'ACTIVE', partyId: PARTY });
      if (!id) return reply(200, { data: Object.keys(amounts).map(account) });
      if (!(id in amounts)) return reply(403, {});
      if (kind === 'accounts') return reply(200, account(id));
      if (amounts[id] === null) return reply(503, {});
      const held = typeof amounts[id] === 'object' ? amounts[id] : { [ENV.FIXTURE_CURRENCY]: amounts[id] };
      return reply(200, {
        balances: Object.entries(held).map(([currency, amount]) => ({
          accountId: id, currency, bookedAmount: amount, availableAmount: amount, reservedAmount: 0,
        })),
      });
    },
  };
  const verdicts = {};
  const check = (_, checks) => {
    for (const [name, verdict] of Object.entries(checks)) verdicts[name] = verdict();
  };
  const entry = journeySource().replace(/^function \(\) \{$/m, 'return function () {');
  new Function('http', 'check', '__ENV', 'console', entry)(http, check, settings, { error() {} })();
  assert.equal(Object.keys(verdicts).length, 7, 'every declared check must be evaluated');
  return Object.keys(verdicts).filter((name) => !verdicts[name]);
}

test('the listed accounts pass with any amount', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1003.21, [BILLING]: 500 }), []);
  assert.deepEqual(failedChecks({ [SAVINGS]: 1004, [BILLING]: 451.07 }), []);
});

test('an empty unlisted account is tolerated', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1000, [BILLING]: 500, [UNLISTED]: 0 }), []);
});

test('an unlisted account with money fails', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1000, [BILLING]: 500, [UNLISTED]: 0.01 }), [LISTING]);
});

test('an unlisted overdrawn account fails', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1000, [BILLING]: 500, [UNLISTED]: -500 }), [LISTING]);
});

test('an unlisted account with money only in EUR fails', () => {
  assert.deepEqual(failedChecks({ [UNLISTED]: { EUR: 500 } }), [LISTING]);
});

test('an unlisted account with EUR next to an empty CZK balance fails, in either order', () => {
  assert.deepEqual(failedChecks({ [UNLISTED]: { CZK: 0, EUR: 500 } }), [LISTING]);
  assert.deepEqual(failedChecks({ [UNLISTED]: { EUR: 500, CZK: 0 } }), [LISTING]);
});

test('an unlisted account that is empty in every currency is tolerated', () => {
  assert.deepEqual(failedChecks({ [UNLISTED]: { CZK: 0, EUR: 0 } }), []);
});

test('a currency row without an amount fails, listed or not', () => {
  assert.deepEqual(failedChecks({ [UNLISTED]: { CZK: 0, EUR: null } }), [LISTING]);
  assert.deepEqual(failedChecks({ [BILLING]: { CZK: 500, EUR: null } }), [LISTING]);
});

test('the list names exactly the two deliberate accounts', () => {
  assert.deepEqual(ENV.KNOWN_EXTRA_ACCOUNT_IDS.split(','), [SAVINGS, BILLING]);
});

test('the billing account fails once it is taken off the list', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1000, [BILLING]: 500 }, { KNOWN_EXTRA_ACCOUNT_IDS: SAVINGS }), [LISTING]);
});

test('a listed account without a readable balance fails', () => {
  assert.deepEqual(failedChecks({ [SAVINGS]: 1000, [BILLING]: null }), [LISTING]);
});

test('a malformed list tolerates no account with money', () => {
  const broken = `${ENV.KNOWN_EXTRA_ACCOUNT_IDS},not-an-id`;
  assert.deepEqual(failedChecks({ [BILLING]: 500 }, { KNOWN_EXTRA_ACCOUNT_IDS: broken }), [LISTING]);
});
