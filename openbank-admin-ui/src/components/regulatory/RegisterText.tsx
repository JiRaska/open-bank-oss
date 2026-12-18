// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useSession } from 'next-auth/react'
import { ShortId } from '@/components/ui/HumanReference'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { statusLabel, stepLabel } from './registerLabels'

/**
 * Who did a step. The services record the token subject, which for staff is a UUID, and the platform
 * has no staff directory to turn it into a name. So: "you" for the reader's own steps, a readable id
 * as it is, and a UUID shortened with the full value one click away.
 */
export function Actor({ value }: { value: string | null | undefined }) {
  const { t } = useLanguage()
  const { data: session } = useSession()
  if (value && (value === session?.user?.id || value === session?.user?.name)) {
    return <span title={value}>{t('Vy', 'You')}</span>
  }
  return <ShortId value={value} copyLabel={t('Kopírovat ID osoby', 'Copy person ID')} />
}

/** A status in words; the service's own code stays in the tooltip for support. */
export function StatusText({ status }: { status: string }) {
  const { t } = useLanguage()
  const label = statusLabel(status)
  return <span title={status}>{t(label.cs, label.en)}</span>
}

export function StepText({ kind }: { kind: string }) {
  const { t } = useLanguage()
  const label = stepLabel(kind)
  return <span title={kind}>{t(label.cs, label.en)}</span>
}
