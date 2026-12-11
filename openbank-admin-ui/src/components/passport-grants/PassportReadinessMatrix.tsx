// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
'use client'

import { useEffect, useMemo, useState } from 'react'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { ShortId, StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { CatalogV2Error } from '@/lib/product-catalog-v2'
import {
  PASSPORT_READINESS_MAX_GRANTS, PASSPORT_READINESS_MAX_PAGES, PASSPORT_READINESS_PAGE_LIMIT, buildReadinessMatrix, cellKey, listAllPassportGrants, type PassportGrant, type ReadinessState,
} from '@/lib/passport-grants'

const TONE: Record<ReadinessState, 'success' | 'info' | 'warning' | 'neutral' | 'danger'> = {
  ACTIVE: 'success', READY: 'info', DRAFT: 'warning', RETIRED: 'neutral', NOT_ENABLED: 'neutral',
}

/** U3 slice A: host country × mode × offering over today's grants, read from the list endpoint only. */
export function PassportReadinessMatrix({ now }: { now?: Date }) {
  const { t, language } = useLanguage()
  const [grants, setGrants] = useState<PassportGrant[] | null>(null)
  const [truncated, setTruncated] = useState(false)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)

  useEffect(() => {
    let live = true
    listAllPassportGrants()
      .then(result => { if (live) { setGrants(result.items); setTruncated(result.truncated) } })
      .catch(error => { if (live) setUnavailable({ kind: error instanceof CatalogV2Error ? error.kind : 'unreachable' }) })
    return () => { live = false }
  }, [])

  const matrix = useMemo(() => grants ? buildReadinessMatrix(grants, now ?? new Date()) : null, [grants, now])

  if (unavailable) {
    return <DataUnavailable kind={unavailable.kind} service="product-catalog" feature={t('matice připravenosti', 'readiness matrix')} lang={language} dense />
  }
  if (!matrix) return null
  if (matrix.offerings.length === 0) {
    return <DataUnavailable kind="no_data" service="product-catalog" feature={t('matice připravenosti', 'readiness matrix')} lang={language} dense />
  }
  return (
    <section aria-label={t('Matice připravenosti trhů', 'Market readiness matrix')} style={{ display: 'grid', gap: 8 }}>
      <p role="note" style={{ margin: 0, fontSize: 12 }}>
        {t(
          'Řez A: jen dnešní granty. Schválený a platný grant je ACTIVE, protože ho přijetí akceptuje; aktivační podpis (D6) zatím není evidován, proto je označen jako omezený. Ujednání o distribuci, programy, revize a vrstvy zatím nejsou sledovány.',
          'Slice A: today’s grants only. An approved, effective grant is ACTIVE because admission accepts it; the activation sign-off (D6) is not tracked yet, so it is marked degraded. Distribution arrangements, programmes, reviews and layers are not tracked yet.',
        )}
      </p>
      {truncated && <p role="status" style={{ margin: 0, color: 'var(--warning)' }}>{t(
        `Zobrazeno jen prvních ${PASSPORT_READINESS_MAX_GRANTS} grantů: čtení se zastavilo na limitu ${PASSPORT_READINESS_MAX_PAGES} stránek po ${PASSPORT_READINESS_PAGE_LIMIT}. Matice může být neúplná.`,
        `Only the first ${PASSPORT_READINESS_MAX_GRANTS} grants are shown: reading stopped at the cap of ${PASSPORT_READINESS_MAX_PAGES} pages of ${PASSPORT_READINESS_PAGE_LIMIT}. The matrix may be incomplete.`,
      )}</p>}
      <div style={{ overflowX: 'auto' }}>
        <table className="table">
          <thead>
            <tr>
              <th>{t('Nabídka', 'Offering')}</th>
              {matrix.columns.map(column => <th key={`${column.hostCountry}|${column.mode}`}>{column.hostCountry} · {column.mode}</th>)}
            </tr>
          </thead>
          <tbody>
            {matrix.offerings.map(offeringId => (
              <tr key={offeringId}>
                <th scope="row"><ShortId value={offeringId} copyLabel={t('Kopírovat ID nabídky', 'Copy offering ID')} /></th>
                {matrix.columns.map(column => {
                  const cell = matrix.cells.get(cellKey(offeringId, column.hostCountry, column.mode))!
                  return (
                    <td key={column.hostCountry + column.mode} data-cell={cellKey(offeringId, column.hostCountry, column.mode)} title={cell.reasonCode ?? ''}>
                      <StatusBadge status={cell.state} tone={TONE[cell.state]} label={cell.state} />
                      {cell.degraded && <span style={{ fontSize: 11, marginLeft: 4 }}>{t('omezeno', 'degraded')}</span>}
                      {cell.reasonCode && <div style={{ fontSize: 11 }}><code>{cell.reasonCode}</code></div>}
                    </td>
                  )
                })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  )
}
