// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408 D3: open critical / high / medium vulnerabilities running in the cluster, in the
// top bar. Three states, and only `ok` shows numbers: a stale or missing scan inventory says
// so in words. Rendering 0 for "we do not know" is the defect this badge exists to avoid.

import Link from 'next/link'
import { useEffect, useState } from 'react'
import { Globe, ShieldQuestion, AlertTriangle } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { PostureSummary } from '@/lib/security/vulnPosture'
import styles from './Header.module.css'
import { zoneBarView } from '@/components/security/VulnZones'
import type { ZoneSummary } from '@/lib/security/vulnZones'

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
  /** Per-zone split; null = zones unknown, public exposure unknown. */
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

  const publicZone = (view.kind === 'ok' || view.kind === 'partial')
    ? view.zones?.zones.find(z => z.id === 'internet') : undefined
  const incomplete = !!publicZone && (publicZone.fullScanComplete !== true || publicZone.scanned < publicZone.running
    || view.kind === 'partial' || !!(view.kind === 'ok' && view.zones?.unplaced?.running))

  const base: React.CSSProperties = {
    display: 'inline-flex', flexShrink: 0, whiteSpace: 'nowrap', alignItems: 'center', gap: 4, marginRight: 6,
    fontFamily: 'JetBrains Mono, ui-monospace, monospace', fontSize: 10,
    padding: '2px 6px', borderRadius: 10, border: '1px solid var(--border)',
    background: 'var(--surface-3)', color: 'var(--text-secondary)', textDecoration: 'none',
  }

  let body: React.ReactNode
  let title: string
  if (publicZone && publicZone.scanned > 0) {
    const ge = incomplete ? '≥' : ''
    const { critical, high, medium } = publicZone.counts
    body = <>
      <Globe size={12} aria-hidden="true" />
      {t('Veřejné', 'Public')}
      <span style={chip('rgba(220,38,38,.12)', 'var(--danger, #dc2626)')}>C {ge}{critical}</span>
      <span className={styles.publicVulnHigh} style={chip('rgba(217,119,6,.12)', 'var(--warning, #d97706)')}>H {ge}{high}</span>
      {publicZone.kev !== null && publicZone.kev > 0 && <span>KEV</span>}
      {(incomplete || publicZone.kev === null || publicZone.unrated > 0) && <AlertTriangle size={12} aria-hidden="true" />}
    </>
    title = t(
      `Veřejné: ${ge}${critical} kritických, ${ge}${high} vysokých, ${ge}${medium} středních; KEV ${publicZone.kev ?? '?'}; bez závažnosti ${publicZone.unrated}`,
      `Public: ${ge}${critical} critical, ${ge}${high} high, ${ge}${medium} medium; KEV ${publicZone.kev ?? '?'}; unrated ${publicZone.unrated}`,
    ) + (incomplete ? `\n${t('Neúplné pokrytí nebo nezařazené workloady', 'Incomplete coverage or unplaced workloads')}` : '')
      + (view.kind === 'ok' || view.kind === 'partial' ? `\n${t('Sken', 'Scan')}: ${view.observedAt ?? '?'}` : '')
  } else if (view.kind === 'stale') {
    body = <><ShieldQuestion size={12} aria-hidden="true" />{t('Veřejné: zastaralé', 'Public: stale')}</>
    title = t('Inventář zranitelností není čerstvý', 'Vulnerability inventory is not fresh')
      + ` (${view.reason})` + (view.observedAt ? `\n${t('Poslední sken', 'Last scan')}: ${view.observedAt}` : '')
  } else {
    body = <><ShieldQuestion size={12} aria-hidden="true" />{t('Veřejné: neznámé', 'Public: unknown')}</>
    title = t('Stav zranitelností není k dispozici', 'Vulnerability posture unavailable') + (view.kind === 'unknown' ? ` (${view.reason})` : '')
  }

  // No aria-label: the visible text is the accessible name (WCAG 2.5.3 label-in-name), and
  // `title` supplies the full sentence as the accessible description.
  const common = { className: styles.publicVulnBadge, 'data-testid': 'vuln-posture-badge', 'data-state': view.kind, title, style: base }
  return canOpenDetail
    ? <Link href="/security/vulnerabilities?zone=internet" {...common}>{body}</Link>
    : <span role="status" {...common}>{body}</span>
}
