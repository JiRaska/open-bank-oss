// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Lookup by grant id only: there is no list endpoint for passport grants yet, so nothing is fetched.

'use client'

import { useState } from 'react'
import { useRouter } from 'next/navigation'
import { Globe } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { PageHeader } from '@/components/ui'
import { ApprovalNote } from '@/components/markets/GrantForms'
import { isUuid } from '@/lib/markets/grants'
import { useLanguage } from '@/lib/i18n/LanguageContext'

export default function MarketGrantsPage() {
  return (
    <AuthGuard permission="markets:grant:revoke">
      <MarketGrants />
    </AuthGuard>
  )
}

function MarketGrants() {
  const { t } = useLanguage()
  const router = useRouter()
  const [grantId, setGrantId] = useState('')
  const [touched, setTouched] = useState(false)
  const ok = isUuid(grantId)
  return (
    <div>
      <PageHeader
        title={t('Odvolat grant trhu', 'Revoke market grant')}
        subtitle={t('Zadejte ID grantu; přehled grantů zatím katalog neposkytuje.', 'Enter the grant ID; the catalogue does not list grants yet.')}
        icon={<Globe size={20} aria-hidden="true" />}
      />
      <ApprovalNote />
      <form className="card" noValidate onSubmit={e => {
        e.preventDefault(); setTouched(true)
        if (ok) router.push(`/markets/grants/${encodeURIComponent(grantId.trim().toLowerCase())}`)
      }}>
        <label style={{ display: 'flex', flexDirection: 'column', gap: 4, fontSize: 12 }}>
          {t('ID grantu', 'Grant ID')}
          <input className="input" value={grantId} onChange={e => setGrantId(e.target.value)} placeholder="UUID"
            aria-label={t('ID grantu', 'Grant ID')} spellCheck={false} />
          {touched && !ok && <span role="alert" style={{ fontSize: 11, color: 'var(--danger, #b42318)' }}>{t('ID grantu musí být UUID.', 'The grant ID must be a UUID.')}</span>}
        </label>
        <button type="submit" className="btn btn-primary" style={{ marginTop: 12 }}>{t('Pokračovat', 'Continue')}</button>
      </form>
    </div>
  )
}
