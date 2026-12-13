// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

// Browser evidence for the IAOps roster, section navigation and RCA workflow.

import { expect, test } from './helpers/test'
import { signInAsOperator } from './helpers/auth'

const GOVERNANCE_URL = '**/api/iaops/governance'
const AI_COSTS_URL = '**/api/finops/ai-costs'
const ANOMALIES_URL = '**/api/finops/anomalies'
const RCA_URL = '**/api/iaops/rca'

const GOV = {
  adrRef: 'ADR-0031',
  adrStatus: 'accepted',
  phase: 2,
  totalPhases: 4,
  phaseLabel: 'Assisted',
  enforcement: 'advisory',
  policyDefault: 'deny',
  agentsActing: 3,
  phaseRoadmap: [
    { number: 1, status: 'complete', title: 'Read-only oversight', outcome: 'agents read, humans act' },
    { number: 2, status: 'active', title: 'Assisted operation', outcome: 'agents propose, humans decide' },
  ],
  controlMaturity: {
    current: 3,
    total: 5,
    label: 'Assisted.',
    achieved: ['human approval queue', 'audit capture', 'read-only tools'],
    remaining: 'independent verification of operational evidence',
  },
  chartersAvailable: true,
  agentCount: 2,
  agents: [
    {
      id: 'sentinel', plane: 'control', charter: 'sentinel.md', owns: ['alert triage'], skills: ['prometheus'],
      dataRead: ['metrics'], pii: 'none', toolsAllow: ['query'], toolsDeny: ['write'],
      requiresHuman: ['every state change'], tokensPerRun: 1200, runsPerDay: 50,
    },
    {
      id: 'sre-helper', plane: 'development', charter: 'sre-helper.md', owns: ['release notes'], skills: ['git'],
      dataRead: ['prs'], pii: 'none', toolsAllow: ['read'], toolsDeny: ['merge'],
      requiresHuman: ['merge to main'], tokensPerRun: null, runsPerDay: null,
    },
  ],
  toolTiers: { query: ['prometheus', 'k8s'], act: [] },
  decisions: [
    { id: 'd1', title: 'Read-only posture', status: 'built', detail: 'agents cannot write' },
    { id: 'd2', title: 'Human approval queue', status: 'built', detail: 'PRs need a human' },
  ],
  decisionSummary: { built: 2, partial: 0, planned: 1, total: 3 },
  compliance: [
    { framework: 'EU AI Act', requirement: 'human oversight', control: 'approval queue', status: 'built' },
  ],
  auditTrail: {
    capture: ['prompt', 'output'],
    pipeline: ['collect', 'seal', 'store'],
    live: ['query audit'],
    planned: ['cross-check replay'],
  },
}

async function stubFinops(page: import('@playwright/test').Page) {
  await page.route(AI_COSTS_URL, route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ available: true, agents: [], coverage: null }),
  }))
  await page.route(ANOMALIES_URL, route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify({ anomalies: [] }),
  }))
}

test.beforeEach(async ({ context, baseURL, page }) => {
  await signInAsOperator(context, baseURL!)
  await page.route(GOVERNANCE_URL, route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: JSON.stringify(GOV),
  }))
  await stubFinops(page)
})

test('profiles appear on entry and governance opens from the section navigation', async ({ page }) => {
  await page.goto('/iaops')

  await expect(page.getByRole('heading', { name: 'Agent profiles' })).toBeVisible()
  await expect(page.getByText('sentinel').first()).toBeVisible()
  await expect(page.getByText('sre-helper').first()).toBeVisible()
  const sections = page.getByRole('navigation', { name: 'IAOps sections' })
  await expect(sections.getByRole('link', { name: 'Agent profiles' })).toHaveAttribute('aria-current', 'page')
  await sections.getByRole('link', { name: 'Governance', exact: true }).click()
  await expect(page).toHaveURL(/\/iaops\/governance$/)
  await expect(sections.getByRole('link', { name: 'Governance', exact: true })).toHaveAttribute('aria-current', 'page')
  await expect(page.getByText('Governance controls').first()).toBeVisible()
  await expect(page.getByText('3/5').first()).toBeVisible()
  await expect(page.getByText('Assisted operation').first()).toBeVisible()
  // Audit trail renders capture chips and the pipeline chain.
  await expect(page.getByText('prompt', { exact: true }).first()).toBeVisible()
  await expect(page.getByText('seal', { exact: true }).first()).toBeVisible()
})

test('profiles remain available when the optional cost read fails', async ({ page }) => {
  await page.unroute(AI_COSTS_URL)
  await page.route(AI_COSTS_URL, route => route.fulfill({ status: 500, body: 'boom' }))
  await page.goto('/iaops')

  await expect(page.getByRole('heading', { name: 'Agent profiles' })).toBeVisible()
  await expect(page.getByText('sentinel').first()).toBeVisible()
  await expect(page.getByText(/Failed to load|not responding/)).toHaveCount(0)
})

test('a failed governance read keeps navigation available and hides unvalidated profiles', async ({ page }) => {
  await page.unroute(GOVERNANCE_URL)
  await page.route(GOVERNANCE_URL, route => route.fulfill({ status: 500, body: 'boom' }))

  await page.goto('/iaops')

  await expect(page.getByText(/Failed to load: Agent profiles|is not responding|is not deployed/)).toBeVisible()
  await expect(page.getByRole('navigation', { name: 'IAOps sections' })).toBeVisible()
  // Half-rendered governance sections would imply controls that were never validated.
  await expect(page.getByText('sentinel')).toHaveCount(0)
  await expect(page.getByText('Governance controls')).toHaveCount(0)
})

test('RCA form posts the alert description and renders the investigation result', async ({ page }) => {
  let postedAsk: string | null = null
  await page.route(RCA_URL, async route => {
    expect(route.request().method()).toBe('POST')
    postedAsk = (route.request().postDataJSON() as { ask: string }).ask
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ rca: 'probable cause: memory limit below the JVM heap request' }),
    })
  })

  await page.goto('/iaops/investigation')
  await page.getByLabel('Alert description for RCA').fill('PodCrashLooping in payments, OOMKilled 8x in 15 minutes')
  await page.getByRole('button', { name: /Investigate/ }).click()

  await expect.poll(() => postedAsk).toBe('PodCrashLooping in payments, OOMKilled 8x in 15 minutes')
  await expect(page.getByText('probable cause: memory limit below the JVM heap request')).toBeVisible()
})

test('an RCA failure renders the error, never a stale result', async ({ page }) => {
  await page.route(RCA_URL, route => route.fulfill({
    status: 500,
    contentType: 'application/json',
    body: JSON.stringify({ error: 'holmes gateway timeout' }),
  }))

  await page.goto('/iaops/investigation')
  await page.getByLabel('Alert description for RCA').fill('payments pods restarting')
  await page.getByRole('button', { name: /Investigate/ }).click()

  await expect(page.getByText('holmes gateway timeout')).toBeVisible()
  await expect(page.getByText('probable cause:', { exact: false })).toHaveCount(0)
})
