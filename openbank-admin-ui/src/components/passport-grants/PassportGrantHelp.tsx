// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
'use client'

import { ExplorerGuide } from '@/components/brand/ExplorerGuide'
import { useLanguage } from '@/lib/i18n/LanguageContext'

export type PassportHelpMode = 'HOME' | 'FOS' | 'BRANCH'
export const PASSPORT_GRANTS_ROUTE = '/product-studio/passport-grants'
export const passportHelpAnchor = (mode: PassportHelpMode) => `passport-help-${mode.toLowerCase()}`
/** In-app help location for a mode; the `helpHref` a simulation explanation (#18044) mounts with. */
export const passportHelpHref = (mode: PassportHelpMode) => `${PASSPORT_GRANTS_ROUTE}#${passportHelpAnchor(mode)}`

/** Educational panel: operating models and the grant lifecycle (ADR-0380 / ADR-0394). */
export function PassportGrantHelp() {
  const { t } = useLanguage()
  return (
    <ExplorerGuide compact title={t('Jak funguje pasport produktu', 'How product passporting works')}>
      <dl style={{ display: 'grid', gap: 8, margin: 0 }}>
        <dt id={passportHelpAnchor('HOME')}><strong>{t('HOME', 'HOME')}</strong></dt>
        <dd style={{ margin: 0 }}>
          {t(
            'Domovský trh banky. Prodej doma pasport nepotřebuje; v tomto modelu zatím není evidován (ADR-0394 D6).',
            'The bank’s home market. Selling at home needs no passport; this model is not tracked here yet (ADR-0394 D6).',
          )}
        </dd>
        <dt id={passportHelpAnchor('FOS')}><strong>{t('FOS', 'FOS')}</strong></dt>
        <dd style={{ margin: 0 }}>
          {t(
            'Volný pohyb služeb: nabídka klientům v hostitelské zemi přeshraničně, bez provozovny v ní.',
            'Freedom to provide services: offering to clients in a host country cross-border, without an establishment there.',
          )}
        </dd>
        <dt id={passportHelpAnchor('BRANCH')}><strong>{t('BRANCH', 'BRANCH')}</strong></dt>
        <dd style={{ margin: 0 }}>
          {t(
            'Pobočka: nabídka přes provozovnu banky v hostitelské zemi; účet vyžaduje i spuštěnou pobočkovou trasu.',
            'Branch: offering through the bank’s establishment in the host country; accounts also need the branch route launched.',
          )}
        </dd>
        <dt><strong>{t('Životní cyklus grantu', 'Grant lifecycle')}</strong></dt>
        <dd style={{ margin: 0 }}>
          {t(
            'PROPOSED (navrženo autorem) → APPROVED (schváleno nezávislým vydavatelem) → REVOKED nebo EXPIRED. Navržený grant nic nepovoluje. Schvalování v konzoli čeká na step-up autentizaci, proto zde je jen návrh a odvolání.',
            'PROPOSED (by an author) → APPROVED (by an independent publisher) → REVOKED or EXPIRED. A proposed grant admits nothing. Approval in the console waits for step-up authentication, so only propose and revoke are offered here.',
          )}
        </dd>
      </dl>
    </ExplorerGuide>
  )
}
