// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { FilePlus } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { PageHeader } from '@/components/ui'
import { ApprovalNote, ProposeGrantForm } from '@/components/markets/GrantForms'
import { useLanguage } from '@/lib/i18n/LanguageContext'

export default function NewMarketGrantPage() {
  return (
    <AuthGuard permission="markets:grant:propose">
      <NewMarketGrant />
    </AuthGuard>
  )
}

function NewMarketGrant() {
  const { t } = useLanguage()
  return (
    <div>
      <PageHeader
        title={t('Navrhnout grant trhu', 'Propose market grant')}
        subtitle={t('Návrh pasportového grantu; připouští obchody až po schválení jinou osobou.', 'A passport grant proposal; it admits business only after another person approves it.')}
        icon={<FilePlus size={20} aria-hidden="true" />}
      />
      <ApprovalNote />
      <ProposeGrantForm />
    </div>
  )
}
