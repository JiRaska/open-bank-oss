// SPDX-License-Identifier: Apache-2.0

import { randomUUID } from 'node:crypto'
import { defineConfig, devices } from '@playwright/test'

const port = '3002'
const baseURL = `http://localhost:${port}`
// Give the local browser and local server the same fresh session secret for each launch.
const demoSecret = process.env.OPENBANK_STUDIO_DEMO_SECRET ?? randomUUID()
process.env.OPENBANK_STUDIO_DEMO_SECRET = demoSecret
process.env.NEXTAUTH_SECRET = demoSecret

export default defineConfig({
  testDir: './e2e',
  testMatch: '**/product-studio.demo.ts',
  workers: 1,
  timeout: 0,
  use: { ...devices['Desktop Chrome'], baseURL },
  webServer: {
    command: `npm run dev -- --hostname localhost -p ${port}`,
    url: baseURL,
    reuseExistingServer: false,
    timeout: 120_000,
    env: {
      OPENBANK_REPO_ROOT: '../',
      NEXTAUTH_URL: baseURL,
      NEXTAUTH_SECRET: demoSecret,
    },
  },
})
