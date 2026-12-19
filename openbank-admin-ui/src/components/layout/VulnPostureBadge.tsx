// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408 D3: open critical / high / medium vulnerabilities running in the cluster, in the
// top bar. Three states, and only `ok` shows numbers: a stale or missing scan inventory says
// so in words. Rendering 0 for "we do not know" is the defect this badge exists to avoid.

import Link from 'next/link'
import { useEffect, useState } from 'react'
import { ShieldAlert, ShieldCheck, ShieldQuestion } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { PostureSummary } from '@/lib/security/vulnPosture'
import { VulnZoneBar, zoneBarView } from '@/components/security/VulnZones'
import type { ZoneSummary } from '@/lib/security/vulnZones'
import styles from '@/components/security/VulnZones.module.css'

const REFRESH_MS = 5 * 60 * 1000

export type BadgeView =
  | { kind: 'loading' }
  | { kind: 'unknown'; reason: string }
  | { kind: 'stale'; observedAt: string | null; reason: string }
  | (Counted & { kind: 'ok' })
  | (Counted & { kind: 'partial' })

type Counted = {
  critical: number; high: number; medium: number; unrated: number; kev: number | null; observedAt: string | null
  coverage: { running: number; scanned: number } | null
  /** Per-zone split; null = zones unknown, so only the estate totals are shown. */
  zones?: ZoneSummary | null
}

/** Pure mapping from the BFF payload to what the badge may show. Anything unexpected is unknown. */
export function badgeView(payload: unknown): BadgeView {
  const p = payload as Partial<PostureSummary> | null
  if (!p || typeof p !== 'object') return { kind: 'unknown', reason: 'no-response' }
  if (p.state === 'stale') return { kind: 'stale', observedAt: p.observedAt ?? null, reason: p.reason ?? 'stale' }
  if (p.state !== 'ok' && p.state !== 'partial') return { kind: 'unknown', reason: p.reason ?? 'unknown' }
  const cov = p.coverage
  if (p.state === 'partial' && !(cov && cov.scanned < cov.running)) return { kind: 'unknown', reason: 'malformed-coverage' }
  const c = p.counts
  if (!c || ![c.critical, c.high, c.medium].every(n => Number.isInteger(n) && n >= 0)) {
    return { kind: 'unknown', reason: 'malformed-counts' }
  }
  if (!Number.isInteger(p.unrated) || p.unrated! < 0) return { kind: 'unknown', reason: 'malformed-counts' }
  const zones = zoneBarView((p as { zones?: unknown }).zones)
  return {
    ...(p.state === 'partial' ? { kind: 'partial' as const } : { kind: 'ok' as const }), critical: c.critical, high: c.high, medium: c.medium, unrated: p.unrated!,
    kev: p.kev?.state === 'ok' && typeof p.kev.count === 'number' ? p.kev.count : null,
    observedAt: p.observedAt ?? null, coverage: cov ?? null,
    ...(zones ? { zones } : {}),
  }
}

const chip = (bg: string, fg: string): React.CSSProperties => ({
  padding: '1px 6px', borderRadius: 8, background: bg, color: fg, fontWeight: 600,
})

export function VulnPostureBadge({ canOpenDetail }: { canOpenDetail: boolean }) {
  const { t } = useLanguage()
  const [view, setView] = useState<BadgeView>({ kind: 'loading' })

  useEffect(() => {
    let cancelled = false
    const load = async () => {
      try {
        const res = await fetch('/api/security/vulns/summary', { cache: 'no-store' })
        const next = res.ok ? badgeView(await res.json()) : { kind: 'unknown' as const, reason: `http-${res.status}` }
        if (!cancelled) setView(next)
      } catch {
        if (!cancelled) setView({ kind: 'unknown', reason: 'network' })
      }
    }
    void load()
    const timer = setInterval(load, REFRESH_MS)
    return () => { cancelled = true; clearInterval(timer) }
  }, [])

  if (view.kind === 'loading') return null

  // Where the zones do not fit, the totals take their place: a narrow screen never drops a number.
  const zoneSplit = (view.kind === 'ok' || view.kind === 'partial') && view.zones ? { summary: view.zones, observedAt: view.observedAt } : null

  const base: React.CSSProperties = {
    display: 'inline-flex', alignItems: 'center', gap: 4, marginRight: 6,
    fontFamily: 'JetBrains Mono, ui-monospace, monospace', fontSize: 10,
    padding: '2px 6px', borderRadius: 10, border: '1px solid var(--border)',
    background: 'var(--surface-3)', color: 'var(--text-secondary)', textDecoration: 'none',
  }

  let body: React.ReactNode
  let title: string
  if (view.kind === 'ok' || view.kind === 'partial') {
    // partial: counts are a lower bound, so every number carries a ≥ and the tooltip says why.
    const ge = view.kind === 'partial' ? '≥' : ''
    const worst = view.critical > 0 ? 'var(--danger, #dc2626)' : view.high > 0 ? 'var(--warning, #d97706)' : view.unrated > 0 ? 'var(--text-secondary)' : 'var(--success, #16a34a)'
    const Icon = view.critical + view.high > 0 ? ShieldAlert : view.unrated > 0 ? ShieldQuestion : ShieldCheck
    body = <>
      <Icon size={12} color={worst} aria-hidden="true" />
      <span style={chip('rgba(220,38,38,.12)', 'var(--danger, #dc2626)')}>C {ge}{view.critical}</span>
      <span style={chip('rgba(217,119,6,.12)', 'var(--warning, #d97706)')}>H {ge}{view.high}</span>
      <span style={chip('rgba(100,116,139,.12)', 'var(--text-secondary)')}>M {ge}{view.medium}</span>
      {view.kev !== null && view.kev > 0 && <span style={chip('transparent', 'var(--text-primary)')}>KEV {ge}{view.kev}</span>}
      {view.unrated > 0 && <span style={chip('transparent', 'var(--text-secondary)')}>? {ge}{view.unrated}</span>}
    </>
    title = t(
      `Zranitelnosti v běžících image: ${ge}${view.critical} kritických, ${ge}${view.high} vysokých, ${ge}${view.medium} středních`
        + (view.kev === null ? '; katalog KEV nedostupný' : `; KEV ${ge}${view.kev}: opravit přednostně`),
      `Vulnerabilities in running images: ${ge}${view.critical} critical, ${ge}${view.high} high, ${ge}${view.medium} medium`
        + (view.kev === null ? '; KEV catalogue unavailable' : `; KEV ${ge}${view.kev}: fix first`),
    ) + (view.unrated > 0 ? `\n${t('Bez závažnosti', 'Unrated')}: ${ge}${view.unrated}` : '')
      + (view.observedAt ? `\n${t('Sken', 'Scan')}: ${view.observedAt}` : '')
      + (view.kind === 'partial' && view.coverage
        ? `\n${t('Neúplné pokrytí', 'Incomplete coverage')}: ${view.coverage.scanned}/${view.coverage.running} ${t('kontejnerů naskenováno, počty jsou spodní mez', 'containers scanned, counts are a lower bound')}`
        : '')
  } else if (view.kind === 'stale') {
    body = <><ShieldQuestion size={12} aria-hidden="true" />{t('CVE data zastaralá', 'CVE data stale')}</>
    title = t('Inventář zranitelností není čerstvý', 'Vulnerability inventory is not fresh')
      + ` (${view.reason})` + (view.observedAt ? `\n${t('Poslední sken', 'Last scan')}: ${view.observedAt}` : '')
  } else {
    body = <><ShieldQuestion size={12} aria-hidden="true" />{t('CVE neznámé', 'CVEs unknown')}</>
    title = t('Stav zranitelností není k dispozici', 'Vulnerability posture unavailable') + ` (${view.reason})`
  }

  // No aria-label: the visible text is the accessible name (WCAG 2.5.3 label-in-name), and
  // `title` supplies the full sentence as the accessible description.
  const common = { 'data-testid': 'vuln-posture-badge', 'data-state': view.kind, title, style: base }
  const totals = canOpenDetail
    ? <Link href="/security/vulnerabilities" {...common}>{body}</Link>
    : <span role="status" {...common}>{body}</span>
  return zoneSplit
    ? <><span className={styles.wide}><VulnZoneBar {...zoneSplit} canOpenDetail={canOpenDetail} /></span><span className={styles.narrow}>{totals}</span></>
    : totals
}
