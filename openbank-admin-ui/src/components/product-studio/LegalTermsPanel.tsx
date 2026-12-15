// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useState } from 'react'
import { catalogV2Operation } from '@/lib/product-catalog-v2'
import type { CatalogOperationResponse } from '@/lib/generated/product-catalog-v2'

type LegalTerms = CatalogOperationResponse<'getOfferingLegalTermsV2'>

/**
 * ADR-0405: the statutory terms a legally bound offering obeys, read-only and owned by the
 * jurisdiction pack. Product studio edits currency, fees, features and market; it never edits
 * these, and a fee the pack forbids is refused by the catalog at write and at publish.
 */
export function LegalTermsPanel({ offeringId, t }: { offeringId: string; t: (cs: string, en: string) => string }) {
  const [state, setState] = useState<{ id: string; terms?: LegalTerms; error?: string }>({ id: '' })
  useEffect(() => {
    if (!offeringId) return
    let active = true
    void catalogV2Operation('getOfferingLegalTermsV2', { pathParameters: { id: offeringId } })
      .then(terms => { if (active) setState({ id: offeringId, terms }) })
      .catch(error => { if (active) setState({ id: offeringId, error: error instanceof Error ? error.message : String(error) }) })
    return () => { active = false }
  }, [offeringId])
  if (!offeringId || state.id !== offeringId) return null
  if (state.error) {
    return <div role="alert" data-testid="legal-terms-error">{t('Zákonné podmínky nelze načíst: ', 'Statutory terms could not be loaded: ')}{state.error}</div>
  }
  const terms = state.terms
  if (!terms?.bound) return null
  return (
    <section aria-label={t('Zákonné podmínky (jen pro čtení)', 'Statutory terms (read-only)')} data-testid="legal-terms">
      <h3 style={{ fontSize: 13, margin: '10px 0 4px' }}>{t('Zákonné podmínky (jen pro čtení)', 'Statutory terms (read-only)')}</h3>
      <p style={{ color: 'var(--text-secondary)', fontSize: 11, margin: 0 }}>
        {t('Vlastní je jurisdikční balíček, ne katalog. Katalog odmítne poplatek, který balíček zakazuje.',
          'Owned by the jurisdiction pack, not the catalog. The catalog refuses a fee the pack forbids.')}
      </p>
      {terms.priceRules.map(rule => <p key={rule.requirement} style={{ fontSize: 11, margin: '4px 0' }}>
        <strong>{rule.requirement}</strong>: {t('zakázané nenulové role', 'forbidden non-zero roles')} {rule.forbidNonZeroRoles.join(', ')}
        {rule.exemptCadences.length > 0 && <> · {t('výjimka', 'exempt')} {rule.exemptCadences.join(', ')}</>}
      </p>)}
      {terms.jurisdictions.map(jurisdiction => <div key={jurisdiction.country} data-testid={`legal-terms-${jurisdiction.country}`}>
        <div style={{ fontSize: 12, marginTop: 6 }}>
          <strong>{jurisdiction.country}</strong>{' '}
          {jurisdiction.packPresent
            ? <span>{t('balíček revize', 'pack revision')} {jurisdiction.packRevision} · {jurisdiction.packState} · <code title={jurisdiction.packSha256 ?? ''}>{(jurisdiction.packSha256 ?? '').slice(0, 12)}</code></span>
            : <span style={{ color: 'var(--danger)' }}>{t('bez balíčku – trh nelze nabízet', 'no pack: this market cannot be offered')}</span>}
        </div>
        <table style={{ fontSize: 11, width: '100%' }}>
          <thead><tr><th scope="col">{t('Požadavek', 'Requirement')}</th><th scope="col">{t('Ustanovení', 'Provision')}</th><th scope="col">{t('Lhůta', 'Deadline')}</th></tr></thead>
          <tbody>{jurisdiction.requirements.map(row => <tr key={row.id} data-requirement={row.id}>
            <td title={row.id}>{row.expected}</td><td>{row.provision ?? '—'}</td>
            <td>{row.deadline ? `${String(row.deadline.rule)} ${String(row.deadline.amount)}` : '—'}</td>
          </tr>)}</tbody>
        </table>
        {jurisdiction.parameters.length > 0 && <ul style={{ fontSize: 11, margin: '4px 0', paddingLeft: 16 }}>
          {jurisdiction.parameters.map(parameter => <li key={String(parameter.id)}>{String(parameter.id)} ({String(parameter.unit)})</li>)}
        </ul>}
      </div>)}
    </section>
  )
}
