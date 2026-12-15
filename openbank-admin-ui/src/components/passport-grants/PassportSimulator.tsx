// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
'use client'

import { useState, type ReactNode } from 'react'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { ShortId, StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { CatalogV2Error } from '@/lib/product-catalog-v2'
import {
  PASSPORT_MODES, isCountryCode, isPackSetDigest, isUuid, simulatePassportAdmission, trimValues,
  type PassportAdmissionSimulation, type PassportAdmissionSimulationRequest, type PassportGrantMode,
} from '@/lib/passport-grants'
import type { PassportAccountAdmissionRequest, PassportCommitmentRequest } from '@/lib/generated/product-catalog-v2'

// The simulation request types `operation` as a oneOf, which the generator renders as `unknown`; the
// account and commitment requests carry the same two enums as plain unions, so derive it from them.
type Operation = PassportAccountAdmissionRequest['operation'] | PassportCommitmentRequest['operation']
// `satisfies` makes the set exhaustive: a spec value added to either enum fails type-check here.
const OPERATION_SET = { OPEN: true, ACTIVATE: true, SIGN: true, DISBURSE: true } satisfies Record<Operation, true>
export const OPERATIONS = Object.keys(OPERATION_SET) as Operation[]

const OUTCOME_TONE = { PASSED: 'success', FAILED: 'danger', NOT_EVALUATED: 'neutral' } as const

/**
 * `renderExplanation` is the mount point for the plain-language SimulationExplanation (#18044): it gets
 * the response plus the simulated mode, which the response does not carry.
 */
export function PassportSimulator({ renderExplanation }: {
  renderExplanation?: (simulation: PassportAdmissionSimulation, mode: PassportGrantMode) => ReactNode
} = {}) {
  const { t, language } = useLanguage()
  const [form, setForm] = useState({
    bankId: '', establishmentId: '', hostCountry: '', mode: 'FOS' as PassportGrantMode, offeringId: '',
    revisionId: '', channel: '', customerSegment: '', packSetDigest: '', operation: 'OPEN' as Operation, evaluationTime: '',
  })
  const [result, setResult] = useState<PassportAdmissionSimulation | null>(null)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [busy, setBusy] = useState(false)
  const [simulatedMode, setSimulatedMode] = useState<PassportGrantMode>('FOS')

  // Validate and send the same trimmed values, so what was checked is what the backend receives.
  const trimmed = trimValues(form)
  const valid = isUuid(trimmed.bankId) && isUuid(trimmed.establishmentId) && isUuid(trimmed.revisionId)
    && isCountryCode(trimmed.hostCountry) && trimmed.channel !== '' && trimmed.customerSegment !== ''
    && (trimmed.offeringId === '' || isUuid(trimmed.offeringId))
    && (trimmed.packSetDigest === '' || isPackSetDigest(trimmed.packSetDigest))
    && (trimmed.evaluationTime === '' || Number.isFinite(Date.parse(trimmed.evaluationTime)))

  const run = async () => {
    setBusy(true)
    try {
      const request: PassportAdmissionSimulationRequest = {
        bankId: trimmed.bankId, establishmentId: trimmed.establishmentId, hostCountry: trimmed.hostCountry, mode: trimmed.mode,
        revisionId: trimmed.revisionId, channel: trimmed.channel, customerSegment: trimmed.customerSegment,
        operation: trimmed.operation,
        ...(trimmed.offeringId ? { offeringId: trimmed.offeringId } : {}),
        ...(trimmed.packSetDigest ? { packSetDigest: trimmed.packSetDigest } : {}),
        ...(trimmed.evaluationTime ? { evaluationTime: new Date(trimmed.evaluationTime).toISOString() } : {}),
      }
      setResult(await simulatePassportAdmission(request))
      setSimulatedMode(request.mode)
      setUnavailable(null)
    } catch (error) {
      setResult(null)
      setUnavailable({ kind: error instanceof CatalogV2Error ? error.kind : 'unreachable' })
    } finally {
      setBusy(false)
    }
  }

  const input = (key: keyof typeof form, label: string, type = 'text') => (
    <label key={key}>
      {label}
      <input className="input" type={type} value={form[key]} onChange={event => setForm({ ...form, [key]: event.target.value })} />
    </label>
  )

  return (
    <section aria-label={t('Simulátor přijetí', 'Admission simulator')} style={{ display: 'grid', gap: 12 }}>
      <p role="note" className="card" style={{ padding: 12, margin: 0 }}>
        {t(
          'Simulace nebere žádnou stranu a nikdy nečte důkazy o subjektu (KYC) — z důvodu ochrany soukromí. Kontrola SUBJECT_EVIDENCE_VALID je proto vždy NOT_EVALUATED a nejlepší možná odpověď je podmíněná: ADMIT_IF_SUBJECT_EVIDENCE. Nic se nezapisuje.',
          'The simulation takes no party and never reads subject (KYC) evidence — on purpose, for privacy. The SUBJECT_EVIDENCE_VALID check is therefore always NOT_EVALUATED and the best possible answer is conditional: ADMIT_IF_SUBJECT_EVIDENCE. Nothing is written.',
        )}
      </p>
      <form className="card" style={{ display: 'grid', gap: 8, padding: 12, gridTemplateColumns: 'repeat(auto-fill, minmax(220px, 1fr))' }}
        onSubmit={event => { event.preventDefault(); if (valid) void run() }}>
        {input('bankId', t('Banka (UUID)', 'Bank (UUID)'))}
        {input('establishmentId', t('Provozovna (UUID)', 'Establishment (UUID)'))}
        {input('hostCountry', t('Hostitelská země', 'Host country'))}
        <label>
          {t('Režim', 'Mode')}
          <select className="input" value={form.mode} onChange={event => setForm({ ...form, mode: event.target.value as PassportGrantMode })}>
            {PASSPORT_MODES.map(mode => <option key={mode} value={mode}>{mode}</option>)}
          </select>
        </label>
        {input('offeringId', t('Nabídka (UUID, volitelné)', 'Offering (UUID, optional)'))}
        {input('revisionId', t('Revize (UUID)', 'Revision (UUID)'))}
        {input('channel', t('Kanál', 'Channel'))}
        {input('customerSegment', t('Segment', 'Customer segment'))}
        {input('packSetDigest', t('Digest balíčku (volitelné)', 'Pack-set digest (optional)'))}
        <label>
          {t('Operace', 'Operation')}
          <select className="input" value={form.operation} onChange={event => setForm({ ...form, operation: event.target.value as Operation })}>
            {OPERATIONS.map(operation => <option key={operation} value={operation}>{operation}</option>)}
          </select>
        </label>
        {input('evaluationTime', t('Čas vyhodnocení (volitelné)', 'Evaluation time (optional)'), 'datetime-local')}
        <button type="submit" className="btn btn-primary" disabled={!valid || busy}>{t('Simulovat', 'Simulate')}</button>
      </form>

      {unavailable && <DataUnavailable kind={unavailable.kind} service="product-catalog" feature={t('simulace přijetí', 'admission simulation')} lang={language} dense />}
      {result && (
        <div className="card" style={{ padding: 12, display: 'grid', gap: 8 }} data-testid="simulation-result">
          <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
            <StatusBadge status={result.decision} tone={result.wouldAdmit ? 'success' : 'danger'} label={result.decision} />
            {typeof result.reasonCode === 'string' && <code data-testid="reason-code">{result.reasonCode}</code>}
            <span style={{ fontSize: 12 }}>{t(`Vyhodnoceno k ${result.evaluationTime}`, `Evaluated at ${result.evaluationTime}`)}</span>
          </div>
          {result.reasonMessage && <p style={{ margin: 0 }}>{result.reasonMessage}</p>}
          {result.wouldAdmit && (
            <p style={{ margin: 0, fontSize: 12 }}>
              {t('Skutečné přijetí navíc vyžaduje platné ověřené důkazy o subjektu.', 'Real admission additionally requires live verified subject evidence.')}
            </p>
          )}
          {renderExplanation?.(result, simulatedMode)}
          {result.candidates.length === 0 ? (
            <p style={{ margin: 0 }}>{t('Žádný kandidátní grant.', 'No candidate grant.')}</p>
          ) : result.candidates.map((candidate, index) => (
            <table key={candidate.grantId} className="table" aria-label={t(`Kontroly kandidáta ${index + 1}`, `Checks for candidate ${index + 1}`)}>
              <caption style={{ textAlign: 'left' }}><ShortId value={candidate.grantId} copyLabel={t('Kopírovat ID grantu', 'Copy grant ID')} /></caption>
              <thead><tr><th>{t('Kontrola', 'Check')}</th><th>{t('Výsledek', 'Outcome')}</th></tr></thead>
              <tbody>
                {candidate.checks.map(check => (
                  <tr key={check.check}>
                    <td><code>{check.check}</code></td>
                    <td><StatusBadge status={check.outcome} tone={OUTCOME_TONE[check.outcome]} label={check.outcome} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          ))}
        </div>
      )}
    </section>
  )
}
