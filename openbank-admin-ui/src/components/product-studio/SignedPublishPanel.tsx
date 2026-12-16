// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0.

'use client'

import { useEffect, useRef, useState } from 'react'
import { StepUpPrompt } from '@/components/auth/StepUpPrompt'
import { useStepUpAction } from '@/lib/auth/useStepUpAction'
import type { PublishSimulationVerdict } from '@/lib/generated/product-catalog-v2'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useSingleFlight } from '@/lib/mutations/singleFlight'
import { catalogPaths, catalogV2Operation, type ProductRevision, type PublishRequest } from '@/lib/product-catalog-v2'
import { svcUrl } from '@/lib/services/bff'

interface ReviewedSimulation {
  revisionKey: string
  verdict: PublishSimulationVerdict
  acknowledgement: string
}

export function SignedPublishPanel({
  revision,
  baseline,
  canPreview,
  approvalsComplete,
  onPublished,
}: {
  revision?: ProductRevision
  baseline?: ProductRevision
  canPreview: boolean
  approvalsComplete: boolean
  onPublished: () => Promise<void>
}) {
  const { t } = useLanguage()
  const stepUp = useStepUpAction({ actionId: 'catalog.publish-ir' })
  const flight = useSingleFlight()
  const [simulation, setSimulation] = useState<ReviewedSimulation | null>(null)
  const [reason, setReason] = useState({ revisionKey: '', text: '' })
  const [error, setError] = useState('')
  const handled = useRef<Response | null>(null)
  const revisionKey = JSON.stringify([revision?.id, revision?.revision, baseline?.id, baseline?.revision])
  const current = simulation?.revisionKey === revisionKey ? simulation : null
  const publicationReason = reason.revisionKey === revisionKey ? reason.text : ''
  const draftWithIr = revision?.state === 'DRAFT' && revision.content.behaviour != null
  const stepUpPending = ['running', 'prompt', 'redirecting'].includes(stepUp.state.kind)
  const busy = flight.busy || stepUpPending

  useEffect(() => {
    if (stepUp.state.kind !== 'done' || handled.current === stepUp.state.response) return
    const response = stepUp.state.response
    handled.current = response
    if (response.ok) {
      void onPublished()
    } else {
      void response.json().catch(() => null).then((body: { message?: string; error?: string } | null) => {
        setError(body?.message ?? body?.error ?? (response.statusText || String(response.status)))
      })
    }
  }, [stepUp.state, onPublished])

  const simulate = async () => {
    if (!revision || !draftWithIr || !canPreview || busy) return
    await flight.run('simulate', async () => {
      setError('')
      setSimulation(null)
      try {
        const verdict = await catalogV2Operation('previewPublishSimulationV2', {
          pathParameters: { offeringId: revision.offeringId, revisionId: revision.id },
        })
        setSimulation({ revisionKey, verdict, acknowledgement: '' })
      } catch (failure) {
        setError(failure instanceof Error ? failure.message : String(failure))
      }
    })
  }

  const publish = async () => {
    if (!revision || !draftWithIr || !canPreview || busy || !approvalsComplete || !publicationReason.trim() ||
        !current?.verdict.valid || (current.verdict.acknowledgementRequired && !current.acknowledgement.trim())) return
    await flight.run('publish', async () => {
      setError('')
      const pathParameters = { offeringId: revision.offeringId, revisionId: revision.id }
      try {
        const verdict = await catalogV2Operation('previewPublishSimulationV2', { pathParameters })
        const reviewed = current.verdict
        if (!verdict.valid || verdict.candidateHash !== reviewed.candidateHash ||
            verdict.baselineRevisionId !== reviewed.baselineRevisionId || verdict.baselineHash !== reviewed.baselineHash ||
            verdict.diffSha256 !== reviewed.diffSha256 || verdict.acknowledgementRequired !== reviewed.acknowledgementRequired ||
            verdict.rangeFrom !== reviewed.rangeFrom || verdict.rangeTo !== reviewed.rangeTo) {
          setSimulation({ revisionKey, verdict, acknowledgement: '' })
          setError(t('Výsledek simulace se změnil. Zkontrolujte nový výsledek.', 'The simulation changed. Review the new result.'))
          return
        }
        const body: PublishRequest = { reason: publicationReason.trim() }
        if (verdict.acknowledgementRequired) body.simulationAcknowledgement = { reason: current.acknowledgement.trim() }
        await stepUp.run({
          url: svcUrl('product-catalog', `/api/v2${catalogPaths.publishIr(revision.offeringId, revision.id)}`),
          method: 'POST',
          contentType: 'application/json',
          ifMatch: `"${revision.revision}"`,
          body: JSON.stringify(body),
        })
      } catch (failure) {
        setError(failure instanceof Error ? failure.message : String(failure))
      }
    })
  }

  return <>
    <StepUpPrompt state={stepUp.state} onConfirm={() => void stepUp.confirm()} onCancel={stepUp.cancel} />
    {error && <p role="alert">{error}</p>}
    {stepUp.state.kind === 'failed' && <p role="alert">{t('Výsledek publikace se nepodařilo ověřit. Obnovte seznam revizí.', 'Publication could not be verified. Reload the revision list.')}</p>}
    {stepUp.state.kind === 'done' && stepUp.state.response.ok && (
      <p role="status">{t('Podepsaná revize byla publikována.', 'The signed revision was published.')}</p>
    )}
    {draftWithIr && <section className="card" aria-labelledby="signed-publish-title">
      <h3 id="signed-publish-title">{t('Podepsaná publikace IR', 'Signed IR publication')}</h3>
      <button type="button" className="btn btn-secondary" disabled={!canPreview || busy} onClick={() => void simulate()}>
        {flight.isRunning('simulate')
          ? t('Simuluji…', 'Simulating…')
          : t('Simulovat uloženou revizi', 'Simulate saved revision')}
      </button>
      {current && (current.verdict.valid ? (
        <p role="status">
          {t('Účty se změnou', 'Accounts changed')}: {current.verdict.changedAccounts}/{current.verdict.portfolioSize}
          {' · '}{t('Překročení prahu', 'Threshold crossings')}: {current.verdict.thresholdCrossed}
          {' · '}{current.verdict.rangeFrom} – {current.verdict.rangeTo}
        </p>
      ) : <p role="alert">{t('Simulace je neplatná a revizi nelze publikovat.', 'The simulation is invalid and publication is blocked.')}</p>)}
      {current?.verdict.valid && current.verdict.acknowledgementRequired && (
        <label>
          {t('Odůvodnění přijetí výsledku simulace', 'Reason for accepting the simulation result')}
          <textarea className="input" maxLength={2000} value={current.acknowledgement}
            disabled={busy}
            onChange={event => setSimulation({ ...current, acknowledgement: event.target.value })} />
        </label>
      )}
      <label>
        {t('Důvod publikace', 'Publication reason')}
        <input className="input" value={publicationReason} disabled={busy}
          onChange={event => setReason({ revisionKey, text: event.target.value })} />
      </label>
      <button type="button" className="btn btn-primary" onClick={() => void publish()}
        aria-busy={flight.isRunning('publish') || stepUp.state.kind === 'running'}
        disabled={!canPreview || !approvalsComplete || busy || !publicationReason.trim() || !current?.verdict.valid ||
          (current.verdict.acknowledgementRequired && !current.acknowledgement.trim())}>
        {t('Podepsat a publikovat', 'Sign and publish')}
      </button>
    </section>}
  </>
}
