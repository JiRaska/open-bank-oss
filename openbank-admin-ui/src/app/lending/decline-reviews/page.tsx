// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

'use client'

import Link from 'next/link'
import { useEffect, useRef, useState } from 'react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { PageHeader, ShortId } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { newIdempotencyKey } from '@/lib/mutations/singleFlight'
import { classifyBffFailure, svcUrl, type BffFailure } from '@/lib/services/bff'

type Review = {
  id: string
  applicationId: string
  partyId: string
  requestedAt: string
  engineOutcome: string
  engineReasons: string | null
  policyVersions: string | null
}

type Outcome = 'CONFIRMED' | 'OVERTURNED'

const PATH = '/api/v1/lending/decline-reviews'
const LIMIT = 50

export default function DeclineReviewsPage() {
  return (
    <AuthGuard permission="lending:decline-review:manage">
      <DeclineReviewsContent />
    </AuthGuard>
  )
}

function DeclineReviewsContent() {
  const { t, language } = useLanguage()
  const [reviews, setReviews] = useState<Review[] | null>(null)
  const [loadError, setLoadError] = useState<BffFailure | null>(null)
  const [loading, setLoading] = useState(true)
  const [reload, setReload] = useState(0)
  const [selected, setSelected] = useState<string | null>(null)
  const [reason, setReason] = useState('')
  const [deciding, setDeciding] = useState(false)
  const [decisionError, setDecisionError] = useState<string | null>(null)
  const [lastDecision, setLastDecision] = useState<Outcome | null>(null)
  const inFlight = useRef(false)
  // One key per review and outcome while the page is open. Lending requires the header but does not
  // replay by it: a decision sent again after a lost response answers REVIEW_ALREADY_DECIDED.
  const decisionKeys = useRef(new Map<string, string>())
  const date = new Intl.DateTimeFormat(language === 'cs' ? 'cs-CZ' : 'en-GB', {
    dateStyle: 'medium',
    timeStyle: 'short',
  })

  useEffect(() => {
    const controller = new AbortController()
    async function load() {
      setLoading(true)
      setLoadError(null)
      try {
        const res = await fetch(svcUrl('lending-service', PATH, { limit: String(LIMIT) }), {
          cache: 'no-store',
          signal: controller.signal,
        })
        if (!res.ok) {
          const failure = await classifyBffFailure(res)
          if (!controller.signal.aborted) {
            setLoadError(failure)
            if (failure === 'unauthorized') setReviews(null)
          }
          return
        }
        const body: unknown = await res.json()
        if (!Array.isArray(body)) throw new Error('Invalid review queue response')
        if (!controller.signal.aborted) setReviews(body as Review[])
      } catch {
        if (!controller.signal.aborted) setLoadError('error')
      } finally {
        if (!controller.signal.aborted) setLoading(false)
      }
    }
    void load()
    return () => controller.abort()
  }, [reload])

  function decisionKey(id: string, outcome: Outcome): string {
    const operation = `${id}:${outcome}`
    const key = decisionKeys.current.get(operation) ?? newIdempotencyKey()
    decisionKeys.current.set(operation, key)
    return key
  }

  async function decide(id: string, outcome: Outcome) {
    if (inFlight.current || reason.trim().length < 10 || loading || loadError) return
    inFlight.current = true
    setDeciding(true)
    setDecisionError(null)
    setLastDecision(null)
    try {
      const res = await fetch(svcUrl('lending-service', `${PATH}/${encodeURIComponent(id)}/decision`), {
        method: 'POST',
        headers: { 'Idempotency-Key': decisionKey(id, outcome), 'Content-Type': 'application/json' },
        body: JSON.stringify({ outcome, reason: reason.trim() }),
      })
      if (!res.ok) {
        const body = await res.json().catch(() => null) as { error?: unknown } | null
        const code = body?.error
        if (code === 'REVIEW_ALREADY_DECIDED') {
          // Credit Risk can read neither a decided review nor the evidence trail, so the page cannot tell
          // who decided it or how. It may be this reviewer's own decision whose response was lost.
          setDecisionError(t(
            'Přezkum už byl rozhodnut, možná vaším předchozím odesláním. Výsledek tady nelze zobrazit.',
            'This review was already decided, possibly by your own earlier attempt. The outcome cannot be shown here.',
          ))
          setSelected(null)
          setReason('')
          setReload((i) => i + 1)
        } else if (code === 'SELF_REVIEW') {
          setDecisionError(t('Vlastní žádost nemůžete přezkoumat.', 'You cannot review your own application.'))
        } else if (code === 'SUCCESSOR_NOT_ORIGINABLE') {
          setDecisionError(t('Navazující žádost nesplňuje aktuální podmínky.', 'The successor application does not meet current requirements.'))
        } else {
          setDecisionError(t('Rozhodnutí se nepodařilo uložit.', 'Could not save the decision.'))
        }
        return
      }
      setSelected(null)
      setReason('')
      setLastDecision(outcome)
      setReviews((rows) => rows?.filter((row) => row.id !== id) ?? null)
      setReload((i) => i + 1)
    } catch {
      setDecisionError(t('Výsledek uložení nelze ověřit. Obnovte seznam.', 'Could not verify the decision. Refresh the queue.'))
      setReload((i) => i + 1)
    } finally {
      inFlight.current = false
      setDeciding(false)
    }
  }

  return (
    <div>
      <PageHeader
        title={t('Přezkumy zamítnutých úvěrů', 'Declined credit reviews')}
        actions={<button type="button" className="btn btn-ghost" disabled={loading || deciding} onClick={() => setReload((i) => i + 1)}>
          {t('Obnovit', 'Refresh')}
        </button>}
      />
      {loadError && <DataUnavailable kind={loadError} service="lending-service" lang={language} dense />}
      {loading && <p role="status">{t('Načítám přezkumy…', 'Loading reviews…')}</p>}
      {decisionError && <p role="alert">{decisionError}</p>}
      {lastDecision && <p role="status">{lastDecision === 'OVERTURNED'
        ? t('Zamítnutí zrušeno. Navazující žádost čeká na další schválení.', 'Decline overturned. The successor application awaits separate approval.')
        : t('Zamítnutí potvrzeno.', 'Decline confirmed.')}</p>}
      {!loading && !loadError && reviews?.length === 0 && <p>{t('Žádný přezkum nečeká na rozhodnutí.', 'No reviews await a decision.')}</p>}
      {!!reviews?.length && <ul aria-label={t('Čekající přezkumy', 'Pending reviews')} className="space-y-4">
        {reviews.map((row, index) => {
          // Names the row's controls for a screen reader; the number separates requests from the same minute.
          const ref = `${index + 1}, ${date.format(new Date(row.requestedAt))}`
          return <li key={row.id} className="rounded-lg border border-[var(--border)] p-4">
            <div className="flex flex-wrap items-center gap-2">
              <Link
                href={`/lending/applications/${encodeURIComponent(row.applicationId)}`}
                aria-label={t(`Detail úvěrové žádosti, přezkum ${ref}`, `Credit application details, request ${ref}`)}
              >
                {t('Detail úvěrové žádosti', 'Credit application details')}
              </Link>
              <ShortId value={row.applicationId} copyLabel={t(`Kopírovat ID žádosti, přezkum ${ref}`, `Copy application ID, request ${ref}`)} />
            </div>
            <dl className="mt-2 grid gap-2 sm:grid-cols-2">
              <div><dt>{t('Klient', 'Customer')}</dt><dd><ShortId value={row.partyId} copyLabel={t(`Kopírovat ID klienta, přezkum ${ref}`, `Copy customer ID, request ${ref}`)} /></dd></div>
              <div><dt>{t('Vyžádáno', 'Requested')}</dt><dd>{date.format(new Date(row.requestedAt))}</dd></div>
              <div><dt>{t('Rozhodnutí systému', 'Engine outcome')}</dt><dd>{row.engineOutcome}</dd></div>
              <div><dt>{t('Důvody systému', 'Engine reasons')}</dt><dd>{row.engineReasons || '—'}</dd></div>
              <div><dt>{t('Verze pravidel', 'Policy versions')}</dt><dd>{row.policyVersions || '—'}</dd></div>
            </dl>
            {selected === row.id ? (
              <div className="mt-3 space-y-3">
                <label className="block">
                  {t('Odůvodnění (nejméně 10 znaků)', 'Reason (at least 10 characters)')}
                  <textarea className="block w-full" maxLength={512} value={reason} onChange={(e) => setReason(e.target.value)} disabled={deciding} />
                </label>
                <div className="flex flex-wrap gap-2">
                  <button type="button" className="btn btn-primary" disabled={reason.trim().length < 10 || deciding || loading || !!loadError} aria-label={t(`Potvrdit zamítnutí, přezkum ${ref}`, `Confirm decline, request ${ref}`)} onClick={() => void decide(row.id, 'CONFIRMED')}>
                    {t('Potvrdit zamítnutí', 'Confirm decline')}
                  </button>
                  <button type="button" className="btn btn-ghost" disabled={reason.trim().length < 10 || deciding || loading || !!loadError} aria-label={t(`Zrušit zamítnutí, přezkum ${ref}`, `Overturn decline, request ${ref}`)} onClick={() => void decide(row.id, 'OVERTURNED')}>
                    {t('Zrušit zamítnutí', 'Overturn decline')}
                  </button>
                  <button type="button" className="btn btn-ghost" disabled={deciding} aria-label={t(`Zpět, přezkum ${ref}`, `Cancel, request ${ref}`)} onClick={() => { setSelected(null); setReason('') }}>
                    {t('Zpět', 'Cancel')}
                  </button>
                </div>
              </div>
            ) : (
              <button type="button" className="btn btn-ghost mt-3" disabled={deciding || loading || !!loadError} aria-label={t(`Přezkoumat žádost ${ref}`, `Review request ${ref}`)} onClick={() => { setSelected(row.id); setReason(''); setDecisionError(null) }}>
                {t('Přezkoumat', 'Review')}
              </button>
            )}
          </li>
        })}
      </ul>}
    </div>
  )
}
