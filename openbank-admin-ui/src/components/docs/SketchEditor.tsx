// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import '@/lib/docs/excalidrawAssets'
import '@excalidraw/excalidraw/index.css'
import { useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import { CaptureUpdateAction, convertToExcalidrawElements, Excalidraw, getSceneVersion, MainMenu } from '@excalidraw/excalidraw'
import type { ExcalidrawImperativeAPI } from '@excalidraw/excalidraw/types'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import styles from './SketchEditor.module.css'

const SKETCH_FONT = '20px Excalifont'

/** Replaces the (empty) scene of a mounted editor with an editable copy of the diagram. */
async function loadDiagram(api: ExcalidrawImperativeAPI, source: string): Promise<void> {
  const { parseMermaidToExcalidraw } = await import('@excalidraw/mermaid-to-excalidraw')
  const { elements, files } = await parseMermaidToExcalidraw(source)
  // Text boxes are sized when the elements are created. Measuring before the font arrives uses a
  // narrower fallback and clips every label. The editor registers the font when it mounts.
  await document.fonts.load(SKETCH_FONT, source)
  const scene = convertToExcalidrawElements(elements)
  if (files) api.addFiles(Object.values(files))
  api.updateScene({ elements: scene, captureUpdate: CaptureUpdateAction.NEVER })
  api.scrollToContent(scene, { fitToViewport: true, viewportZoomFactor: 0.85, animate: false })
}

/**
 * Full-screen sketch editor. Nothing is persisted or sent anywhere: the drawing lives in this
 * component until it is closed, and leaves it only through the operator's own file export.
 */
export default function SketchEditor({ source, onClose }: { source: string; onClose: () => void }) {
  const { language, t } = useLanguage()
  const [api, setApi] = useState<ExcalidrawImperativeAPI | null>(null)
  const [status, setStatus] = useState<'loading' | 'ready' | 'failed'>('loading')
  const closeButton = useRef<HTMLButtonElement>(null)
  const touched = useRef(false)
  const interacted = useRef(false)
  const lastVersion = useRef(0)

  useEffect(() => {
    if (!api) return
    let cancelled = false
    loadDiagram(api, source)
      .then(() => { if (!cancelled) setStatus('ready') })
      .catch(() => { if (!cancelled) setStatus('failed') })
    return () => { cancelled = true }
  }, [api, source])

  useEffect(() => {
    closeButton.current?.focus()
    const overflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    return () => { document.body.style.overflow = overflow }
  }, [])

  const close = () => {
    const question = t('Náčrt se neukládá. Zavřít a zahodit změny?', 'The sketch is not saved. Close and discard changes?')
    if (touched.current && !window.confirm(question)) return
    onClose()
  }

  const title = t('Náčrt diagramu', 'Diagram sketch')
  return createPortal(
    // Same z-index as the agent dock and Excalidraw's own modals: later in the document wins, so
    // this covers the dock and stays under the modals, which are mounted on document.body on demand.
    <div
      role="dialog"
      aria-modal="true"
      aria-label={title}
      aria-busy={status === 'loading'}
      style={{ position: 'fixed', inset: 0, zIndex: 1000, display: 'flex', flexDirection: 'column', background: 'var(--surface, #fff)' }}
    >
      <div style={{ display: 'flex', alignItems: 'center', gap: '12px', padding: '10px 16px', borderBottom: '1px solid var(--border, #e5e7eb)' }}>
        <strong>{title}</strong>
        <span style={{ flex: 1, fontSize: '13px', color: 'var(--text-secondary)' }}>
          {status === 'loading' ? t('Převádím diagram…', 'Converting diagram…') : t('Pracovní kopie. Nikam se neukládá, výsledek si exportujte z menu.', 'Working copy. It is not saved anywhere; export the result from the menu.')}
        </span>
        <button ref={closeButton} type="button" className="btn btn-secondary btn-sm" onClick={close}>
          {t('Zavřít', 'Close')}
        </button>
      </div>
      <div
        className={styles.canvas}
        onPointerDownCapture={() => { interacted.current = true }}
        onKeyDownCapture={() => { interacted.current = true }}
      >
        {status === 'failed' ? (
          <p role="status" style={{ padding: '24px' }}>
            {t('Tento diagram zatím nejde převést na náčrt.', 'This diagram cannot be converted to a sketch yet.')}
          </p>
        ) : (
          <Excalidraw
            excalidrawAPI={setApi}
            langCode={language === 'cs' ? 'cs-CZ' : 'en'}
            aiEnabled={false}
            validateEmbeddable={false}
            onChange={elements => {
              const version = getSceneVersion(elements)
              // Loading and font measurement bump the version too; only count changes that
              // follow the operator's own input.
              if (interacted.current && version !== lastVersion.current) touched.current = true
              lastVersion.current = version
            }}
          >
            {/* Replaces the default menu, which links to external sites. */}
            <MainMenu>
              <MainMenu.DefaultItems.LoadScene />
              <MainMenu.DefaultItems.Export />
              <MainMenu.DefaultItems.SaveAsImage />
              <MainMenu.DefaultItems.ClearCanvas />
              <MainMenu.Separator />
              <MainMenu.DefaultItems.ToggleTheme />
              <MainMenu.DefaultItems.ChangeCanvasBackground />
            </MainMenu>
          </Excalidraw>
        )}
      </div>
    </div>,
    document.body,
  )
}
