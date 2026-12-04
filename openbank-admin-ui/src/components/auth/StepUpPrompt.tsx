// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { StepUpActionState } from '@/lib/auth/useStepUpAction'

/**
 * Explains a step-up demand (ADR-0399) and asks the operator before leaving for Keycloak.
 * Renders nothing outside the step-up states. The copy says why, what happens next, and what
 * cancelling does — the action is simply not performed, and nothing is retried.
 */
export function StepUpPrompt({
  state,
  onConfirm,
  onCancel,
}: {
  state: StepUpActionState
  onConfirm: () => void
  onCancel: () => void
}) {
  const { t } = useLanguage()

  if (state.kind === 'prompt' || state.kind === 'redirecting') {
    const minutes = state.kind === 'prompt' ? Math.max(1, Math.round(state.demand.maxAge / 60)) : 5
    return (
      <div role="dialog" aria-modal="true" aria-labelledby="step-up-title" className="card" data-testid="step-up-prompt">
        <h3 id="step-up-title">{t('Potvrďte akci přístupovým klíčem', 'Confirm this action with your passkey')}</h3>
        <p>
          {t(
            `Tato akce má vysoký dopad, proto ji služba povolí jen po čerstvém ověření přístupovým klíčem (passkey) — heslo ani dříve otevřená relace nestačí. Ověření platí ${minutes} min.`,
            `This is a high-impact action, so the service allows it only after a fresh passkey verification — a password or an earlier session is not enough. The verification is valid for ${minutes} min.`,
          )}
        </p>
        <p>
          {t(
            'Po ověření se vrátíte sem a stejná akce se odešle ještě jednou — jen jednou a jen beze změny.',
            'After verifying you return here and the same action is sent once more — once only, and only unchanged.',
          )}
        </p>
        <p>
          {t(
            'Když zrušíte, akce se neprovede a nic se znovu neodešle.',
            'If you cancel, the action is not performed and nothing is sent again.',
          )}
        </p>
        <div style={{ display: 'flex', gap: 8 }}>
          <button type="button" className="btn btn-primary" onClick={onConfirm} disabled={state.kind === 'redirecting'}>
            {t('Ověřit přístupovým klíčem', 'Verify with passkey')}
          </button>
          <button type="button" className="btn" onClick={onCancel} disabled={state.kind === 'redirecting'}>
            {t('Zrušit', 'Cancel')}
          </button>
        </div>
      </div>
    )
  }
  if (state.kind === 'cancelled') {
    return <p role="status">{t('Akce byla zrušena, nic nebylo odesláno.', 'Action cancelled; nothing was sent.')}</p>
  }
  if (state.kind === 'still_required') {
    return (
      <p role="status">
        {t(
          'Služba akci ani po ověření nepřijala. Nic dalšího se automaticky neodešle; zkuste to znovu nebo kontaktujte správce.',
          'The service still refused the action after verification. Nothing more is sent automatically; try again or contact an administrator.',
        )}
      </p>
    )
  }
  return null
}
