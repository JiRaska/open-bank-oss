// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

/**
 * Krypto inventář CNSA 2.0 mimo podpisy (#18710): výměna klíčů v TLS, šifrování v klidu, hashe.
 *
 * Vše je DEKLAROVÁNO (odvozeno z repozitáře), nic tu není změřeno živým handshakem. „Výchozí,
 * neznámé“ znamená, že o algoritmu nerozhoduje repozitář — nikdy to nevydáváme za vyhovující.
 */

import { useCallback, useEffect, useState } from 'react'
import { Lock } from 'lucide-react'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { CATEGORIES, STATUSES, type CnsaStatus, type CryptoCategory, type CryptoReport } from '@/lib/security/keys/crypto-types'

const TONE: Record<CnsaStatus, { color: string; bg: string; border: string }> = {
  compliant:         { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  'interim-ok':      { color: 'var(--info-text)',    bg: 'var(--info-bg)',    border: 'var(--info-border)' },
  gap:               { color: 'var(--danger-text)',  bg: 'var(--danger-bg)',  border: 'var(--danger-border)' },
  'unknown-default': { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
}

export function CryptoInventory() {
  const { language, t } = useLanguage()
  const [report, setReport] = useState<CryptoReport | null>(null)
  const [failed, setFailed] = useState(false)

  const load = useCallback(async () => {
    try {
      const res = await fetch('/api/security/keys/crypto', { cache: 'no-store' })
      if (!res.ok) throw new Error(String(res.status))
      setReport(await res.json() as CryptoReport)
      setFailed(false)
    } catch {
      setReport(null)
      setFailed(true)
    }
  }, [])
  useEffect(() => { void load() }, [load])

  const box = { border: '1px solid var(--border)', borderRadius: 12, padding: '18px 20px', background: 'var(--surface-1)' } as const
  const statusLabel = (s: CnsaStatus) => ({
    compliant: t('vyhovuje', 'compliant'),
    'interim-ok': t('přechodně OK', 'interim OK'),
    gap: t('mezera', 'gap'),
    'unknown-default': t('výchozí, neověřeno', 'default, not verified'),
  }[s])
  const catLabel = (c: CryptoCategory) => ({
    'key-exchange': t('Výměna klíčů / TLS', 'Key exchange / TLS'),
    'at-rest': t('Šifrování v klidu', 'Encryption at rest'),
    'integrity-hash': t('Hashe pro integritu (jen přehled)', 'Integrity hashes (listed only)'),
  }[c])
  const Badge = ({ s, n }: { s: CnsaStatus; n?: number }) => (
    <span data-testid={`cnsa-${s}`} style={{ fontSize: 12, fontWeight: 600, padding: '2px 10px', borderRadius: 999, whiteSpace: 'nowrap', color: TONE[s].color, background: TONE[s].bg, border: `1px solid ${TONE[s].border}` }}>
      {statusLabel(s)}{n != null ? ` ${n}` : ''}
    </span>
  )

  return (
    <section aria-label={t('Krypto inventář CNSA 2.0', 'CNSA 2.0 crypto inventory')} style={{ ...box, marginBottom: 20 }}>
      <h2 style={{ fontSize: 15, margin: '0 0 4px', display: 'flex', gap: 8, alignItems: 'center' }}>
        <Lock size={16} aria-hidden="true" />{t('Krypto inventář CNSA 2.0: TLS, data v klidu, hashe', 'CNSA 2.0 crypto inventory: TLS, data at rest, hashes')}
      </h2>
      <p style={{ margin: '0 0 14px', fontSize: 13, color: 'var(--text-secondary)' }}>
        {t(
          'Cíl: ML-KEM-1024 (hybridní X25519MLKEM768 přechodně), AES-256, SHA-384/512. Zdroj: deklarováno v repozitáři, ne změřeno. Každá mezera má vlastníka a datum přezkumu.',
          'Target: ML-KEM-1024 (hybrid X25519MLKEM768 as interim), AES-256, SHA-384/512. Source: declared in the repository, not measured. Every gap has an owner and a review date.',
        )}
      </p>

      {failed && <DataUnavailable kind="error" feature={t('Krypto inventář', 'Crypto inventory')} lang={language} dense />}
      {report && !report.inventoryAvailable && (
        <DataUnavailable kind="no_data" feature={t('Krypto inventář', 'Crypto inventory')} lang={language} dense />
      )}

      {report && report.inventoryAvailable && CATEGORIES.map((c) => {
        const groups = report.groups.filter((g) => g.category === c)
        if (groups.length === 0) return null
        const sum = report.summary[c]
        return (
          <div key={c} style={{ marginBottom: 14 }} data-testid={`crypto-${c}`}>
            <h3 style={{ fontSize: 14, margin: '0 0 6px', display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
              {catLabel(c)}
              {sum && STATUSES.filter((s) => sum[s]).map((s) => <Badge key={s} s={s} n={sum[s]} />)}
            </h3>
            <div style={{ overflowX: 'auto' }}>
              <table className="table" style={{ width: '100%', fontSize: 13 }}>
                <thead>
                  <tr>
                    <th>{t('Stav', 'Status')}</th><th>{t('Co', 'What')}</th><th>{t('Algoritmus', 'Algorithm')}</th>
                    <th>{t('Počet', 'Count')}</th><th>{t('Proč', 'Why')}</th><th>{t('Přijato jako známá mezera', 'Acknowledged gap')}</th>
                  </tr>
                </thead>
                <tbody>
                  {groups.map((g) => (
                    <tr key={`${g.kind}/${g.cnsaStatus}/${g.algorithm}`}>
                      <td><Badge s={g.cnsaStatus} /></td>
                      <td><code>{g.kind}</code></td>
                      <td>{g.algorithm}</td>
                      <td>{g.count}</td>
                      <td style={{ color: 'var(--text-secondary)' }}>{g.basis}</td>
                      <td>
                        {g.acknowledged
                          ? <>{g.acknowledged.reason} <span style={{ color: 'var(--text-tertiary)' }}>· {t('Vlastník', 'Owner')}: {g.acknowledged.owner} · {g.acknowledged.issue} · {t('přezkum', 'review')} {g.acknowledged.reviewAfter}</span></>
                          : g.unacknowledged ? <span style={{ color: 'var(--danger-text)', fontWeight: 600 }}>{t('NEPŘIJATO', 'UNACKNOWLEDGED')}</span> : '—'}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )
      })}
    </section>
  )
}
