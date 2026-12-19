// SPDX-License-Identifier: Apache-2.0
// ADR-0076 Layer 2 — Playwright E2E configuration
//
// Runs against an auto-started Next.js server (production in CI, development locally by default).
// Tests live in e2e/ and mock BFF endpoints via page.route() — no live services needed.
// Scoped to pages that render live service state (docs coverage, health, governance).

import { defineConfig, devices } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { readFileSync } from 'node:fs'

// ADR-0370 U2: a quarantined test is excluded from the gating run and runs alone, non-gating,
// when OPENBANK_E2E_QUARANTINE=only. The list is held honest by the admin-ui-flake-quarantine
// gate (owner, issue, expiry of at most 30 days).
const quarantineOnly = process.env.OPENBANK_E2E_QUARANTINE === 'only'
const perfOnly = process.env.OPENBANK_E2E_PERF === 'only'
const quarantined: RegExp[] = (
  JSON.parse(readFileSync('e2e/flaky-quarantine.json', 'utf8')).quarantine as { test: string }[]
).map(({ test }) => {
  const title = test.split(' › ').slice(1).join(' › ')
  return new RegExp(title.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'))
})

const e2ePort = process.env.OPENBANK_E2E_PORT ?? '3001'
const e2eBaseUrl = `http://localhost:${e2ePort}`
const useProductionServer = process.env.OPENBANK_E2E_SERVER === 'production' ||
  (Boolean(process.env.CI) && process.env.OPENBANK_E2E_SERVER !== 'development')
const buildProductionServer = useProductionServer && Boolean(process.env.CI) &&
  process.env.OPENBANK_E2E_PREBUILT !== 'true'

export default defineConfig({
  testDir: './e2e',
  // @deployed specs target the live sandbox via playwright.deployed.config.ts, not this stubbed server.
  // deployed-session.* sign in to the sandbox through Keycloak (playwright.deployed-session.config.ts).
  // ADR-0370 U6: @perf budgets run on their own (OPENBANK_E2E_PERF=only), never in the gating run.
  grepInvert: perfOnly ? [/@deployed|@sandbox-session/]
    : quarantineOnly ? [/@deployed|@sandbox-session|@perf/] : [/@deployed|@sandbox-session|@perf/, ...quarantined],
  // An empty quarantine selects nothing; `--pass-with-no-tests` in CI keeps that step green.
  ...(perfOnly ? { grep: [/@perf/] } : quarantineOnly ? { grep: quarantined.length ? quarantined : [/$^/] } : {}),
  testIgnore: ['image-delivery.spec.ts', 'deployed-session.*'],
  timeout: 30_000,
  expect: { timeout: 5_000 },
  // Fail fast in CI — one retry on flake
  retries: process.env.CI ? 1 : 0,
  // The suite has grown past 200 browser tests. One CI worker made its wall time grow
  // linearly until otherwise-green PR runs were cancelled near the end of the suite.
  // Files are isolated (fresh browser context plus route-local mocks), while tests inside
  // each file keep Playwright's default serial ordering, so four workers bound wall time
  // without weakening state isolation or retry evidence.
  workers: process.env.CI ? 4 : undefined,
  // CI retains both the human GitHub/HTML reports and a machine-readable JUnit
  // report. The latter is consumed by the shared Test Intelligence envelope;
  // merely exporting PLAYWRIGHT_JUNIT_OUTPUT_FILE in the workflow does nothing
  // unless the reporter is configured to write it.
  reporter: process.env.CI ? [
    ['github'],
    ['html', { open: 'never' }],
    ['junit', {
      outputFile: process.env.PLAYWRIGHT_JUNIT_OUTPUT_FILE ?? 'build/test-results/e2e/playwright.xml',
      // Preserve failed attempts when a retry passes. The collector retains only bounded
      // counts/durations from these entries; suite and testcase verdicts remain passed.
      includeRetries: true,
    }],
  ] : 'list',

  use: {
    baseURL: e2eBaseUrl,
    // Don't re-use browser state between tests — each spec gets a fresh page
    trace: 'on-first-retry',
    // Deterministic screenshots, DOM cardinality and Axe readings must not sample an outgoing
    // transition tree alongside its replacement. The product's reduced-motion path is itself
    // an accessibility contract and keeps every assertion enabled.
    reducedMotion: 'reduce',
  },

  // ADR-0370 U8: Firefox and WebKit run only when OPENBANK_E2E_ENGINES=all (the nightly
  // admin-ui-engines workflow); every PR keeps the single Chromium project and its wall time.
  projects: [
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'] },
    },
    ...(process.env.OPENBANK_E2E_ENGINES === 'all'
      ? [
          { name: 'firefox', use: { ...devices['Desktop Firefox'] } },
          { name: 'webkit', use: { ...devices['Desktop Safari'] } },
        ]
      : []),
  ],

  webServer: [{
    // CI builds before serving production, avoiding on-demand compilation and HMR races
    // across the browser suite. Local production runs can reuse a prior build; CI callers
    // that already built can opt out of the duplicate build with OPENBANK_E2E_PREBUILT.
    command: useProductionServer
      ? `${buildProductionServer ? 'npm run build && ' : ''}npm run start -- -p ${e2ePort}`
      : `npm run dev -- -p ${e2ePort}`,
    url: e2eBaseUrl,
    reuseExistingServer: !process.env.CI,
    timeout: buildProductionServer ? 300_000 : 120_000,
    env: {
      // Point docs bundle to the repo root so libs docs are found
      OPENBANK_REPO_ROOT: '../',
      // Disable auth for E2E tests. e2e/helpers/auth.ts mints session cookies with this
      // same secret (falls back to the same default) — keep the two in sync.
      NEXTAUTH_URL: e2eBaseUrl,
      NEXTAUTH_SECRET: process.env.NEXTAUTH_SECRET ?? 'e2e-test-secret',
      // Feature flag for /tools/posture-reports; the host is never contacted.
      OPENBANK_SANDBOX_POSTURE_REPORTS_URL: 'https://posture.e2e.invalid/',
      ...(useProductionServer ? {
        // Exercise the production URL policy without depending on a live identity provider.
        // E2E sessions are minted locally; the reserved .invalid host is never contacted.
        KEYCLOAK_PUBLIC_URL: 'https://keycloak.e2e.invalid',
        KEYCLOAK_CLIENT_SECRET: process.env.KEYCLOAK_CLIENT_SECRET ?? randomUUID(),
        // The browser server itself intentionally remains loopback HTTP in CI.
        ALLOW_INSECURE_STUDIO_URLS: 'true',
      } : {}),
    },
  }, {
    // The public developer portal is shipped as static HTML by nginx. Serve exactly its
    // source tree for the same browser suite so both pages get an axe run in CI.
    command: 'python3 -m http.server 8098 --bind 127.0.0.1 --directory ../openbank-developer-portal/site',
    url: 'http://127.0.0.1:8098/',
    reuseExistingServer: !process.env.CI,
    timeout: 30_000,
  }],
})
