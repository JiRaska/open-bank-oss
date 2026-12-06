// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
'use client'

// "Ask the guide" panel on /docs/markets (#16327 slice U7a). Renders only what /api/markets/ask
// returns: cited passages verbatim, a "not in the guide" notice, or a refusal pointing at the
// human UI. Every answer is marked AI-selected (ADR-0380 D6: AI may explain, never decide).

import { useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { Citation } from '@/lib/docs/marketsAsk'

type Result =
  | { kind: 'answer'; citations: Citation[]; model: string | null }
  | { kind: 'none' }
  | { kind: 'refused'; reason: 'write_intent' | 'live_status' }
  | { kind: 'error'; error: string }

export function MarketsAsk() {
  const { t } = useLanguage()
  const [question, setQuestion] = useState('')
  const [busy, setBusy] = useState(false)
  const [result, setResult] = useState<Result | null>(null)

  const submit = async () => {
    setBusy(true)
    setResult(null)
    try {
      const response = await fetch('/api/markets/ask', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ question }), cache: 'no-store',
      })
      const body = await response.json() as { citations?: Citation[]; model?: string | null; notInGrounding?: boolean; refused?: 'write_intent' | 'live_status'; error?: string }
      if (response.ok && body.refused) setResult({ kind: 'refused', reason: body.refused })
      else if (response.ok && body.notInGrounding) setResult({ kind: 'none' })
      else if (response.ok && body.citations) setResult({ kind: 'answer', citations: body.citations, model: body.model ?? null })
      else setResult({ kind: 'error', error: body.error ?? 'error' })
    } catch {
      setResult({ kind: 'error', error: 'agent_unreachable' })
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="card" style={{ padding: 14, display: 'grid', gap: 8, marginBottom: 20 }} aria-label={t('Zeptej se průvodce', 'Ask the guide')} data-testid="markets-ask">
      <h2 style={{ fontSize: 15, margin: 0 }}>{t('Zeptej se průvodce', 'Ask the guide')}</h2>
      <p style={{ fontSize: 12, color: 'var(--text-secondary)', margin: 0 }}>
        {t(
          'AI jen vybere pasáže z ADR a z faktů této stránky a ukáže je doslova se zdrojem. Nic sama netvrdí, nic neschvaluje ani neaktivuje a neví, zda je konkrétní trh nebo grant živý.',
          'The AI only picks passages from the ADRs and this page’s facts and shows them verbatim with their source. It claims nothing itself, approves or activates nothing, and does not know whether a specific market or grant is live.',
        )}
      </p>
      <label style={{ fontSize: 12, display: 'grid', gap: 4 }}>
        {t('Otázka', 'Question')}
        <textarea className="input" rows={2} maxLength={1000} value={question} onChange={e => setQuestion(e.target.value)} />
      </label>
      <div>
        <button type="button" className="btn btn-secondary" disabled={busy || !question.trim()} onClick={() => void submit()}>
          {busy ? t('Hledám…', 'Searching…') : t('Zeptat se', 'Ask')}
        </button>
      </div>

      {result?.kind === 'answer' ? (
        <div role="status" style={{ display: 'grid', gap: 8 }}>
          <span className="badge badge-info" data-testid="ai-generated-label" style={{ justifySelf: 'start' }}>
            {t('Vybráno AI — ověřte ve zdroji', 'AI-selected — verify against the source')}{result.model ? ` · ${result.model}` : ''}
          </span>
          {result.citations.map(c => (
            <figure key={c.ref} style={{ margin: 0, fontSize: 12 }} data-testid="markets-citation">
              <figcaption style={{ fontWeight: 600 }}>
                {c.source}{c.proposed ? ` (${t('navrženo, nepřijato', 'proposed, not accepted')})` : ''} <code>{c.ref}</code>
              </figcaption>
              <blockquote style={{ margin: '4px 0 0', paddingLeft: 10, borderLeft: '2px solid var(--border)', whiteSpace: 'pre-wrap', color: 'var(--text-secondary)' }}>{c.text}</blockquote>
            </figure>
          ))}
        </div>
      ) : null}
      {result?.kind === 'none' ? (
        <p role="status" style={{ fontSize: 12, margin: 0 }} data-testid="markets-not-in-grounding">
          {t('Průvodce ani citovaná ADR odpověď neobsahují. AI neodpovídá z obecných znalostí.', 'The guide and its cited ADRs do not contain the answer. The AI does not answer from general knowledge.')}
        </p>
      ) : null}
      {result?.kind === 'refused' ? (
        <p role="status" style={{ fontSize: 12, color: 'var(--warning-text)', margin: 0 }} data-testid="markets-refused">
          {result.reason === 'write_intent'
            ? t('AI nic neschvaluje, neaktivuje, neodvolává ani nenavrhuje. Takové kroky dělá člověk v příslušné obrazovce katalogu a schvalování.', 'The AI approves, activates, revokes and proposes nothing. A person takes those steps in the catalogue and approvals screens.')
            : t('Zda je konkrétní trh nebo grant živý, AI neví: to ukáže až simulátor, který zatím není k dispozici. Průvodce vysvětluje pravidla, ne aktuální stav.', 'The AI cannot tell whether a specific market or grant is live: that needs the simulator, which is not available yet. The guide explains rules, not current state.')}
        </p>
      ) : null}
      {result?.kind === 'error' ? (
        <p role="status" style={{ fontSize: 12, color: 'var(--warning-text)', margin: 0 }}>
          {result.error === 'not_tokens_only'
            ? t('Nic nebylo zobrazeno: model neodpověděl jen platnými odkazy na zdroje.', 'Nothing was shown: the model did not reply with valid source references only.')
            : result.error === 'grounding_unavailable'
              ? t('Podklady pro odpovědi nejsou v tomto buildu k dispozici.', 'The answer sources are not available in this build.')
              : t('Asistent není dostupný.', 'The assistant is unavailable.')}
        </p>
      ) : null}
    </section>
  )
}
