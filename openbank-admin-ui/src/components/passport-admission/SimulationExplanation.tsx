// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { PassportAdmissionSimulation, PassportMode } from '@/lib/passport-admission/explain'
import { useSimulationExplanation } from '@/lib/passport-admission/useSimulationExplanation'

export interface SimulationExplanationProps {
  simulation: PassportAdmissionSimulation | null
  /** The mode the operator simulated (from the request); the response does not carry it. */
  mode?: PassportMode | null
  /** In-app help location for a passport mode, supplied by the mounting page. */
  helpHref?: (mode: PassportMode) => string
  fetchImpl?: typeof fetch
}

/** Plain-language explanation of a passport-admission dry run. Mountable by any simulator page. */
export function SimulationExplanation({ simulation, mode, helpHref, fetchImpl }: SimulationExplanationProps) {
  const { language, t } = useLanguage()
  const lang = language === 'cs' ? 'cs' : 'en'
  const { explanation, rephrased, status, requestRephrase } = useSimulationExplanation(simulation, lang, mode, fetchImpl)
  if (!explanation) return null
  const refuse = explanation.decision === 'REFUSE'
  const outcomeLabel = (o: string) =>
    o === 'PASSED' ? t('splněno', 'passed') : o === 'FAILED' ? t('nesplněno', 'failed') : o === 'NOT_EVALUATED' ? t('nevyhodnoceno', 'not evaluated') : o

  return (
    <section aria-label={t('Vysvětlení simulace', 'Simulation explanation')} data-testid="simulation-explanation" className="card">
      <h3>{refuse ? t('Přijetí by bylo odmítnuto', 'Admission would be refused') : t('Přijetí podmíněně možné', 'Admission conditionally possible')}</h3>
      <p>
        <code data-testid="reason-code">{explanation.reasonCode ?? explanation.decision}</code>{' '}
        <span data-testid="template-summary">{explanation.summary}</span>
      </p>
      {rephrased && (
        <p data-testid="assistant-rephrase">
          <em>{t('Asistent (přeformulování): ', 'Assistant (rephrased): ')}</em>{rephrased}
        </p>
      )}
      {status === 'rejected' && (
        <p className="text-muted">{t('Odpověď asistenta necitovala kód a kontroly, platí text výše.', 'The assistant reply did not cite the code and checks; the text above stands.')}</p>
      )}
      {status === 'unavailable' && (
        <p className="text-muted">{t('Asistent je dočasně nedostupný, platí text výše.', 'The assistant is temporarily unavailable; the text above stands.')}</p>
      )}
      {explanation.checks.length > 0 && (
        <ul>
          {explanation.checks.map(row => (
            <li key={`${row.candidate}-${row.check}`}>
              {t('Povolení', 'Grant')} {row.candidate}: <code>{row.check}</code> ({row.label}) — {outcomeLabel(row.outcome)}
            </li>
          ))}
        </ul>
      )}
      {explanation.helpMode && helpHref && (
        <p>
          <a href={helpHref(explanation.helpMode)} data-testid="mode-help">
            {explanation.helpMode === 'FOS'
              ? t('Nápověda: režim FOS', 'Help: FOS mode')
              : t('Nápověda: režim BRANCH', 'Help: BRANCH mode')}
          </a>
        </p>
      )}
      <button type="button" className="btn btn-secondary" disabled={status === 'loading'} onClick={() => void requestRephrase()}>
        {status === 'loading' ? t('Asistent pracuje…', 'Assistant working…') : t('Přeformulovat asistentem', 'Rephrase with assistant')}
      </button>
    </section>
  )
}
