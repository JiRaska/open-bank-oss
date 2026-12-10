// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

/**
 * Podpisové algoritmy a krypto-agilita (ADR-0391, #17863).
 *
 * Kde banka podepisuje / ověřuje tokeny RSA a kde EC — seskupeno podle expozice (nejdřív
 * externí). „Deklarováno“ = odvozeno z repozitáře, „změřeno“ = živý veřejný JWKS realmu.
 * Ty dva zdroje se nikdy nemíchají: deklarovaný stav se nikdy nevydává za změřený.
 */

import { useCallback, useEffect, useState } from 'react'
import { FileSignature } from 'lucide-react'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { COMPLIANT_FAMILIES, type Family } from '@/lib/security/keys/families'
import type { AlgorithmsReport, InventoryEntry, PqStatus } from '@/lib/security/keys/algorithms'

const FAMILY_TONE: Record<Family, { color: string; bg: string; border: string }> = {
  EC:       { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  RSA:      { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  EdDSA:    { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  'ML-DSA': { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  HMAC:     { color: 'var(--info-text)',    bg: 'var(--info-bg)',    border: 'var(--info-border)' },
  unpinned: { color: 'var(--danger-text)',  bg: 'var(--danger-bg)',  border: 'var(--danger-border)' },
  other:    { color: 'var(--text-secondary)', bg: 'var(--surface-3)', border: 'var(--border-strong)' },
}

const PQ_TONE: Record<PqStatus | 'none', { color: string; bg: string; border: string }> = {
  dual:                  { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  'pending-dual':        { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  'classical-exception': { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  'pending-issuer':      { color: 'var(--info-text)',    bg: 'var(--info-bg)',    border: 'var(--info-border)' },
  symmetric:             { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)' },
  none:                  { color: 'var(--danger-text)',  bg: 'var(--danger-bg)',  border: 'var(--danger-border)' },
}

export function SigningAlgorithms() {
  const { language, t } = useLanguage()
  const [report, setReport] = useState<AlgorithmsReport | null>(null)
  const [failed, setFailed] = useState(false)

  const load = useCallback(async () => {
    try {
      const res = await fetch('/api/security/keys/algorithms', { cache: 'no-store' })
      if (!res.ok) throw new Error(String(res.status))
      setReport(await res.json() as AlgorithmsReport)
      setFailed(false)
    } catch {
      setReport(null)
      setFailed(true)
    }
  }, [])
  useEffect(() => { void load() }, [load])

  const box = { border: '1px solid var(--border)', borderRadius: 12, padding: '18px 20px', background: 'var(--surface-1)' } as const
  const kind = (e: InventoryEntry) => ({
    'realm-default': t('Výchozí algoritmus realmu', 'Realm default algorithm'),
    'realm-signing-key': t('Podpisový klíč realmu', 'Realm signing key'),
    'realm-verification-key': t('Pasivní klíč realmu (jen ověřuje)', 'Passive realm key (verifies only)'),
    'client-unknown-alg': t('Neznámý algoritmický atribut klienta', 'Unknown client algorithm attribute'),
    unparseable: t('Nečitelný manifest s OIDC', 'Unreadable manifest with OIDC'),
    'idp-assertion-signing': t('Poskytovatel identity (podepisuje banka)', 'Identity provider (bank signs)'),
    'idp-assertion-verification': t('Poskytovatel identity (podepisuje externí strana)', 'Identity provider (external party signs)'),
    'idp-unknown-alg': t('Neznámý algoritmus poskytovatele identity', 'Unknown identity-provider algorithm'),
    'realm-webauthn': t('Passkey / WebAuthn (podepisuje autentizátor)', 'Passkey / WebAuthn (authenticator signs)'),
    'client-token-signing': t('Token pro klienta (podepisuje banka)', 'Token for a client (bank signs)'),
    'client-assertion': t('Ověření klienta (podepisuje klient)', 'Client authentication (client signs)'),
    'verifier-pin': t('Ověřovatel tokenů (služba)', 'Token verifier (service)'),
    'code-signer': t('Podepisování v kódu služby', 'Signer in service code'),
  }[e.kind])
  const Alg = ({ e }: { e: InventoryEntry }) => (
    <span style={{ fontSize: 12, fontWeight: 600, padding: '2px 10px', borderRadius: 999, whiteSpace: 'nowrap', color: FAMILY_TONE[e.family].color, background: FAMILY_TONE[e.family].bg, border: `1px solid ${FAMILY_TONE[e.family].border}` }}>
      {e.algorithm ?? t('nepřipnuto', 'not pinned')}{e.implicit && e.algorithm ? ` (${t('výchozí Keycloak', 'Keycloak default')})` : ''}
    </span>
  )

  const pqLabel = (st: PqStatus | null) => st == null ? t('NEZAŘAZENO', 'UNCLASSIFIED') : ({
    dual: t('duální (ML-DSA)', 'dual (ML-DSA)'),
    'pending-dual': t('čeká na duální podpis', 'pending dual'),
    'classical-exception': t('klasická výjimka', 'classical exception'),
    'pending-issuer': t('čeká na vydavatele', 'pending issuer'),
    symmetric: t('symetrické (HMAC)', 'symmetric (HMAC)'),
  }[st])
  const Pq = ({ e }: { e: InventoryEntry }) => {
    const tone = PQ_TONE[e.pqStatus ?? 'none']
    return (
      <span data-testid="pq-status" style={{ fontSize: 12, fontWeight: 600, padding: '2px 10px', borderRadius: 999, whiteSpace: 'nowrap', color: tone.color, background: tone.bg, border: `1px solid ${tone.border}` }}>
        {pqLabel(e.pqStatus)}
      </span>
    )
  }

  const groups: Array<{ exposure: 'external' | 'internal'; title: string }> = [
    { exposure: 'external', title: t('Externí (zákazníci a třetí strany)', 'External (customers and third parties)') },
    { exposure: 'internal', title: t('Interní (zaměstnanci a služby v clusteru)', 'Internal (staff and in-cluster services)') },
  ]
  const s = report?.summary

  return (
    <section aria-label={t('Podpisové algoritmy a krypto-agilita', 'Signing algorithms & crypto agility')} style={{ ...box, marginBottom: 20 }}>
      <h2 style={{ fontSize: 15, margin: '0 0 4px', display: 'flex', gap: 8, alignItems: 'center' }}>
        <FileSignature size={16} aria-hidden="true" />{t('Podpisové algoritmy a krypto-agilita', 'Signing algorithms & crypto agility')}
      </h2>
      <p style={{ margin: '0 0 14px', fontSize: 13, color: 'var(--text-secondary)' }}>
        {t(
          'Kde tokeny podepisujeme či ověřujeme RSA a kde eliptickými křivkami (EC). Každá výjimka pro RSA má důvod a vlastníka; CI selže na nové nehlášené i na zastaralé výjimce.',
          'Where tokens are signed or verified with RSA and where with elliptic curves (EC). Every RSA exception has a reason and an owner; CI fails on a new undeclared one and on a stale one.',
        )}
      </p>

      {failed && <DataUnavailable kind="error" feature={t('Podpisové algoritmy', 'Signing algorithms')} lang={language} dense />}

      {report && !report.inventoryAvailable && (
        <DataUnavailable kind="no_data" feature={t('Inventář algoritmů', 'Algorithm inventory')} lang={language} dense />
      )}

      {report && report.inventoryAvailable && s && (
        <>
          <p style={{ margin: '0 0 10px', fontSize: 15 }}>
            <strong>
              {t('Externí (deklarováno)', 'External (declared)')}: {s.externalEcPercent == null ? '—' : `${s.externalEcPercent} % EC`}
              {' · '}{t('Interní výjimky', 'Internal exceptions')}: {s.internalExceptions}
              {' · '}{t('Externí výjimky', 'External exceptions')}: {s.externalExceptions}
            </strong>
            <span data-testid="pq-summary">
              {' · '}{t('Post-kvantově', 'Post-quantum')}: {s.pqDual} {t('duálních', 'dual')}, {s.pqPendingDual} {t('čeká na duální', 'pending dual')}, {s.pqClassicalException} {t('klasických výjimek', 'classical exceptions')}, {s.pqPendingIssuer} {t('čeká na vydavatele', 'pending issuer')}, {s.pqSymmetric} {t('symetrických', 'symmetric')}
            </span>
            {s.pqUnclassified > 0 && (
              <span style={{ color: 'var(--danger-text)' }}>{' · '}{t(`${s.pqUnclassified} řádků bez stavu`, `${s.pqUnclassified} rows without a status`)}</span>
            )}
            {s.unpinnedVerifiers > 0 && (
              <span style={{ color: 'var(--danger-text)' }}>
                {' · '}{t(`${s.unpinnedVerifiers} ověřovatelů bez připnutého algoritmu`, `${s.unpinnedVerifiers} verifiers without a pinned algorithm`)}
              </span>
            )}
          </p>
          <p style={{ margin: '0 0 14px', fontSize: 12, color: 'var(--text-tertiary)' }}>
            {t('Externí podíl EC počítá jen to, co podepisuje banka (výchozí algoritmy, klíče realmu, tokeny pro klienty). Zdroj: deklarováno v repozitáři.', 'The external EC share counts only what the bank signs (realm defaults, realm keys, tokens for clients). Source: declared in the repository.')}
          </p>

          {/* ── Změřeno: živý JWKS ─────────────────────────────────────── */}
          <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', marginBottom: 14 }}>
            {report.jwks.map((j) => (
              <div key={j.realm} style={{ ...box, padding: '10px 14px', background: 'var(--surface-2)' }}>
                <strong style={{ fontSize: 13 }}>{j.realm}</strong>{' '}
                <span style={{ fontSize: 12, color: 'var(--text-tertiary)' }}>{t('JWKS — změřeno', 'JWKS — measured')}</span>
                <div style={{ fontSize: 13, marginTop: 4 }}>
                  {j.status === 'unknown'
                    ? <span style={{ color: 'var(--warning-text)' }}>{t('NEODPOVÍDÁ — stav neznámý', 'NOT REACHABLE — state unknown')}</span>
                    : (j.algorithms.length ? j.algorithms.join(', ') : t('žádný podpisový klíč', 'no signing key'))}
                </div>
                {j.status === 'mismatch' && (
                  <div style={{ fontSize: 12, marginTop: 4, color: 'var(--danger-text)', fontWeight: 600 }}>
                    {t('NESOULAD', 'MISMATCH')}: {t('deklarováno', 'declared')} {j.declared.join(', ') || '—'}
                  </div>
                )}
                {j.status === 'match' && (
                  <div style={{ fontSize: 12, marginTop: 4, color: 'var(--success-text)' }}>{t('shoda s deklarací', 'matches declared')}</div>
                )}
              </div>
            ))}
          </div>

          {/* ── Deklarováno: inventář podle expozice ───────────────────── */}
          {groups.map((g) => {
            const rows = report.entries.filter((e) => e.exposure === g.exposure && e.kind !== 'code-signer')
            if (rows.length === 0) return null
            return (
              <div key={g.exposure} style={{ marginBottom: 14 }}>
                <h3 style={{ fontSize: 14, margin: '0 0 6px' }}>{g.title} <span style={{ color: 'var(--text-tertiary)' }}>({rows.length})</span></h3>
                <div style={{ overflowX: 'auto' }}>
                  <table className="table" style={{ width: '100%', fontSize: 13 }}>
                    <thead>
                      <tr>
                        <th>{t('Kde', 'Where')}</th><th>{t('Co', 'What')}</th><th>{t('Algoritmus', 'Algorithm')}</th>
                        <th>{t('Zdroj', 'Source')}</th><th>{t('Post-kvantový stav', 'Post-quantum status')}</th><th>{t('Výjimka', 'Exception')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {rows.map((e) => (
                        <tr key={e.id}>
                          <td>{e.realm ? <><strong>{e.realm}</strong> · </> : null}<code>{e.subject}</code></td>
                          <td>{kind(e)}</td>
                          <td><Alg e={e} /></td>
                          <td title={e.file}>{t('deklarováno (repo)', 'declared (repo)')}</td>
                          <td><Pq e={e} /></td>
                          <td>
                            {e.exception
                              ? <>{e.exception.reason} <span style={{ color: 'var(--text-tertiary)' }}>· {t('Vlastník', 'Owner')}: {e.exception.owner} · {e.exception.issue}</span></>
                                : !COMPLIANT_FAMILIES.has(e.family) ? <span style={{ color: 'var(--danger-text)' }}>{t('NEHLÁŠENO', 'UNDECLARED')}</span> : '—'}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )
          })}

          {/* ── Podepisování v kódu (ADR-0403) ─────────────────────────── */}
          {(() => {
            const code = report.entries.filter((e) => e.kind === 'code-signer')
            if (code.length === 0) return null
            return (
              <div style={{ marginBottom: 14 }} data-testid="code-signers">
                <h3 style={{ fontSize: 14, margin: '0 0 6px' }}>
                  {t('Podepisování v kódu služeb', 'Signers in service code')} <span style={{ color: 'var(--text-tertiary)' }}>({code.length})</span>
                </h3>
                <p style={{ margin: '0 0 6px', fontSize: 12, color: 'var(--text-tertiary)' }}>
                  {t('Každá klasická výjimka uvádí protistranu, která algoritmus určuje, a datum přezkumu; po jeho uplynutí CI selže.', 'Every classical exception names the counterparty that fixes the algorithm and a review date; CI fails once it passes.')}
                </p>
                <div style={{ overflowX: 'auto' }}>
                  <table className="table" style={{ width: '100%', fontSize: 13 }}>
                    <thead>
                      <tr>
                        <th>{t('Kde', 'Where')}</th><th>{t('Algoritmus', 'Algorithm')}</th><th>{t('Post-kvantový stav', 'Post-quantum status')}</th>
                        <th>{t('Protistrana / důvod', 'Counterparty / reason')}</th><th>{t('Přezkum do', 'Review by')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {code.map((e) => (
                        <tr key={e.id}>
                          <td title={e.file}><code>{e.subject}</code></td>
                          <td><Alg e={e} /></td>
                          <td><Pq e={e} /></td>
                          <td>{e.pq?.counterparty ?? '—'}{e.pq?.reason ? <span style={{ color: 'var(--text-tertiary)' }}> · {e.pq.reason}</span> : null}</td>
                          <td>{e.pq?.reviewDate ?? '—'}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )
          })()}
        </>
      )}
    </section>
  )
}
