// SPDX-License-Identifier: Apache-2.0
import { describe, it, expect } from 'vitest'
import { hasPermission, hasRole, hasAnyRole, ROLES, PERMISSIONS } from '@/lib/auth/roles'

describe('hasPermission', () => {
  // Treasury write endpoints admit only their desk roles (ADR-0315). Pension revision approval
  // likewise requires the separate legal counsel and product owner roles, never ADMIN alone.
  // treasury-rbac.guard.test.ts ties these to the Kotlin annotations.
  // #10896: NostroResource's upload endpoint is method-level APPROVER only, same shape as the
  // treasury deal writes above — ADMIN sits in the class-level @RolesAllowed but not this method's.
  const ADMIN_EXCLUDED_BY_SERVICE = new Set(['treasury:deal:create', 'treasury:deal:approve', 'treasury:deal:cancel', 'treasury:deal:override-limit', 'treasury:nostro:upload', 'catalog:revision-approve:LEGAL_COUNSEL', 'catalog:revision-approve:PRODUCT_OWNER', 'statutory-returns:operate', 'markets:grant:propose', 'markets:grant:revoke',
    // #16324 / ADR-0397 D5: ADMIN holds nothing in the legal area; the service denies it too.
    'legal:view', 'legal:intake', 'legal:evidence', 'legal:act', 'legal:approve', 'legal:restricted', 'legal:admin-packs-view',
    'legal:cases', 'legal:case-write', 'legal:replies', 'legal:reply-draft', 'legal:reply-requeue', 'legal:classify', 'legal:protected-read',
    'legal:protected-record', 'legal:court-notice', 'legal:propose', 'legal:funds-request', 'legal:funds-view',
    // ADR-0408: private sandbox scan reports come only from the viewer role of their own Keycloak client.
    'posture-reports:view',
    // account-service account.protected.status / client-document: ADMIN denied (ADR-0397 D5).
    'account:protected-status', 'account:protected-client-document', 'account:protected-client-document-erase',
    // operational-resilience read is ROLE_COMPLIANCE or ROLE_RISK; ADMIN alone is denied.
    'operational-resilience:view'])

  it('returns true for admin except specialist-only treasury and pension approvals', () => {
    const admin = [ROLES.ADMIN]
    for (const perm of Object.keys(PERMISSIONS) as (keyof typeof PERMISSIONS)[]) {
      expect(hasPermission(admin, perm), perm).toBe(!ADMIN_EXCLUDED_BY_SERVICE.has(perm))
    }
  })

  it('keeps operational resilience reads with compliance and risk, without an admin shortcut', () => {
    expect(hasPermission([ROLES.ADMIN], 'operational-resilience:view')).toBe(false)
    expect(hasPermission([ROLES.COMPLIANCE], 'operational-resilience:view')).toBe(true)
    expect(hasPermission([ROLES.RISK], 'operational-resilience:view')).toBe(true)
  })

  it('keeps pension legal and product approval with separate roles, without an admin shortcut', () => {
    expect(hasPermission([ROLES.ADMIN], 'catalog:revision-approve:LEGAL_COUNSEL')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'catalog:revision-approve:PRODUCT_OWNER')).toBe(false)
    expect(hasPermission([ROLES.PENSION_LEGAL_APPROVER], 'catalog:revision-approve:LEGAL_COUNSEL')).toBe(true)
    expect(hasPermission([ROLES.PENSION_LEGAL_APPROVER], 'catalog:revision-approve:PRODUCT_OWNER')).toBe(false)
    expect(hasPermission([ROLES.PENSION_PRODUCT_OWNER], 'catalog:revision-approve:LEGAL_COUNSEL')).toBe(false)
    expect(hasPermission([ROLES.PENSION_PRODUCT_OWNER], 'catalog:revision-approve:PRODUCT_OWNER')).toBe(true)
  })

  it('returns true when role is in allowed list', () => {
    expect(hasPermission([ROLES.COMPLIANCE], 'kyc:view')).toBe(true)
    expect(hasPermission([ROLES.AUDITOR], 'audit:view')).toBe(true)
    expect(hasPermission([ROLES.PAYMENTS], 'payments:create')).toBe(true)
  })

  it('returns false when role is not in allowed list', () => {
    expect(hasPermission([ROLES.VIEWER], 'accounts:create')).toBe(false)
    expect(hasPermission([ROLES.VIEWER], 'system:config')).toBe(false)
    expect(hasPermission([ROLES.API], 'payments:approve')).toBe(false)
  })

  it('returns false for empty roles array', () => {
    expect(hasPermission([], 'dashboard:view')).toBe(false)
  })

  it('returns true when at least one role matches', () => {
    expect(hasPermission([ROLES.VIEWER, ROLES.PAYMENTS], 'payments:approve')).toBe(true)
  })

  it('admits both halves of the KYC four-eyes split to the case queue, but only the reviewer to approve', () => {
    expect(hasPermission([ROLES.KYC_OPENER], 'kyc:view')).toBe(true)
    expect(hasPermission([ROLES.KYC_REVIEWER], 'kyc:view')).toBe(true)
    expect(hasPermission([ROLES.KYC_REVIEWER], 'kyc:approve')).toBe(true)
    // ADR-0116: the opener must never self-approve — the UI hides the action exactly as the
    // backend refuses it.
    expect(hasPermission([ROLES.KYC_OPENER], 'kyc:approve')).toBe(false)
  })

  it('matches party-service PII read roles without widening the backend gate', () => {
    expect(hasPermission([ROLES.ADMIN], 'parties:view')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR], 'parties:view')).toBe(true)
    expect(hasPermission([ROLES.VIEWER], 'parties:view')).toBe(true)
    expect(hasPermission([ROLES.KYC], 'parties:view')).toBe(true)
    expect(hasPermission([ROLES.COMPLIANCE], 'parties:view')).toBe(false)
    expect(hasPermission([ROLES.KYC_OPENER], 'parties:view')).toBe(false)
    expect(hasPermission([ROLES.KYC_REVIEWER], 'parties:view')).toBe(false)
  })

  it('admits the supervisor to payment approval and audit reading, not to creation', () => {
    expect(hasPermission([ROLES.SUPERVISOR], 'payments:approve')).toBe(true)
    expect(hasPermission([ROLES.SUPERVISOR], 'audit:view')).toBe(true)
    expect(hasPermission([ROLES.SUPERVISOR], 'payments:create')).toBe(false)
  })

  // Issue #5020: the demo account (ROLE_VIEWER + ROLE_DEMO only, no write-capable role — see
  // fix/demo-account-viewer-only) is admitted to exactly the *:view permissions verified safe
  // against their backend: onboarding-service accepts a plain VIEWER, and the system pages
  // proxy telemetry with no backend RBAC of their own. It must NOT be admitted to any
  // permission whose backend has no viewer-equivalent tier, or the nav would render a link
  // that 403s on click — worse than hiding it. That verification lives in each permission's
  // own comment in roles.ts; this test only pins the resulting boolean so a future edit that
  // silently widens or narrows demo's reach is caught here.
  it('admits the demo account to the two verified-safe view permissions, nothing else', () => {
    expect(hasPermission([ROLES.DEMO], 'onboarding:view')).toBe(true)
    expect(hasPermission([ROLES.DEMO], 'system:view')).toBe(true)
    // Structurally blocked — no backend viewer tier exists (verified by reading the
    // service's @RolesAllowed / rego, not assumed):
    expect(hasPermission([ROLES.DEMO], 'kyc:view')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'audit:view')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'audit:view')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'audit:view')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'agent:view')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'agent:view')).toBe(true)
    expect(hasPermission([ROLES.DEMO], 'delegations:view')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'notifications:view')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'regulatory:view')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'templates:view')).toBe(false)
    // Deliberate policy exclusion, not a technical gap — dispute-service's own rego documents
    // ROLE_VIEWER as excluded from compliance data on PII grounds; a product/compliance call,
    // not something this matrix should silently widen.
    expect(hasPermission([ROLES.DEMO], 'compliance:view')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'compliance:view')).toBe(false)
    expect(hasPermission([ROLES.COMPLIANCE], 'compliance:view')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'approvals:view')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'approvals:view')).toBe(true)
    expect(hasPermission([ROLES.VIEWER, ROLES.DEMO], 'sanctions:view')).toBe(false)
    expect(hasPermission([ROLES.VIEWER], 'sanctions:view')).toBe(true)
    expect(hasPermission([ROLES.VIEWER, ROLES.DEMO], 'statutory-returns:view')).toBe(false)
    expect(hasPermission([ROLES.VIEWER], 'statutory-returns:view')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR, ROLES.DEMO], 'legal:protected-read')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'legal:protected-read')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR, ROLES.DEMO], 'kyc:view')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'kyc:view')).toBe(true)
    expect(hasPermission([ROLES.COMPLIANCE, ROLES.DEMO], 'operational-resilience:view')).toBe(false)
    expect(hasPermission([ROLES.COMPLIANCE], 'operational-resilience:view')).toBe(true)
    // Demo must never gain a write-capable permission, regardless of what view access it holds.
    expect(hasPermission([ROLES.DEMO], 'accounts:create')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'transactions:reverse')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'payments:approve')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'system:config')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'catalog:author')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'catalog:author')).toBe(true)
    expect(hasPermission([ROLES.VIEWER, ROLES.DEMO], 'catalog:read')).toBe(false)
    expect(hasPermission([ROLES.VIEWER], 'catalog:read')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'catalog:read')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'payments:create')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'payments:create')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'cards:issue')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'factoring:operate')).toBe(false)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'parties:reveal-pii')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'parties:reveal-pii')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'lending:compliance:propose')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'lending:compliance:propose')).toBe(true)
    expect(hasPermission([ROLES.COMPLIANCE, ROLES.DEMO], 'lending:compliance:decide')).toBe(false)
    expect(hasPermission([ROLES.COMPLIANCE], 'lending:compliance:decide')).toBe(true)
    expect(hasPermission([ROLES.ADMIN, ROLES.DEMO], 'devops:decide')).toBe(false)
    expect(hasPermission([ROLES.ADMIN], 'devops:decide')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR, ROLES.DEMO], 'account:protected-status')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'account:protected-status')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR, ROLES.DEMO], 'account:protected-client-document')).toBe(false)
    expect(hasPermission([ROLES.OPERATOR], 'account:protected-client-document')).toBe(true)
    expect(hasPermission([ROLES.COMPLIANCE, ROLES.DEMO], 'account:protected-client-document-erase')).toBe(false)
    expect(hasPermission([ROLES.COMPLIANCE], 'account:protected-client-document-erase')).toBe(true)
  })

  // Flaky Test Hunter (ADR-0168, issue #5499): 'flaky-test-hunter:trigger' mirrors
  // FlakyTestResource's POST /check/trigger @RolesAllowed("ROLE_ADMIN") exactly — a viewer or
  // operator can read the findings list (via system:view on the /iaops page) but must never see
  // the "Run check now" action, same as the backend would 403 it.
  it('admits only ROLE_ADMIN to trigger a flaky-test-hunter check', () => {
    expect(hasPermission([ROLES.ADMIN], 'flaky-test-hunter:trigger')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR], 'flaky-test-hunter:trigger')).toBe(false)
    expect(hasPermission([ROLES.VIEWER], 'flaky-test-hunter:trigger')).toBe(false)
    expect(hasPermission([ROLES.DEMO], 'flaky-test-hunter:trigger')).toBe(false)
  })

  it('admits ROLE_ADMIN and ROLE_VIEWER to flaky-test-hunter:view, mirroring the GET /findings roles', () => {
    expect(hasPermission([ROLES.ADMIN], 'flaky-test-hunter:view')).toBe(true)
    expect(hasPermission([ROLES.VIEWER], 'flaky-test-hunter:view')).toBe(true)
    expect(hasPermission([ROLES.OPERATOR], 'flaky-test-hunter:view')).toBe(false)
  })
})

describe('hasRole', () => {
  it('returns true when role is present', () => {
    expect(hasRole([ROLES.ADMIN, ROLES.VIEWER], ROLES.ADMIN)).toBe(true)
  })

  it('returns false when role is absent', () => {
    expect(hasRole([ROLES.VIEWER], ROLES.ADMIN)).toBe(false)
  })

  it('returns false for empty roles', () => {
    expect(hasRole([], ROLES.OPERATOR)).toBe(false)
  })
})

describe('hasAnyRole', () => {
  it('returns true if any required role matches', () => {
    expect(hasAnyRole([ROLES.VIEWER], ROLES.ADMIN, ROLES.VIEWER)).toBe(true)
  })

  it('returns false if no required role matches', () => {
    expect(hasAnyRole([ROLES.API], ROLES.ADMIN, ROLES.COMPLIANCE)).toBe(false)
  })
})
