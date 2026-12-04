// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Minimal grant page: only the id and a revoke form. No record is fetched (no GET endpoint yet).

'use client'

import { use } from 'react'
import { Globe } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { PageHeader } from '@/components/ui'
import { ApprovalNote, RevokeGrantForm } from '@/components/markets/GrantForms'
import { useLanguage } from '@/lib/i18n/LanguageContext'

export default function MarketGrantPage({ params }: { params: Promise<{ grantId: string }> }) {
  const { grantId } = use(params)
  return (
    <AuthGuard permission="markets:grant:revoke">
      <MarketGrant grantId={decodeURIComponent(grantId)} />
    </AuthGuard>
  )
}

function MarketGrant({ grantId }: { grantId: string }) {
  const { t } = useLanguage()
  return (
    <div>
      <PageHeader
        title={t('Grant trhu', 'Market grant')}
        subtitle={grantId}
        icon={<Globe size={20} aria-hidden="true" />}
      />
      <ApprovalNote />
      <RevokeGrantForm grantId={grantId} />
    </div>
  )
}
