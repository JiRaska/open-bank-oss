// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useState } from 'react'
import { useSession } from 'next-auth/react'
import { Globe } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { PageHeader, Tabs } from '@/components/ui'
import { PassportGrantHelp } from '@/components/passport-grants/PassportGrantHelp'
import { PassportGrantList } from '@/components/passport-grants/PassportGrantList'
import { PassportSimulator } from '@/components/passport-grants/PassportSimulator'
import { PassportReadinessMatrix } from '@/components/passport-grants/PassportReadinessMatrix'
import { hasPermission } from '@/lib/auth/roles'
import { useLanguage } from '@/lib/i18n/LanguageContext'

type View = 'grants' | 'simulate' | 'readiness'

export default function PassportGrantsPage() {
  const { t } = useLanguage()
  const { data: session } = useSession()
  const roles = session?.user?.roles ?? []
  const [view, setView] = useState<View>('grants')
  return (
    <AuthGuard permission="catalog:read">
      <PageHeader
        icon={<Globe size={20} />}
        title={t('Pasportní granty', 'Passport grants')}
        subtitle={t('Kde smí banka nabízet produkt mimo domovský trh (ADR-0380)', 'Where the bank may offer a product outside its home market (ADR-0380)')}
      />
      <PassportGrantHelp />
      <Tabs
        idPrefix="passport" label={t('Pohledy', 'Views')} value={view} onChange={setView}
        items={[
          { id: 'grants', label: t('Granty', 'Grants') },
          { id: 'simulate', label: t('Simulátor', 'Simulator') },
          { id: 'readiness', label: t('Připravenost', 'Readiness') },
        ]}
      />
      <div role="tabpanel" id={`passport-panel-${view}`} aria-labelledby={`passport-tab-${view}`} style={{ marginTop: 12 }}>
        {view === 'grants' && (
          <PassportGrantList
            canPropose={hasPermission(roles, 'catalog:author')}
            canRevoke={hasPermission(roles, 'catalog:publish')}
          />
        )}
        {view === 'simulate' && <PassportSimulator />}
        {view === 'readiness' && <PassportReadinessMatrix />}
      </div>
    </AuthGuard>
  )
}
