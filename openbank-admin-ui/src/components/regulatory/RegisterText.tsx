// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useSession } from 'next-auth/react'
import { ShortId } from '@/components/ui/HumanReference'
import { principalNameFromToken } from '@/lib/auth/principal'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { statusLabel, stepLabel, subjectLabel, uncheckedLabel } from './registerLabels'
import type { UncheckedReturn } from './statutoryReturns'

/**
 * The ids a service may have recorded for the signed-in person: tax-reporting keeps the token
 * subject, FINREP and AML the Quarkus principal name. The display name is neither, and two people
 * can share one, so it is never compared.
 */
export function useOwnIds(): string[] {
  const { data: session } = useSession()
  return [session?.user?.id, principalNameFromToken(session?.user?.accessToken)].filter((v): v is string => Boolean(v))
}

/**
 * Who did a step. A subject is a UUID, and the platform has no staff directory to turn it into a name. So: "you" for the reader's own steps, a readable id
 * as it is, and a UUID shortened with the full value one click away.
 */
export function Actor({ value }: { value: string | null | undefined }) {
  const { t } = useLanguage()
  const own = useOwnIds()
  if (value && own.includes(value)) {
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

export function StepText({ kind, detail }: { kind: string; detail?: string | null }) {
  const { t } = useLanguage()
  const label = stepLabel(kind, detail)
  return <span title={kind}>{t(label.cs, label.en)}</span>
}

export function SubjectText({ id }: { id: string }) {
  const { t } = useLanguage()
  const label = subjectLabel(id)
  return label.cs === id ? <ShortId value={id} copyLabel={t('Kopírovat ID subjektu', 'Copy entity ID')} /> : <span title={id}>{t(label.cs, label.en)}</span>
}

/** The returns a deadline check could not judge, grouped by its reason; renders nothing when it judged all. */
export function UncheckedText({ items }: { items: UncheckedReturn[] }) {
  const { t } = useLanguage()
  const reasons = [...new Set(items.map(i => i.reason))]
  return <>{reasons.map(reason => {
    const label = uncheckedLabel(reason)
    const codes = items.filter(i => i.reason === reason).map(i => i.returnCode).join(', ')
    return <p key={reason}>{t('Nezačaté výkazy nelze zkontrolovat', 'Returns nobody has started cannot be checked')} ({t(label.cs, label.en)}): {codes}.</p>
  })}</>
}
