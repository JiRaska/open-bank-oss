// SPDX-License-Identifier: Apache-2.0
'use client'

import { useEffect, useRef, useState, type FormEvent } from 'react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { HumanReference } from '@/components/ui/HumanReference'
import { PageHeader } from '@/components/ui/PageHeader'
import { StatusBadge } from '@/components/ui/StatusBadge'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { classifyBffFailure } from '@/lib/services/bff'
import { evaluationPageSchema, scopeSchema, type EvaluationPage, type Scope } from '@/lib/operational-resilience/evaluations'
import styles from './page.module.css'

export default function OperationalResiliencePage() {
  const { t, language } = useLanguage()
  const [scope, setScope] = useState<Scope>({ entityId: '', establishmentId: '', arrangementId: '' })
  const [activeScope, setActiveScope] = useState<Scope | null>(null)
  const [snapshotId, setSnapshotId] = useState('')
  const [page, setPage] = useState<EvaluationPage | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [unavailable, setUnavailable] = useState<UnavailableKind | null>(null)
  const requestId = useRef(0)
  const controller = useRef<AbortController | null>(null)

  useEffect(() => () => { requestId.current += 1; controller.current?.abort() }, [])

  async function fail(response: Response, request: number) {
    if (response.status === 403) { setError('forbidden'); return }
    const kind = await classifyBffFailure(response)
    if (request === requestId.current) setUnavailable(kind)
  }

  async function load(selected: Scope, after?: string) {
    const request = ++requestId.current
    controller.current?.abort()
    const currentController = new AbortController()
    controller.current = currentController
    setLoading(true)
    setError(null)
    setUnavailable(null)
    setPage(null)
    try {
      const query = new URLSearchParams(selected)
      if (after) query.set('after', after)
      const response = await fetch(`/api/operational-resilience/evaluations?${query}`, {
        cache: 'no-store', signal: AbortSignal.any([currentController.signal, AbortSignal.timeout(10_000)]),
      })
      if (request !== requestId.current) return
      if (!response.ok) { await fail(response, request); return }
      const body = await response.json()
      if (request !== requestId.current) return
      const parsed = evaluationPageSchema.safeParse(body)
      if (!parsed.success) { setUnavailable('error'); return }
      setPage(parsed.data)
    } catch {
      if (request === requestId.current) setUnavailable('unreachable')
    } finally {
      if (request === requestId.current) setLoading(false)
    }
  }

  async function evaluate(event: FormEvent) {
    event.preventDefault()
    if (!activeScope || !snapshotId.trim()) return
    const request = ++requestId.current
    controller.current?.abort()
    const currentController = new AbortController()
    controller.current = currentController
    setLoading(true)
    setError(null)
    setUnavailable(null)
    try {
      const response = await fetch(`/api/operational-resilience/evaluations?${new URLSearchParams(activeScope)}`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ snapshotId }), cache: 'no-store',
        signal: AbortSignal.any([currentController.signal, AbortSignal.timeout(15_000)]),
      })
      if (request !== requestId.current) return
      if (!response.ok) { await fail(response, request); return }
      await load(activeScope)
    } catch {
      if (request === requestId.current) setUnavailable('unreachable')
    } finally {
      if (request === requestId.current) setLoading(false)
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault()
    const parsed = scopeSchema.safeParse(scope)
    if (!parsed.success) { setUnavailable(null); setError('scope'); return }
    setActiveScope(parsed.data)
    void load(parsed.data)
  }

  function update(field: keyof Scope, value: string) {
    requestId.current += 1
    controller.current?.abort()
    setLoading(false)
    setPage(null)
    setActiveScope(null)
    setSnapshotId('')
    setError(null)
    setUnavailable(null)
    setScope(previous => ({ ...previous, [field]: value }))
  }

  const statusLabel = (status: string) => ({
    APPLICABLE: t('Použije se', 'Applicable'),
    NOT_APPLICABLE: t('Nepoužije se', 'Not applicable'),
    REVIEW_REQUIRED: t('Vyžaduje posouzení', 'Review required'),
  }[status] ?? status)
  const reasonLabel = (reason: string) => ({
    MATCHED_SCOPE: t('Odpovídá rozsahu', 'Matches scope'), OUTSIDE_SCOPE: t('Mimo rozsah', 'Outside scope'),
    UNCERTAIN_FACTS: t('Nejisté údaje', 'Uncertain facts'), NO_ACTIVATION: t('Balíček není aktivní', 'No active pack'),
    OVERLAPPING_ACTIVATIONS: t('Překrývající se aktivace', 'Overlapping activations'),
    INVALID_ARTIFACT: t('Neplatný balíček', 'Invalid pack'),
  }[reason] ?? reason)

  return <AuthGuard permission="operational-resilience:view">
    <div className={styles.main}>
      <PageHeader title={t('Provozní odolnost', 'Operational resilience')} subtitle={t('Regulatorní posouzení smluvních vztahů', 'Regulatory assessments of third-party arrangements')} />
      <form className={styles.scope} onSubmit={submit}>
        <label>{t('Právní entita', 'Legal entity')}<input required maxLength={256} value={scope.entityId} onChange={event => update('entityId', event.target.value)} /></label>
        <label>{t('Pobočka nebo provozovna', 'Establishment')}<input required maxLength={256} value={scope.establishmentId} onChange={event => update('establishmentId', event.target.value)} /></label>
        <label>{t('Smluvní vztah', 'Arrangement')}<input required maxLength={256} value={scope.arrangementId} onChange={event => update('arrangementId', event.target.value)} /></label>
        <button className="btn btn-primary" type="submit" disabled={loading}>{t('Zobrazit', 'Show')}</button>
      </form>
      {activeScope && <form className={styles.scope} onSubmit={evaluate}>
        <label>{t('Identifikátor podkladu', 'Snapshot identifier')}<input required maxLength={256} value={snapshotId} onChange={event => setSnapshotId(event.target.value)} disabled={loading} /></label>
        <button className="btn btn-secondary" type="submit" disabled={loading || !snapshotId.trim()}>{t('Vyhodnotit podklad', 'Evaluate snapshot')}</button>
      </form>}
      {loading && <p role="status">{t('Načítání posouzení…', 'Loading assessments…')}</p>}
      {error && <p role="alert" className={styles.error}>{error === 'forbidden' ? t('K této entitě nemáte oprávnění.', 'You do not have access to this entity.') : t('Vyplňte všechny údaje rozsahu.', 'Complete all scope fields.')}</p>}
      {unavailable && <DataUnavailable kind={unavailable} service={t('Služba provozní odolnosti', 'Operational resilience service')} feature={t('Regulatorní posouzení', 'Regulatory assessments')} lang={language} dense />}
      {page && <section aria-label={t('Výsledky posouzení', 'Assessment results')}>
        {page.items.length === 0 ? <p>{t('Pro zadaný rozsah nejsou žádná posouzení.', 'No assessments exist for this scope.')}</p> : page.items.map(item => <article key={item.id} className={styles.card}>
          <div className={styles.cardHeader}>
            <div>
              <HumanReference
                label={t('Posouzení', 'Assessment')}
                reference={item.id}
                copyLabel={t('Kopírovat identifikátor posouzení', 'Copy assessment identifier')}
              />
              <p>{t('Podklad', 'Snapshot')} {item.snapshotId}</p>
            </div>
            <time dateTime={item.asOf}>{new Date(item.asOf).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')}</time>
          </div>
          {item.outcomes.length === 0 ? <p>{t('Nebyly vyhodnoceny žádné režimy.', 'No regimes were evaluated.')}</p> : item.outcomes.map(outcome => <div key={outcome.regimeId} className={styles.outcome}>
            <div className={styles.outcomeHeader}>
              <strong>{outcome.regimeId}</strong> {/* raw-id-ok: regime code is the operator-facing regime name */}
              <StatusBadge status={outcome.status} tone={outcome.status === 'REVIEW_REQUIRED' ? 'warning' : 'neutral'} label={statusLabel(outcome.status)} />
            </div>
            <p>{reasonLabel(outcome.reason)}</p>
            {outcome.pack && <p>{t('Balíček', 'Pack')}: {outcome.pack.id} · v{outcome.pack.version} · {outcome.pack.contentHash}</p>}
            {outcome.missingFacts.length > 0 && <p>{t('Chybějící údaje', 'Missing facts')}: {outcome.missingFacts.join(', ')}</p>}
            {outcome.conflictingFacts.length > 0 && <p>{t('Rozporné údaje', 'Conflicting facts')}: {outcome.conflictingFacts.join(', ')}</p>}
            {outcome.requirementConflicts.map(conflict => <p key={`${conflict.requirementId}-${conflict.conflictingRequirementId}`}>{t('Rozpor požadavků', 'Conflicting requirements')}: {conflict.requirementId} / {conflict.conflictingRequirementId}</p>)}
            {outcome.applicableRequirementIds.length > 0 && <p>{t('Použitelné požadavky', 'Applicable requirements')}: {outcome.applicableRequirementIds.join(', ')}</p>}
            {outcome.sourceRevisionIds.length > 0 && <p>{t('Zdrojové revize', 'Source revisions')}: {outcome.sourceRevisionIds.join(', ')}</p>}
          </div>)}
        </article>)}
        {page.nextCursor && activeScope && <button className="btn btn-secondary" onClick={() => void load(activeScope, page.nextCursor ?? undefined)}>{t('Další výsledky', 'Next results')}</button>}
      </section>}
    </div>
  </AuthGuard>
}
