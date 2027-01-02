// SPDX-License-Identifier: Apache-2.0
import { hasPermission, pathAllowedByRoles, type Permission } from '@/lib/auth/roles'
import { AUTHORITY_UUID } from '@/lib/context/authorityHistory'
import { isNavLocked, normalizeSearch, searchNavigation, visibleNavigation, type NavItem } from './catalog'

// Detail routes reviewed against the UI list links and page contracts.
// A payment ID is ambiguous across rails, so each rail has its own fixed query.
const recordRoutes = [
  { entity: 'account', page: '/accounts' },
  { entity: 'party', page: '/parties' },
  { entity: 'card', page: '/cards' },
  { entity: 'loan-application', page: '/lending', prefix: '/lending/applications' },
  { entity: 'sepa-payment', page: '/payments', suffix: '?type=SEPA' },
  { entity: 'domestic-payment', page: '/payments', suffix: '?type=DOMESTIC' },
  { entity: 'swift-message', page: '/swift' },
  { entity: 'settlement', page: '/settlements' },
  { entity: 'campaign', page: '/campaigns' },
  { entity: 'treasury-deal', page: '/treasury/deals' },
  { entity: 'factoring-invoice', page: '/factoring', prefix: '/factoring/invoices' },
  { entity: 'pension-application', page: '/pension', prefix: '/pension/applications' },
  { entity: 'pension-contract', page: '/pension', prefix: '/pension/contracts' },
]

function availableRecords(roles: string[]) {
  const pages = visibleNavigation(roles).filter(item => available(item, roles))
  return recordRoutes.filter(route => pages.some(item => item.href === route.page)
    && pathAllowedByRoles((route.prefix ?? route.page) + '/[id]', roles))
}

export function recordTools(roles: string[]) {
  const entities = availableRecords(roles).map(route => route.entity)
  if (!entities.length) return []
  return [{
    name: 'admin.ui.record',
    description: 'Prepare a detail link from a known record UUID. Opening it requires an explicit operator click. The destination checks record access.',
    inputSchema: {
      type: 'object', additionalProperties: false, required: ['entity', 'id'],
      properties: { entity: { type: 'string', enum: entities }, id: { type: 'string', format: 'uuid' } },
    },
  }]
}

export const navigationTools = [
  {
    name: 'admin.ui.pages',
    description: 'List the current internal destinations permitted for the operator. Supply nextOffset to continue.',
    inputSchema: {
      type: 'object', additionalProperties: false,
      properties: { offset: { type: 'integer', minimum: 0, maximum: 10000 } },
    },
  },
  {
    name: 'admin.ui.search',
    description: 'Search internal Admin UI pages by Czech or English title. Returns up to twelve choices.',
    inputSchema: {
      type: 'object', additionalProperties: false, required: ['query'],
      properties: { query: { type: 'string', minLength: 1, maxLength: 100 } },
    },
  },
  {
    name: 'admin.ui.navigate',
    description: 'Prepare an internal page link using a destination from admin.ui.search. The operator opens it explicitly.',
    inputSchema: {
      type: 'object', additionalProperties: false, required: ['destination'],
      properties: { destination: { type: 'string', minLength: 1, maxLength: 200 } },
    },
  },
]

function available(item: NavItem, roles: string[]) {
  return !item.external && /^\/[a-zA-Z0-9_-]+(?:\/[a-zA-Z0-9_-]+)*$/.test(item.href)
    && !isNavLocked(item, roles) && pathAllowedByRoles(item.href, roles)
}


// These pages have no separate sidebar entry. Require both the source area and
// the destination guard, including the stricter in-page creation/checker gates.
const childPages: ReadonlyArray<readonly [href: string, parent: string, permission: Permission, nameCs: string, nameEn: string]> = [
  ['/accounts/new', '/accounts', 'accounts:create', 'Otevřít nový účet', 'Open new account'],
  ['/approvals/communication', '/approvals', 'communication:style:decide', 'Schvalování stylu', 'Style approvals'],
  ['/campaigns/new', '/campaigns', 'campaign:create', 'Nová kampaň', 'New campaign'],
  ['/campaigns/referrals/new', '/campaigns', 'referral:program:create', 'Nový program doporučení', 'New referral program'],
  ['/cards/capabilities', '/cards', 'cards:view', 'Možnosti karet', 'Card capabilities'],
  ['/cards/disputes', '/cards', 'cards:issue', 'Karetní spory', 'Card disputes'],
  ['/cards/tokens', '/cards', 'cards:issue', 'Síťové tokeny', 'Network tokens'],
  ['/docs/adr', '/docs', 'docs:view', 'Architektonická rozhodnutí', 'Architecture decisions'],
  ['/docs/auth-flow', '/docs', 'docs:view', 'Přihlášení', 'Authentication flow'],
  ['/docs/control-tower', '/docs', 'security:view', 'Kontrolní centrum', 'Compliance Control Tower'],
  ['/docs/qrlesspay-readiness', '/docs/qrlesspay', 'docs:view', 'Připravenost QRlessPay', 'QRlessPay readiness'],
  ['/docs/sensors/environment', '/docs/sensors', 'docs:view', 'Senzory prostředí', 'Environment sensors'],
  ['/docs/sensors/motion', '/docs/sensors', 'docs:view', 'Senzory pohybu', 'Motion sensors'],
  ['/docs/sensors/privacy', '/docs/sensors', 'docs:view', 'Soukromí a senzory', 'Sensor privacy'],
  ['/docs/sensors/proximity', '/docs/sensors', 'docs:view', 'Senzory přiblížení', 'Proximity sensors'],
  ['/docs/sensors/shortcuts', '/docs/sensors', 'docs:view', 'Zkratky senzorů', 'Sensor shortcuts'],
  ['/docs/threat-models', '/docs', 'security:view', 'Registr modelů hrozeb', 'Threat model registry'],
  ['/docs/zero-trust', '/docs', 'security:view', 'Bezpečnostní mapa Zero Trust', 'Zero Trust security map'],
  ['/feedback', '/dashboard', 'feedback:view', 'Zpětná vazba k obrazovkám', 'Screen feedback'],
  ['/finops/allocation', '/finops', 'system:view', 'Rozdělení nákladů', 'FinOps allocation'],
  ['/iaops/costs', '/iaops', 'system:view', 'Náklady agentů', 'Agent costs'],
  ['/iaops/governance', '/iaops', 'system:view', 'Správa agentů', 'Agent governance'],
  ['/iaops/investigation', '/iaops', 'system:view', 'Šetření agentů', 'Agent investigation'],
  ['/iaops/merge-history', '/iaops', 'system:view', 'Historie sloučení', 'Merge history'],
  ['/observability/stack', '/observability', 'system:view', 'Přehled monitorování', 'Observability stack'],
  ['/observability/traces', '/observability', 'system:view', 'Prohlížeč trasování', 'Trace explorer'],
  ['/onboarding/analytics', '/onboarding', 'onboarding:view', 'Konverze onboardingu', 'Onboarding conversion'],
  ['/parties/new', '/parties', 'parties:create', 'Registrovat nový subjekt', 'Register new party'],
  ['/regulatory/obligations', '/regulatory', 'regulatory:view', 'Regulatorní povinnosti', 'Regulatory obligations'],
  ['/security/incidents', '/security', 'security:view', 'ICT incidenty', 'ICT incidents'],
  ['/security/vulnerabilities', '/security', 'vulns:detail', 'Zranitelnosti', 'Vulnerabilities'],
  ['/segments/new', '/segments', 'campaign:create', 'Nové publikum', 'New audience'],
  ['/system/tests/mobile', '/system/tests', 'system:view', 'Testování mobilní aplikace', 'Mobile app testing'],
  ['/system/tests/web', '/system/tests', 'system:view', 'Testování webové administrace', 'Web console testing'],
  ['/tools/posture-reports/findings', '/tools/posture-reports', 'posture-reports:view', 'Nálezy v reportech', 'Report findings'],
  ['/tools/posture-reports/matrix', '/tools/posture-reports', 'posture-reports:view', 'Matice reportů', 'Report matrix'],
]

function authorizedChildren(roles: string[]) {
  const parents = new Set(visibleNavigation(roles).filter(item => available(item, roles)).map(item => item.href))
  return childPages.filter(([href, parent, permission]) => parents.has(parent)
    && hasPermission(roles, permission) && pathAllowedByRoles(href, roles))
    .map(([href, , , nameCs, nameEn]) => ({ href, nameCs, nameEn }))
}

// Resolve again when the operator chooses a result. The request supplies a catalog key only.
export function callNavigationTool(name: string, args: unknown, roles: string[]) {
  if (!args || typeof args !== 'object' || Array.isArray(args)) return null
  if (name === 'admin.ui.pages') {
    if (Object.keys(args).some(key => key !== 'offset')) return null
    const offset = 'offset' in args ? args.offset : 0
    if (typeof offset !== 'number' || !Number.isSafeInteger(offset) || offset < 0 || offset > 10000) return null
    const catalog = visibleNavigation(roles).filter(item => available(item, roles))
    const unique = new Map([...catalog, ...authorizedChildren(roles)].map(item => [item.href, item]))
    const items = [...unique.values()].sort((a, b) => a.href.localeCompare(b.href, 'en'))
    const destinations = items.slice(offset, offset + 12)
      .map(({ href, nameCs, nameEn }) => ({ destination: href, nameCs, nameEn }))
    const next = offset + destinations.length
    return { destinations, nextOffset: next < items.length ? next : null }
  }
  if (name === 'admin.ui.record') {
    if (Object.keys(args).length !== 2 || !('id' in args) || !('entity' in args)
      || typeof args.id !== 'string' || !AUTHORITY_UUID.test(args.id)) return null
    const route = availableRecords(roles).find(entry => entry.entity === args.entity)
    if (!route) return null
    const href = (route.prefix ?? route.page) + '/' + args.id + (route.suffix ?? '')
    if (!pathAllowedByRoles(href.split('?')[0], roles)) return null
    return { href, nameCs: 'Otevřít záznam', nameEn: 'Open record' }
  }
  if (Object.keys(args).length !== 1) return null
  if (name === 'admin.ui.search' && 'query' in args && typeof args.query === 'string'
    && args.query.trim() && args.query.length <= 100) {
    const words = normalizeSearch(args.query).split(/\s+/)
    const children = authorizedChildren(roles).filter(item => {
      const text = normalizeSearch(item.nameCs + ' ' + item.nameEn + ' ' + item.href)
      return words.every(word => text.includes(word))
    })
    const pages = searchNavigation(args.query, roles).filter(item => available(item, roles))
    const destinations = [...pages, ...children].slice(0, 12)
      .map(({ href, nameCs, nameEn }) => ({ destination: href, nameCs, nameEn }))
    return { destinations }
  }
  if (name === 'admin.ui.navigate' && 'destination' in args && typeof args.destination === 'string'
    && args.destination.length <= 200) {
    const child = authorizedChildren(roles).find(entry => entry.href === args.destination)
    if (child) return child
    const item = visibleNavigation(roles).find(entry => entry.href === args.destination)
    if (item && available(item, roles)) return { href: item.href, nameCs: item.nameCs, nameEn: item.nameEn }
  }
  return null
}
