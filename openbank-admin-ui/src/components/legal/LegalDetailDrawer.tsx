// SPDX-License-Identifier: Apache-2.0

'use client'

import type { ReactNode } from 'react'
import { X } from 'lucide-react'
import { Drawer } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'

export function LegalDetailDrawer({ title, description, busy, onClose, children }: {
  title: string
  description: string
  busy: boolean
  onClose: () => void
  children: ReactNode
}) {
  const { t } = useLanguage()

  return <Drawer title={title} description={description} width={640} onClose={() => {
    if (!busy) onClose()
  }}>
    <div className="flex items-start justify-between gap-4 border-b border-[var(--border)] p-5 sm:px-6">
      <div className="min-w-0">
        <p className="mb-1 text-sm font-medium tone-text-neutral">{description}</p>
        <h2 className="break-words text-xl font-semibold">{title}</h2>
      </div>
      <button type="button" className="btn btn-ghost shrink-0" disabled={busy} onClick={onClose}
        aria-label={t('Zavřít detail', 'Close details')} data-drawer-initial-focus>
        <X aria-hidden="true" size={20} />
      </button>
    </div>
    <div className="grid gap-5 p-5 sm:px-6">{children}</div>
  </Drawer>
}
