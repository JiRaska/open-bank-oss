// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

/**
 * Security Excellence — jediný souhrnný pohled na bezpečnost celého ekosystému.
 *
 * Hub NAD existujícími specializovanými obrazovkami, ne náhrada: každý pilíř
 * (posture scan, ICT incidenty, fraud, AML, sankce, maker-checker schvalování,
 * audit, identita/KYC) si drží svou detailní stránku; tato obrazovka jen
 * agreguje jejich read-only signály do jednoho skóre a jednoho radarového
 * přehledu, s drill-through odkazy na detail.
 *
 * Degradace podle ADR-0056: doména, která neodpověděla, se vykreslí jako
 * explicitně nedostupná (nedostupná / nenasazená / bez oprávnění) — NIKDY
 * jako falešná nula nebo "vše OK". Skóre se počítá jen z domén, které
 * skutečně odpověděly.
 */

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import Link from 'next/link'
import {
  Shield, ScanLine, AlertTriangle, ShieldAlert, AlertOctagon, ClipboardCheck,
  ScrollText, Fingerprint, RefreshCw, ArrowRight, Scale, Package,
  Network, TrendingUp, KeyRound, Bug, FileClock, Timer,
} from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { PageHeader } from '@/components/ui/PageHeader'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { bi } from '@/lib/i18n/bilingual'
import { classifyBffFailure, svcUrl } from '@/lib/services/bff'
import { parseIctIncidentEnvelope, summarizeIctIncidents } from '@/lib/security/ictIncidentContract'
import { parseSecurityEnvelope, summarizeReachable } from '@/lib/security/summary'
import { hasSecurityObservations, isCurrentSecurityReport } from '@/lib/security/reportFreshness'
import { parseSecurityKpis, type SecurityKpis } from '@/lib/security/kpiContract'
import { classifySecurityKpiFreshness } from '@/lib/security/kpiFreshness'

// ── Doménové stavy ───────────────────────────────────────────────────────────

type DomainStatus = 'ok' | 'degraded' | 'critical' | 'unavailable' | 'loading'

interface Domain {
  id: string
  nameCs: string
  nameEn: string
  descCs: string
  descEn: string
  href?: string
  icon: React.ElementType
  status: DomainStatus
  /** 0–100; undefined u unavailable/loading */
  score?: number
  /** Klíčová metrika zobrazená na kartě (např. "3 otevřené incidenty"). */
  metricCs?: string
  metricEn?: string
  /** Důvod nedostupnosti (typed envelope). */
  unavailableReason?: string
}

const GRADE_TONES: Record<string, { text: string; bg: string; border: string }> = {
  'A+': { text: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  A: { text: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  B: { text: 'var(--info-text)', bg: 'var(--info-bg)', border: 'var(--info-border)' },
  C: { text: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  D: { text: 'var(--danger-text)', bg: 'var(--danger-bg)', border: 'var(--danger-border)' },
  F: { text: 'var(--danger-text)', bg: 'var(--danger-bg)', border: 'var(--danger-border)' },
}

const gradeTone = (grade: string) => GRADE_TONES[grade] ?? { text: 'var(--text-secondary)', bg: 'var(--surface-2)', border: 'var(--border)' }

function gradeFor(score: number): string {
  if (score >= 95) return 'A+'
  if (score >= 88) return 'A'
  if (score >= 75) return 'B'
  if (score >= 60) return 'C'
  if (score >= 40) return 'D'
  return 'F'
}

const STATUS_TONE: Record<DomainStatus, { color: string; bg: string; border: string }> = {
  ok:          { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  degraded:    { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  critical:    { color: 'var(--danger-text)', bg: 'var(--danger-bg)', border: 'var(--danger-border)' },
  unavailable: { color: 'var(--text-tertiary)', bg: 'var(--surface-3)', border: 'var(--border)' },
  loading:     { color: 'var(--text-tertiary)', bg: 'var(--surface-3)', border: 'var(--border)' },
}

// ── Fan-out fetchery — každý vrací partial update domény, nikdy nehodí ───────

interface SafeJsonResult {
  ok: boolean
  status: number
  failure?: string
  body: unknown
}

async function safeJson(url: string): Promise<SafeJsonResult> {
  try {
    const res = await fetch(url, { cache: 'no-store', signal: AbortSignal.timeout(8000) })
    if (!res.ok) return { ok: false, status: res.status, failure: await classifyBffFailure(res), body: null }
    return { ok: true, status: res.status, body: await res.json() }
  } catch {
    return { ok: false, status: 0, failure: 'unreachable', body: null }
  }
}

// Patch je definován až tady (za safeJson): typový alias končící `>>` těsně před
// generickou funkcí by se v i18n guard detektoru (`>…<` regex) přečetl jako
// JSX text — interface SafeJsonResult výše a toto pořadí tomu předchází.
type Patch = Partial<Pick<Domain, 'status' | 'score' | 'metricCs' | 'metricEn' | 'unavailableReason'>>

const unavailable = (reason: string): Patch => ({ status: 'unavailable', unavailableReason: reason })

async function fetchPosture(): Promise<Patch> {
  const { ok, body } = await safeJson('/api/security')
  if (!ok) return unavailable('unreachable')
  let env
  try { env = parseSecurityEnvelope(body) } catch { return unavailable('invalid_evidence') }
  if (!env.available) return unavailable(env.reason)
  if (!isCurrentSecurityReport(env.source, env.freshness, env.scannerStatus)) {
    return unavailable(env.freshness === 'stale' ? 'stale_snapshot' : env.freshness === 'unknown' ? 'unknown_freshness' : 'scanner_unavailable')
  }
  const r = env.report
  const summary = summarizeReachable(r.serviceResults)
  if (!hasSecurityObservations(summary.reachableCount)) return unavailable('no_observations')
  const sourceNoteCs = env.source === 'ci-bundle' ? ' · CI snapshot' : ''
  const sourceNoteEn = env.source === 'ci-bundle' ? ' · CI bundle' : ''
  return {
    status: summary.criticalCount > 0 ? 'critical' : summary.highCount > 0 ? 'degraded' : 'ok',
    score: summary.avgScore,
    metricCs: `${summary.criticalCount} krit. / ${summary.highCount} vys. nálezů · ${summary.reachableCount}/${r.totalServices} služeb${sourceNoteCs}`,
    metricEn: `${summary.criticalCount} crit. / ${summary.highCount} high findings · ${summary.reachableCount}/${r.totalServices} services${sourceNoteEn}`,
  }
}

async function fetchIncidents(): Promise<Patch> {
  const { ok, body } = await safeJson('/api/security/incidents')
  if (!ok) return unavailable('unreachable')
  let env
  try {
    env = parseIctIncidentEnvelope(body)
  } catch {
    return unavailable('invalid_evidence')
  }
  if (!env.available) return unavailable(env.reason)
  const summary = summarizeIctIncidents(env.incidents)
  return {
    status: summary.status,
    score: summary.score,
    metricCs: `${summary.open} otevřených (${summary.openCritical} kritických) · ${summary.unreported} nenahlášených`,
    metricEn: `${summary.open} open (${summary.openCritical} critical) · ${summary.unreported} unreported`,
  }
}

async function fetchFraud(): Promise<Patch> {
  const { ok, status, body } = await safeJson(svcUrl('fraud-service', '/api/v1/fraud/review-queue', { limit: '100' }))
  if (!ok) return unavailable(status === 404 ? 'not_deployed' : status === 401 || status === 403 ? 'unauthorized' : 'unreachable')
  const items = Array.isArray(body) ? body : ((body as { items?: unknown[]; queue?: unknown[] })?.items ?? (body as { queue?: unknown[] })?.queue ?? [])
  const pending = items.length
  return {
    status: pending > 20 ? 'degraded' : 'ok',
    score: Math.max(0, 100 - pending * 4),
    metricCs: `${pending} ve frontě ke kontrole`,
    metricEn: `${pending} in the review queue`,
  }
}

async function fetchAml(): Promise<Patch> {
  const { ok, status, body } = await safeJson(svcUrl('aml-service', '/api/v1/aml/cases'))
  if (!ok) return unavailable(status === 404 ? 'not_deployed' : status === 401 || status === 403 ? 'unauthorized' : 'unreachable')
  const items = Array.isArray(body) ? body : ((body as { cases?: unknown[] })?.cases ?? [])
  const open = (items as Array<{ status?: string }>).filter(c => !/closed/i.test(c.status ?? ''))
  return {
    status: open.length > 0 ? 'degraded' : 'ok',
    score: Math.max(0, 100 - open.length * 10),
    metricCs: `${open.length} otevřených případů`,
    metricEn: `${open.length} open cases`,
  }
}

async function fetchSanctions(): Promise<Patch> {
  const { ok, body } = await safeJson('/api/sanctions/approvals')
  if (!ok) return unavailable('unreachable')
  const env = body as { available?: boolean; reason?: string; approvals?: Array<{ status?: string }> }
  if (env.available === false) return unavailable(env.reason ?? 'not_deployed')
  const pending = (env.approvals ?? (Array.isArray(body) ? body as unknown[] : [])).filter(
    a => /pending/i.test((a as { status?: string }).status ?? 'pending'),
  ).length
  return {
    status: pending > 0 ? 'degraded' : 'ok',
    score: Math.max(0, 100 - pending * 15),
    metricCs: `${pending} čekajících schválení`,
    metricEn: `${pending} pending approvals`,
  }
}

async function fetchApprovals(): Promise<Patch> {
  const { ok, body } = await safeJson('/api/approvals/pending')
  if (!ok) return unavailable('unreachable')
  const items = Array.isArray(body) ? body : ((body as { items?: unknown[] })?.items ?? [])
  const pending = items.length
  return {
    status: pending > 10 ? 'degraded' : 'ok',
    score: Math.max(0, 100 - pending * 3),
    metricCs: `${pending} čeká na maker-checker`,
    metricEn: `${pending} awaiting maker-checker`,
  }
}

async function fetchAudit(): Promise<Patch> {
  // Read a single persisted checkpoint. A full integrity walk belongs to the audit service's scheduler.
  const { ok, failure, body } = await safeJson(svcUrl('audit-service', '/api/v1/audit/anchors', { limit: '1' }))
  if (!ok) return unavailable(failure ?? 'error')
  if (!Array.isArray(body)) return unavailable('invalid_evidence')
  if (body.length === 0) return unavailable('no_audit_checkpoint')

  const [anchor] = body as Array<{ chainStatus?: unknown; signature?: unknown; signedAt?: unknown } | null>
  if (!anchor || (anchor.chainStatus !== 'INTACT' && anchor.chainStatus !== 'BROKEN')
    || (anchor.signature != null && typeof anchor.signature !== 'string')
    || typeof anchor.signedAt !== 'string') return unavailable('invalid_evidence')
  const capturedAt = Date.parse(anchor.signedAt)
  if (!Number.isFinite(capturedAt) || capturedAt > Date.now() + 5 * 60_000) return unavailable('invalid_evidence')
  if (anchor.chainStatus === 'BROKEN') {
    return { status: 'critical', score: 0, metricCs: 'Kontrolní bod hlásí porušený řetězec', metricEn: 'Checkpoint reports a broken chain' }
  }
  if (!anchor.signature?.trim()) {
    return { status: 'degraded', score: 0, metricCs: 'Poslední kontrolní bod je bez podpisu', metricEn: 'Latest checkpoint is unsigned' }
  }
  // The audit-service captures hourly. Allow a missed capture before withholding the score.
  if (Date.now() - capturedAt >= 2 * 60 * 60_000) return unavailable('stale_audit_checkpoint')
  return {
    status: 'ok', score: 100,
    metricCs: 'Poslední podepsaný kontrolní bod hlásí neporušený řetězec',
    metricEn: 'Latest signed checkpoint reports an intact chain',
  }
}

async function fetchIdentity(): Promise<Patch> {
  const { ok, failure, body } = await safeJson(svcUrl('pid-service', '/api/v1/parties/cases'))
  if (!ok) return unavailable(failure ?? 'error')
  // PID lists only active cases. Fail closed if the response no longer matches that contract.
  if (!Array.isArray(body) || !body.every(item => item?.status === 'OPEN' || item?.status === 'AWAITING_SECOND_APPROVAL')) {
    return unavailable('invalid_evidence')
  }
  const open = body.length
  return {
    status: open > 10 ? 'degraded' : 'ok',
    score: Math.max(0, 100 - open * 5),
    metricCs: `${open} aktivních případů ověření identity`,
    metricEn: `${open} active identity verification cases`,
  }
}

async function fetchSbom(): Promise<Patch> {
  // SBOM drift = image↔GitOps shoda per money-path služba (ADR-0030 D5). 503 znamená
  // "ještě neproskenováno" — typed unavailable, nikdy falešné OK.
  const { ok, status, body } = await safeJson('/api/sbom/drift')
  if (!ok) return unavailable(status === 503 ? 'not_deployed' : status === 401 || status === 403 ? 'unauthorized' : 'unreachable')
  const services = (body as { services?: Record<string, { status: string; inSync?: boolean }> })?.services ?? {}
  const entries = Object.values(services)
  const checked = entries.filter(e => e.status === 'checked')
  const outOfSync = checked.filter(e => e.inSync === false).length
  if (checked.length === 0) return unavailable('not_deployed')
  const ratio = checked.length ? (checked.length - outOfSync) / checked.length : 1
  return {
    status: outOfSync > 0 ? 'degraded' : 'ok',
    score: Math.round(ratio * 100),
    metricCs: `${outOfSync} mimo sync z ${checked.length} služeb`,
    metricEn: `${outOfSync} out of sync of ${checked.length} services`,
  }
}

// ── ADR-0279 KPI domény: čtou jeden CI-generovaný snapshot (/api/security/kpis) ──

type KpisSnapshot = SecurityKpis

type KpisSnapshotResult = {
  snapshot: KpisSnapshot | null
  freshness: 'fresh' | 'stale' | 'unavailable'
  staleCause?: 'data-age' | 'publisher'
}

async function fetchKpis(): Promise<KpisSnapshotResult> {
  const { ok, body } = await safeJson('/api/security/kpis')
  if (!ok) return { snapshot: null, freshness: 'unavailable' }
  const env = body as { available?: unknown; kpis?: unknown; status?: unknown }
  if (env?.available !== true) return { snapshot: null, freshness: 'unavailable' }
  try {
    const snapshot = parseSecurityKpis(env.kpis)
    const ageFreshness = classifySecurityKpiFreshness(snapshot.generatedAt)
    const freshness = env.status === 'stale' || ageFreshness === 'stale' ? 'stale' : 'fresh'
    return {
      snapshot,
      freshness,
      ...(freshness === 'stale' ? { staleCause: ageFreshness === 'stale' ? 'data-age' : 'publisher' } : {}),
    }
  } catch {
    return { snapshot: null, freshness: 'unavailable' }
  }
}

async function fetchSegmentation(snap: KpisSnapshot | null): Promise<Patch> {
  // NetworkPolicy coverage KPI (gate netpol-coverage-kpi): na CNI bez audit módu
  // je podíl komponent se zvolenou ingress policy = postoj segmentace.
  const n = snap?.netpol
  if (!n?.available || n.coveragePct == null) return unavailable('collector_unavailable')
  return {
    status: n.coveragePct < 100 ? 'degraded' : 'ok',
    score: n.coveragePct,
    metricCs: `${n.covered}/${n.total} komponent s ingress policy (${n.coveragePct} %)`,
    metricEn: `${n.covered}/${n.total} components with ingress policy (${n.coveragePct}%)`,
  }
}

async function fetchFreshness(snap: KpisSnapshot | null): Promise<Patch> {
  const f = snap?.freshness
  if (!f?.available || f.fleetScore == null) return unavailable('collector_unavailable')
  return {
    status: f.fleetScore < 60 ? 'degraded' : 'ok',
    score: f.fleetScore,
    metricCs: `fleet freshness ${f.fleetScore}/100${f.unknownModules ? ` · ${f.unknownModules} neznámých` : ''}`,
    metricEn: `fleet freshness ${f.fleetScore}/100${f.unknownModules ? ` · ${f.unknownModules} unknown` : ''}`,
  }
}

async function fetchCredentials(snap: KpisSnapshot | null): Promise<Patch> {
  // Long-lived credentials: skóre = podíl statických secretů s rotačním deadlinem;
  // overdue deadline je critical, ne degraded — prošlá rotace je aktivní dluh.
  const c = snap?.credentials
  if (!c?.available || c.staticSecrets == null) return unavailable('collector_unavailable')
  const declared = c.withDeadline ?? 0
  const score = c.staticSecrets ? Math.round((declared / c.staticSecrets) * 100) : 100
  return {
    status: (c.overdue ?? 0) > 0 ? 'critical' : declared < c.staticSecrets ? 'degraded' : 'ok',
    score,
    metricCs: `${declared}/${c.staticSecrets} statických s deadlinem${c.overdue ? ` · ${c.overdue} po lhůtě` : ''}`,
    metricEn: `${declared}/${c.staticSecrets} static with a deadline${c.overdue ? ` · ${c.overdue} overdue` : ''}`,
  }
}

async function fetchFuzz(snap: KpisSnapshot | null): Promise<Patch> {
  // DAST coverage (ADR-0279 #2): podíl in-scope služeb, které poslední api-fuzz běh
  // skutečně profuzzoval (exercised-surface záznam), ne jen zobrazil v job listu.
  const z = snap?.fuzz
  if (!z?.available || z.coveragePct == null) return unavailable('collector_unavailable')
  // Auth-blocked operations ran no handler logic: say so next to the green, never fold them in.
  const notRun = z.totalNotRun ?? 0
  const blockedSvc = z.authBlockedServices ?? 0
  const notRunNote = notRun || blockedSvc
    ? {
        cs: ` · ${notRun} operací neproběhlo (jen 401/403)${blockedSvc ? `, ${blockedSvc} služeb zcela blokováno` : ''}`,
        en: ` · ${notRun} ops not run (401/403 only)${blockedSvc ? `, ${blockedSvc} services fully auth-blocked` : ''}`,
      }
    : { cs: '', en: '' }
  return {
    status: z.coveragePct < 100 ? 'degraded' : 'ok',
    score: z.coveragePct,
    metricCs: `${z.tested}/${z.inScope} služeb profuzzováno · ${z.totalExercised} operací${notRunNote.cs}${z.excludedCount ? ` · ${z.excludedCount} vyjmuto` : ''}${z.runDate ? ` · ${z.runDate}` : ''}`,
    metricEn: `${z.tested}/${z.inScope} services fuzzed · ${z.totalExercised} ops${notRunNote.en}${z.excludedCount ? ` · ${z.excludedCount} excluded` : ''}${z.runDate ? ` · ${z.runDate}` : ''}`,
  }
}


async function fetchThreatModels(snap: KpisSnapshot | null): Promise<Patch> {
  // Threat-model stáří (ADR-0279 #23): money-path služba bez modelu je critical
  // (governance pravidlo), model > 90 dní bez změny je stale — prose, které nikdo
  // nepřepočítal proti kódu.
  const m = snap?.threatModels
  if (!m?.available || m.moneyPathTotal == null) return unavailable('collector_unavailable')
  const pct = Math.round(100 * (m.withModel ?? 0) / m.moneyPathTotal)
  const missing = (m.withModel ?? 0) < m.moneyPathTotal
  return {
    status: missing ? 'critical' : (m.staleCount ?? 0) > 0 ? 'degraded' : 'ok',
    score: pct,
    metricCs: `${m.withModel}/${m.moneyPathTotal} money-path s modelem · nejstarší ${m.oldestDays} d${m.staleCount ? ` · ${m.staleCount} zastaralých` : ''}`,
    metricEn: `${m.withModel}/${m.moneyPathTotal} money-path with a model · oldest ${m.oldestDays}d${m.staleCount ? ` · ${m.staleCount} stale` : ''}`,
  }
}

const MTTR_NO_HISTORY = bi('zatím bez fix dat', 'no fix history yet')

async function fetchMttr(snap: KpisSnapshot | null): Promise<Patch> {
  // CVE remediation (SLO S1 proxy přes Dependabot alerts, critical+high): otevřená
  // kritická zranitelnost > 14 dní je critical postoj; median fix čas se ukáže,
  // jakmile historie existuje.
  const v = snap?.mttr
  if (!v?.available) {
    const reason = v?.reason
    return unavailable(reason === 'dependabot_access_unavailable' || reason?.startsWith('dependabot alerts API answered 403')
      ? 'dependabot_access_unavailable'
      : 'collector_unavailable')
  }
  const open = v.openCount ?? 0
  const oldest = v.oldestOpenDays ?? 0
  const median = v.medianFixDays != null ? `median fix ${v.medianFixDays} d` : MTTR_NO_HISTORY.cs
  const medianEn = v.medianFixDays != null ? `median fix ${v.medianFixDays}d` : MTTR_NO_HISTORY.en
  return {
    status: open > 0 ? (oldest > 14 ? 'critical' : 'degraded') : 'ok',
    score: open > 0 ? Math.max(0, 100 - oldest) : 100,
    metricCs: `${open} otevřených krit/vysokých${open ? ` · nejstarší ${oldest} d` : ''} · ${median}`,
    metricEn: `${open} open crit/high${open ? ` · oldest ${oldest}d` : ''} · ${medianEn}`,
  }
}

// ── Stránka ──────────────────────────────────────────────────────────────────

const DOMAIN_DEFS: Array<Omit<Domain, 'status'>> = [
  { id: 'posture',   icon: ScanLine,       href: '/security',
    nameCs: 'Bezpečnostní posture', nameEn: 'Security Posture',
    descCs: 'Fleet-wide scan, OWASP Top 10, hlavičky, compliance', descEn: 'Fleet-wide scan, OWASP Top 10, headers, compliance' },
  { id: 'incidents', icon: AlertTriangle,  href: '/security/incidents',
    nameCs: 'ICT incidenty (DORA)', nameEn: 'ICT Incidents (DORA)',
    descCs: 'Registr incidentů, hlášení regulátorovi', descEn: 'Incident register, regulator reporting' },
  { id: 'fraud',     icon: ShieldAlert,    href: '/fraud',
    nameCs: 'Fraud', nameEn: 'Fraud',
    descCs: 'Fronta ke kontrole, detekce podvodů', descEn: 'Review queue, fraud detection' },
  { id: 'aml',       icon: AlertOctagon,   href: '/aml',
    nameCs: 'AML', nameEn: 'AML',
    descCs: 'Případy praní peněz, podezřelé transakce', descEn: 'Money-laundering cases, suspicious transactions' },
  { id: 'sanctions', icon: Shield,         href: '/sanctions',
    nameCs: 'Sankce', nameEn: 'Sanctions',
    descCs: 'Screening listů, blokované strany', descEn: 'List screening, blocked parties' },
  { id: 'approvals', icon: ClipboardCheck, href: '/approvals',
    nameCs: 'Maker-checker', nameEn: 'Maker-checker',
    descCs: 'Federovaná schvalovací schránka', descEn: 'Federated approval inbox' },
  { id: 'audit',     icon: ScrollText,     href: '/audit',
    nameCs: 'Auditní stopa', nameEn: 'Audit Trail',
    descCs: 'Neměnná evidence událostí', descEn: 'Immutable event evidence' },
  { id: 'identity',  icon: Fingerprint,    href: '/identity-cases',
    nameCs: 'Identita & KYC', nameEn: 'Identity & KYC',
    descCs: 'Ověření identity, deduplikace stran', descEn: 'Identity verification, party dedup' },
  { id: 'sbom',      icon: Package,        href: '/system/inventory',
    nameCs: 'Supply chain (SBOM)', nameEn: 'Supply Chain (SBOM)',
    descCs: 'Image↔GitOps drift, inventář komponent, CVE', descEn: 'Image↔GitOps drift, component inventory, CVEs' },
  { id: 'segmentation', icon: Network,
    nameCs: 'Segmentace sítě', nameEn: 'Network Segmentation',
    descCs: 'NetworkPolicy coverage KPI — podíl komponent s ingress policy', descEn: 'NetworkPolicy coverage KPI — share of components with ingress policy' },
  { id: 'freshness', icon: TrendingUp,
    nameCs: 'Čerstvost závislostí', nameEn: 'Dependency Freshness',
    descCs: 'Fleet skóre 0–100 z catalog pinů vs Maven Central', descEn: 'Fleet score 0–100 from catalog pins vs Maven Central' },
  { id: 'credentials', icon: KeyRound,
    nameCs: 'Dlouhožijící credentials', nameEn: 'Long-lived Credentials',
    descCs: 'Statické ExternalSecrets s rotačním deadlinem', descEn: 'Static ExternalSecrets carrying a rotation deadline' },
  { id: 'fuzz', icon: Bug,
    nameCs: 'DAST pokrytí', nameEn: 'DAST Coverage',
    descCs: 'Schemathesis nightly — skutečně profuzzované služby, ne job list', descEn: 'Schemathesis nightly — services actually fuzzed, not the job list' },
  { id: 'threatmodels', icon: FileClock,
    nameCs: 'Čerstvost threat modelů', nameEn: 'Threat-model Freshness',
    descCs: 'Money-path pokrytí a stáří modelů — stale model je prose, ne kontrola', descEn: 'Money-path coverage and model age — a stale model is prose, not a control' },
  { id: 'mttr', icon: Timer,
    nameCs: 'CVE remediation', nameEn: 'CVE Remediation',
    descCs: 'SLO S1 proxy: otevřené kritické zranitelnosti a median čas opravy', descEn: 'SLO S1 proxy: open critical vulns and median time to fix' },
]

export default function SecurityExcellencePage() {
  const { t, language } = useLanguage()
  const [patches, setPatches] = useState<Record<string, Patch>>({})
  const [loading, setLoading] = useState(true)
  const [liveCheckedAt, setLiveCheckedAt] = useState<Date | null>(null)
  const [kpisGeneratedAt, setKpisGeneratedAt] = useState<string | null>(null)
  const [kpisFreshness, setKpisFreshness] = useState<'fresh' | 'stale' | 'unavailable'>('unavailable')
  const [kpisStaleCause, setKpisStaleCause] = useState<'data-age' | 'publisher' | null>(null)
  const requestGeneration = useRef(0)
  const loadInFlight = useRef<number | null>(null)

  const load = useCallback(async (background = false) => {
    if (loadInFlight.current !== null) return
    const request = ++requestGeneration.current
    loadInFlight.current = request
    const isCurrent = () => request === requestGeneration.current
    setLoading(true)
    if (!background) setPatches({})
    // All KPI-derived cards must describe one coherent CI snapshot. Sharing this promise also
    // collapses six identical BFF requests into one without serialising the wider fan-out.
    const kpisSnapshot = fetchKpis().then(evidence => {
      if (isCurrent()) {
        setKpisGeneratedAt(evidence.snapshot?.generatedAt ?? null)
        setKpisFreshness(evidence.freshness)
        setKpisStaleCause(evidence.staleCause ?? null)
      }
      return evidence
    })
    const withFreshKpis = async (select: (snapshot: KpisSnapshot) => Promise<Patch>): Promise<Patch> => {
      const evidence = await kpisSnapshot
      if (!evidence.snapshot) return unavailable('missing_kpi_snapshot')
      if (evidence.freshness === 'stale') return unavailable('stale_snapshot')
      return select(evidence.snapshot)
    }
    const fetchers: Record<string, () => Promise<Patch>> = {
      posture: fetchPosture, incidents: fetchIncidents, fraud: fetchFraud, aml: fetchAml,
      sanctions: fetchSanctions, approvals: fetchApprovals, audit: fetchAudit, identity: fetchIdentity,
      sbom: fetchSbom,
      segmentation: () => withFreshKpis(fetchSegmentation),
      freshness: () => withFreshKpis(fetchFreshness),
      credentials: () => withFreshKpis(fetchCredentials),
      fuzz: () => withFreshKpis(fetchFuzz),
      threatmodels: () => withFreshKpis(fetchThreatModels),
      mttr: () => withFreshKpis(fetchMttr),
    }
    try {
      // Fan-out paralelně; každá doména se doplní jakmile odpoví (progressive render).
      await Promise.all(Object.entries(fetchers).map(async ([id, fn]) => {
        const patch = await fn()
        if (isCurrent()) setPatches(prev => ({ ...prev, [id]: patch }))
      }))
      if (isCurrent()) setLiveCheckedAt(new Date())
    } finally {
      if (loadInFlight.current === request) loadInFlight.current = null
      if (isCurrent()) setLoading(false)
    }
  }, [])

  useEffect(() => {
    const refreshMs = 5 * 60 * 1000
    let disposed = false
    let timer: number | undefined
    const clearRefresh = () => {
      if (timer !== undefined) window.clearTimeout(timer)
      timer = undefined
    }
    const scheduleRefresh = () => {
      clearRefresh()
      if (disposed || document.visibilityState !== 'visible') return
      timer = window.setTimeout(() => { void load(true).finally(scheduleRefresh) }, refreshMs)
    }
    const onVisibilityChange = () => {
      if (document.visibilityState !== 'visible') {
        clearRefresh()
        return
      }
      void load(true).finally(scheduleRefresh)
    }
    document.addEventListener('visibilitychange', onVisibilityChange)
    if (document.visibilityState === 'visible') void load().finally(scheduleRefresh)
    return () => {
      disposed = true
      clearRefresh()
      document.removeEventListener('visibilitychange', onVisibilityChange)
      requestGeneration.current += 1
      loadInFlight.current = null
    }
  }, [load])

  const domains: Domain[] = DOMAIN_DEFS.map(d => ({ ...d, status: patches[d.id]?.status ?? 'loading', ...patches[d.id] }))

  // Skóre excelence: vážený průměr pouze z domén, které skutečně odpověděly.
  // Posture váží 2× (jediný fleet-wide signál), ostatní 1×.
  const { score, answered, total } = useMemo(() => {
    let wsum = 0, w = 0, answered = 0
    for (const d of domains) {
      if (d.score == null) continue
      const weight = d.id === 'posture' ? 2 : 1
      wsum += d.score * weight; w += weight; answered++
    }
    return { score: w ? Math.round(wsum / w) : null, answered, total: domains.length }
  }, [domains])

  const grade = score != null ? gradeFor(score) : null
  const dateLocale = language === 'cs' ? 'cs-CZ' : 'en-GB'

  const reasonLabel = (reason?: string) => {
    switch (reason) {
      case 'not_deployed': return t('Nenasazeno v tomto prostředí', 'Not deployed in this environment')
      case 'unauthorized': return t('Role bez oprávnění', 'Role lacks permission')
      case 'not_found': return t('Datový endpoint nenalezen', 'Data endpoint not found')
      case 'scaled_to_zero': return t('Nasazená služba je uspána', 'Deployed service is scaled to zero')
      case 'discovery_unavailable': return t('Registr služeb neodpovídá', 'Service discovery unavailable')
      case 'missing_kpi_snapshot': return t('Chybí společný zdroj KPI', 'Shared KPI evidence unavailable')
      case 'dependabot_access_unavailable': return t('Sběr nemá přístup k alertům Dependabot', 'Collector cannot read Dependabot alerts')
      case 'collector_unavailable': return t('Sběr této metriky nedodal data', 'Collector supplied no evidence')
      case 'no_audit_checkpoint': return t('Auditní služba zatím nemá kontrolní bod', 'Audit service has no checkpoint yet')
      case 'stale_audit_checkpoint': return t('Poslední kontrolní bod je starší než dvě hodiny', 'Latest checkpoint is older than two hours')
      case 'unreachable':  return t('Služba neodpovídá', 'Service unreachable')
      case 'invalid_evidence': return t('Neplatná evidence — skóre zadrženo', 'Invalid evidence — score withheld')
      case 'stale_snapshot': return t('Bezpečnostní KPI snímek je zastaralý', 'Security KPI snapshot is stale')
      case 'unknown_freshness': return t('Čas reportu není známý', 'Report age is unknown')
      case 'no_observations': return t('Sken neobsahuje dosažitelné služby', 'No services had observations in the scan')
      default:             return t('Nedostupné', 'Unavailable')
    }
  }
  const statusLabel = (s: DomainStatus) => ({
    ok: t('V pořádku', 'Healthy'), degraded: t('Degradováno', 'Degraded'),
    critical: t('Kritické', 'Critical'), unavailable: t('Nedostupné', 'Unavailable'),
    loading: t('Načítám…', 'Loading…'),
  }[s])

  return (
    <AuthGuard permission="security:view">
      <div style={{ padding: '28px 32px', maxWidth: 1400 }}>
        <PageHeader
          icon={<Scale size={20} aria-hidden="true" />}
          title={t('Security Excellence', 'Security Excellence')}
          subtitle={t(
            'Jediný souhrnný pohled na bezpečnost celého ekosystému — posture, incidenty, fraud, AML, sankce, schvalování, audit a identita',
            'A single consolidated view of ecosystem-wide security — posture, incidents, fraud, AML, sanctions, approvals, audit and identity',
          )}
          actions={
            <button type="button" onClick={() => void load()} disabled={loading} aria-busy={loading}
              aria-label={t('Obnovit Security Excellence', 'Refresh Security Excellence')}
              className="btn btn-secondary btn-sm">
              <RefreshCw aria-hidden="true" size={13} /> {t('Obnovit', 'Refresh')}
            </button>
          }
        />

        {/* ── Hero: skóre excelence ─────────────────────────────────────── */}
        <section aria-label={t('Skóre Security Excellence', 'Security Excellence score')}
          style={{ display: 'flex', gap: 24, alignItems: 'center', margin: '20px 0 28px', padding: '24px 28px', border: '1px solid var(--border)', borderRadius: 12, background: 'var(--surface-2)' }}>
          <div style={{ textAlign: 'center', minWidth: 120 }}>
            <div style={{ fontSize: 52, fontWeight: 700, lineHeight: 1, color: grade ? gradeTone(grade).text : 'var(--text-tertiary)' }}
              aria-live="polite">
              {score != null ? score : '—'}
            </div>
            <div style={{ fontSize: 13, color: 'var(--text-tertiary)' }}>/ 100</div>
            {grade && <div style={{ marginTop: 6, display: 'inline-block', padding: '2px 12px', borderRadius: 999, fontWeight: 700, color: gradeTone(grade).text, background: gradeTone(grade).bg, border: `1px solid ${gradeTone(grade).border}` }}>{grade}</div>}
          </div>
          <div style={{ flex: 1 }}>
            <strong>{answered < total
              ? t('Dílčí skóre bezpečnosti', 'Partial security score')
              : t('Skóre bezpečnosti platformy', 'Platform security score')}</strong>
            <p style={{ margin: '6px 0 0', color: 'var(--text-secondary)', fontSize: 14 }}>
              {t(
                `Vážený průměr z ${answered} z celkem ${total} disciplín s aktuální evidencí.`,
                `Weighted average using current evidence from ${answered} of ${total} disciplines.`,
              )}
            </p>
            {liveCheckedAt && (
              <p style={{ margin: '6px 0 0', fontSize: 12, color: 'var(--text-tertiary)' }}>
                {t('Kontrola živých zdrojů dokončena', 'Live-source check completed')}: {liveCheckedAt.toLocaleTimeString(dateLocale)}
              </p>
            )}
            <p role={kpisFreshness === 'stale' ? 'alert' : 'status'} aria-live="polite"
              style={{ margin: '6px 0 0', fontSize: 12, color: kpisFreshness === 'stale' ? 'var(--warning-text)' : 'var(--text-tertiary)' }}>
              {kpisFreshness === 'unavailable'
                ? t('Bezpečnostní KPI snímek není dostupný', 'Security KPI snapshot unavailable')
                : `${t('Bezpečnostní KPI snímek vytvořen', 'Security KPI snapshot generated')}: ${new Date(kpisGeneratedAt!).toLocaleString(dateLocale)}`}
              {kpisFreshness === 'stale' && ` · ${kpisStaleCause === 'publisher'
                ? t('zastaralý (stav publikace)', 'stale (publisher heartbeat)')
                : t('zastaralý (limit stáří dat 8 dní)', 'stale (8-day data-age limit)')}`}
            </p>
          </div>
        </section>

        {/* ── Doménové pilíře ───────────────────────────────────────────── */}
        <section aria-label={t('Doménové pilíře bezpečnosti', 'Security domain pillars')}
          style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(300px, 1fr))', gap: 16 }}>
          {domains.map(d => {
            const tone = STATUS_TONE[d.status]
            const Icon = d.icon
            const card = (
              <article style={{ border: '1px solid var(--border)', borderRadius: 12, padding: '18px 20px', height: '100%', display: 'flex', flexDirection: 'column', gap: 10, background: 'var(--surface-1)' }}>
                <header style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                  <Icon size={18} aria-hidden="true" />
                  <strong style={{ flex: 1 }}>{language === 'cs' ? d.nameCs : d.nameEn}</strong>
                  <span style={{ fontSize: 12, fontWeight: 600, padding: '2px 10px', borderRadius: 999, color: tone.color, background: tone.bg, border: `1px solid ${tone.border}` }}>
                    {statusLabel(d.status)}
                  </span>
                </header>
                <p style={{ margin: 0, fontSize: 13, color: 'var(--text-tertiary)' }}>
                  {language === 'cs' ? d.descCs : d.descEn}
                </p>
                <div style={{ marginTop: 'auto', display: 'flex', alignItems: 'center', gap: 10 }}>
                  {d.status === 'unavailable' ? (
                    <span style={{ fontSize: 13, color: tone.color }}>{reasonLabel(d.unavailableReason)}</span>
                  ) : d.status === 'loading' ? (
                    <span style={{ fontSize: 13, color: tone.color }} role="status">{t('Načítám…', 'Loading…')}</span>
                  ) : (
                    <>
                      <span style={{ fontSize: 22, fontWeight: 700, color: gradeTone(gradeFor(d.score ?? 0)).text }}>{d.score}</span>
                      <span style={{ fontSize: 13, color: 'var(--text-secondary)', flex: 1 }}>
                        {language === 'cs' ? d.metricCs : d.metricEn}
                      </span>
                    </>
                  )}
                  {d.href && <ArrowRight size={14} aria-hidden="true" style={{ marginLeft: 'auto', color: 'var(--text-tertiary)' }} />}
                </div>
              </article>
            )
            return d.href ? (
              <Link key={d.id} href={d.href} style={{ textDecoration: 'none', color: 'inherit' }}
                aria-label={`${language === 'cs' ? d.nameCs : d.nameEn} — ${statusLabel(d.status)}`}>
                {card}
              </Link>
            ) : <div key={d.id}>{card}</div>
          })}
        </section>

        <p style={{ marginTop: 20, fontSize: 12, color: 'var(--text-tertiary)' }}>
          {t(
            'Hub agreguje read-only signály nad specializovanými obrazovkami — žádná z nich není nahrazena; Zdroje: /api/security, /api/security/incidents, fraud-service, aml-service, /api/sanctions/approvals, /api/approvals/pending, audit-service, pid-service, /api/sbom/drift, /api/security/kpis.',
            'The hub aggregates read-only signals over the specialised screens — none of them is replaced; Sources: /api/security, /api/security/incidents, fraud-service, aml-service, /api/sanctions/approvals, /api/approvals/pending, audit-service, pid-service, /api/sbom/drift, /api/security/kpis.',
          )}
        </p>
      </div>
    </AuthGuard>
  )
}
