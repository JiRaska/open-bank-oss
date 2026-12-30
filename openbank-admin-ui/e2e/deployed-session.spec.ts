// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// AUTHENTICATED deployed smoke (#13171). Run by playwright.deployed-session.config.ts against the
// sandbox, after deployed-session.setup.ts has signed in through Keycloak as the least-privilege
// e2e operator (realm roles ROLE_VIEWER + ROLE_AUDITOR, no write role).
//
// READ-ONLY by construction: every non-GET request to the app's own origin (outside /api/auth/) is
// aborted and recorded, and each test asserts none was attempted. A smoke that could mutate the sandbox is not a smoke.
//
// The screen list is the auth-gate lane's list. Whether a screen is expected to RENDER or to send
// the operator to /auth/forbidden is derived from the same route guard the proxy enforces
// (src/lib/auth/roles.ts), so a screen this user cannot see is a least-privilege assertion, not a
// silent gap. A screen ROLE_OPERATOR can see is also opened as the synthetic operator.
import { expect, test, type Page } from './helpers/test'
import { OPERATOR_STATE } from '../playwright.deployed-session.config'
import { watchTraffic } from './deployed-session-guard'
import { pathAllowedByRoles } from '../src/lib/auth/roles'

const E2E_ROLES = ['ROLE_VIEWER', 'ROLE_AUDITOR']
const OPERATOR_ROLES = ['ROLE_OPERATOR']

const MONEY_PATH_SCREENS = [
  '/payments', '/sepa-instant', '/ledger', '/accounts', '/transactions', '/fx', '/clearing', '/swift',
  '/settlements', '/interest', '/sdd', '/standing-orders', '/treasury', '/cards', '/lending', '/fees',
  '/disputes', '/fraud', '/sanctions', '/pension', '/day-end', '/delegations', '/consents', '/approvals',
]

async function expectScreenRenders(page: Page, screen: string) {
  const { writes, serverErrors } = watchTraffic(page)
  const response = await page.goto(screen)
  expect(response?.status() ?? 0).toBeLessThan(500)
  expect(new URL(page.url()).pathname, 'redirected away from the screen').toBe(screen)

  const main = page.locator('main')
  await expect(main).toBeVisible()
  await expect(main.getByRole('heading').first()).toBeVisible()
  // Graceful-state rule: an undeployed backend renders DataUnavailable, never a raw failure.
  await expect(main).not.toContainText(/Application error|Internal Server Error|HTTP \d{3}/)
  // Bounded: a polling screen never goes idle, and that is not a failure.
  await page.waitForLoadState('networkidle', { timeout: 10_000 }).catch(() => {})
  expect(serverErrors, 'the screen depends on a failing API').toEqual([])
  expect(writes, 'a read-only smoke attempted a write').toEqual([])
}

const id = (screen: string) => `E2E-${screen.slice(1)}`

for (const screen of MONEY_PATH_SCREENS) {
  if (pathAllowedByRoles(screen, E2E_ROLES)) {
    test(`session: ${screen} renders for the e2e operator @sandbox-session @verifies:admin-ui/${id(screen)}`, async ({ page }) => {
      await expectScreenRenders(page, screen)
    })
    continue
  }
  test(`session: ${screen} is forbidden to the least-privilege operator @sandbox-session @verifies:admin-ui/${id(screen)}`, async ({ page }) => {
    const { writes } = watchTraffic(page)
    await page.goto(screen)
    const url = new URL(page.url())
    expect(url.pathname).toBe('/auth/forbidden')
    expect(url.searchParams.get('path')).toBe(screen)
    expect(writes).toEqual([])
  })
  if (pathAllowedByRoles(screen, OPERATOR_ROLES)) {
    test.describe(() => {
      test.use({ storageState: OPERATOR_STATE })
      test(`session: ${screen} renders for the synthetic operator @sandbox-session @verifies:admin-ui/${id(screen)}`, async ({ page }) => {
        await expectScreenRenders(page, screen)
      })
    })
  }
}

test.describe('deployed security posture', () => {
  test.use({ storageState: OPERATOR_STATE })
  test('rebuilt Pyrra running version has runtime evidence @sandbox-session', async ({ page }) => {
    const response = await page.request.get('/api/infra/lifecycle')
    expect(response.ok()).toBeTruthy()
    const detail = await response.json()
    const pyrra = detail.components?.find((component: { id: string }) => component.id === 'pyrra')
    expect(pyrra?.running?.version).toMatch(/^\d+\.\d+\.\d+$/)
    expect(pyrra.running.source).toMatch(/^prometheus-(runtime-digest-verified-tag|workload-image)$/)
    expect(pyrra.running.versions[0].count).toBeGreaterThanOrEqual(1)
    expect(pyrra.running.observedAt).toBeTruthy()
  })

  test('security posture follows the signed-in role in the header, page and API @sandbox-session', async ({ page }) => {
    const { writes, serverErrors } = watchTraffic(page)
    const session = await page.request.get('/api/auth/session')
    expect(session.status()).toBe(200)
    const roles: string[] = (await session.json()).user.roles
    const admin = roles.includes('ROLE_ADMIN') && !roles.includes('ROLE_DEMO')
    await page.setViewportSize({ width: 1280, height: 900 })
    if (!admin) {
      expect(roles).toContain('ROLE_OPERATOR')
      await page.goto('/system/health')
      await expect(page.getByRole('button', { name: /Quick search|Rychlé hledání/i })).toBeVisible()
      await expect(page.getByTestId('vuln-posture-badge')).toHaveCount(0)
    }
    const response = await page.goto('/security/vulnerabilities')
    expect(response?.status() ?? 0).toBeLessThan(500)
    // Keep an independent expectation here so widening the shared matrix cannot change the test.
    if (!admin) {
      const url = new URL(page.url())
      expect(url.pathname).toBe('/auth/forbidden')
      expect(url.searchParams.get('path')).toBe('/security/vulnerabilities')
      for (const resource of ['summary', 'findings']) {
        const denied = await page.request.get('/api/security/vulns/' + resource, { maxRedirects: 0 })
        expect(denied.status(), resource).toBe(403)
        expect(await denied.json()).toEqual({ error: 'forbidden' })
      }
      expect(serverErrors).toEqual([])
      expect(writes).toEqual([])
      return
    }
    await expect(page.getByRole('heading', { name: /Security posture|Bezpečnostní stav/i })).toBeVisible()

    const badge = page.getByTestId('vuln-posture-badge')
    const search = page.getByRole('button', { name: /Quick search|Rychlé hledání/i })
    await expect(badge).toBeVisible()
    await expect(badge).toContainText(/Public|Veřejné/i)
    await expect(badge).toHaveAttribute('href', '/security/vulnerabilities?zone=internet')
    await expect(page.getByTestId('vuln-zone-bar')).toHaveCount(0)

    for (const width of [1280, 1024]) {
      await page.setViewportSize({ width, height: 900 })
      await expect(search).toBeVisible()
      const a = await search.boundingBox()
      const b = await badge.boundingBox()
      expect(a).not.toBeNull()
      expect(b).not.toBeNull()
      expect(a!.width).toBeGreaterThanOrEqual(34)
      expect(a!.x + a!.width).toBeLessThanOrEqual(b!.x)
    }

    const detailResponse = await page.request.get('/api/security/vulns/findings')
    expect(detailResponse.ok()).toBeTruthy()
    const detail = await detailResponse.json()
    if (detail.summary?.state !== 'ok' && detail.summary?.state !== 'partial') {
      await expect(page.getByTestId('posture-not-ok')).toBeVisible()
    } else {
      const exposure = page.getByRole('region', { name: /Internet exposure|Veřejná expozice/i })
      await expect(exposure).toContainText(/Exact digest report coverage|Pokrytí reporty přesného digestu/i)
      const fullScanComplete = detail.digestCoverage?.complete === true && detail.exactScanCoverage?.complete === true
      await expect(page.getByTestId('posture-scan-scope-partial')).toHaveCount(fullScanComplete ? 0 : 1)
      const publicZone = detail.zones?.zones?.find((zone: { id: string }) => zone.id === 'internet')
      if (!fullScanComplete && publicZone?.scanned > 0) {
        await expect(badge).toContainText('C ≥')
      }

      const metrics = page.getByRole('region', { name: /Remediation times|Časy nápravy/i })
      await expect(metrics).toBeVisible()
      if (detail.remediation) {
        const row = metrics.getByRole('row').filter({ has: page.getByRole('cell', { name: /^(Verification|Ověření)$/i }) })
        const cells = row.getByRole('cell')
        const verify = detail.remediation['30d'].verify
        // Both locales render duration using the selected units and one decimal digit.
        const locale = (await page.locator('html').getAttribute('lang')) === 'cs' ? 'cs-CZ' : 'en-GB'
        const format = new Intl.NumberFormat(locale, { maximumFractionDigits: 1 })
        const expectedTime = (seconds: number | null) => {
          if (seconds === null) return /Not measured|Neměřeno/i
          if (seconds < 60) return `${format.format(seconds)} s`
          if (seconds < 3600) return `${format.format(seconds / 60)} min`
          if (seconds < 86400) return `${format.format(seconds / 3600)} h`
          return `${format.format(seconds / 86400)} d`
        }
        await expect(cells.nth(1)).toHaveText(expectedTime(verify.medianSeconds))
        await expect(cells.nth(2)).toHaveText(expectedTime(verify.p95Seconds))
        await expect(cells.nth(3)).toHaveText(expectedTime(verify.maxSeconds))
        await expect(cells.nth(4)).toHaveText(String(verify.sampleCount))
        await expect(cells.nth(5)).toHaveText(String(verify.missingCount))
        await metrics.getByRole('combobox').selectOption('90d')
        await expect(cells.nth(4)).toHaveText(String(detail.remediation['90d'].verify.sampleCount))
        await expect(cells.nth(5)).toHaveText(String(detail.remediation['90d'].verify.missingCount))
      } else {
        await expect(metrics).toContainText(/Fresh aggregate evidence is not yet available|Čerstvá agregovaná evidence zatím není k dispozici/i)
      }

    }

    expect(serverErrors, 'the screen depends on a failing API').toEqual([])
    expect(writes, 'the read-only smoke attempted a write').toEqual([])
  })
})
