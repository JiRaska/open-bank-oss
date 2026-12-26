// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useRef, useState } from 'react'
import dynamic from 'next/dynamic'
import { PencilRuler } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'

// Excalidraw touches `window` at import time and is large: load it only when a sketch is opened.
const SketchEditor = dynamic(() => import('./SketchEditor'), { ssr: false })

/** Opens a throwaway, editable copy of a Mermaid diagram. The documented diagram never changes. */
export function SketchButton({ source }: { source: string }) {
  const { t } = useLanguage()
  const [open, setOpen] = useState(false)
  const trigger = useRef<HTMLButtonElement>(null)

  return (
    <>
      <button
        ref={trigger}
        type="button"
        className="btn btn-secondary btn-sm"
        onClick={() => setOpen(true)}
        style={{ display: 'inline-flex', alignItems: 'center', gap: '6px', marginTop: '8px' }}
      >
        <PencilRuler size={14} aria-hidden="true" />
        {t('Otevřít jako náčrt', 'Open as sketch')}
      </button>
      {open && (
        <SketchEditor
          source={source}
          onClose={() => {
            setOpen(false)
            trigger.current?.focus()
          }}
        />
      )}
    </>
  )
}
