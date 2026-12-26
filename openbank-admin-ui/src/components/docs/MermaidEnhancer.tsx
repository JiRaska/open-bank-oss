// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useEffect, useRef, useState } from 'react'
import { createPortal } from 'react-dom'
import DOMPurify from 'dompurify'
import { getMermaid } from '@/lib/docs/mermaidClient'
import { SketchButton } from '@/components/docs/SketchButton'

// Tiny client-side enhancer. Wraps server-rendered markdown content and,
// after mount, scans for the `<pre data-mermaid>` placeholders the
// server-side MarkdownView emits, and replaces each with a rendered SVG.
//
// Mermaid is the only piece of the docs pipeline that genuinely needs the
// browser (it manipulates DOM/SVG). Keeping it isolated here means a bug
// in mermaid loading can never crash the page — at worst the diagram
// source stays visible.
function escapeHtml(s: string): string {
  return s.replace(/[<>&]/g, c => ({ '<': '&lt;', '>': '&gt;', '&': '&amp;' }[c] ?? c))
}

export function MermaidEnhancer({ children, contentKey }: { children: React.ReactNode; contentKey: string }) {
  const ref = useRef<HTMLDivElement>(null)
  // One entry per rendered diagram: the DOM node the sketch button is portalled into.
  const [diagrams, setDiagrams] = useState<{ id: string; host: HTMLElement; source: string }[]>([])

  useEffect(() => {
    if (!ref.current) return
    const blocks = ref.current.querySelectorAll('pre[data-mermaid]')
    if (blocks.length === 0) return

    let cancelled = false
    void (async () => {
      try {
        const m = await getMermaid()
        if (cancelled) return
        for (let i = 0; i < blocks.length; i++) {
          const block = blocks[i] as HTMLPreElement
          const src = block.getAttribute('data-mermaid-src') ?? ''
          const id = `mermaid-${contentKey}-${i}-${Math.floor(Math.random() * 1e6)}`
          try {
            const { svg } = await m.render(id, src)
            const wrap = document.createElement('div')
            wrap.className = 'mermaid-svg'
            // Defense in depth: MERMAID_CONFIG's htmlLabels:false already keeps
            // diagram source out of the label markup, but sanitize before
            // innerHTML anyway so a crafted diagram can't smuggle a
            // <script>/event-handler payload into the page.
            wrap.innerHTML = DOMPurify.sanitize(svg, { USE_PROFILES: { svg: true, svgFilters: true } })
            const host = document.createElement('div')
            wrap.append(host)
            block.replaceWith(wrap)
            setDiagrams(current => [...current, { id, host, source: src }])
          } catch (err) {
            const msg = err instanceof Error ? err.message : String(err)
            const wrap = document.createElement('div')
            wrap.className = 'mermaid-error'
            wrap.setAttribute('style',
              'padding:10px;border:1px solid #ef4444;background:#fef2f2;color:#991b1b;border-radius:6px;font-family:JetBrains Mono,monospace;font-size:12px;white-space:pre-wrap;')
            wrap.innerHTML = `Mermaid render failed: ${escapeHtml(msg)}<br/><br/>${escapeHtml(src)}`
            block.replaceWith(wrap)
          }
        }
      } catch {
        // mermaid load failed — leave the source visible in <pre data-mermaid>
      }
    })()
    return () => {
      cancelled = true
      setDiagrams([])
    }
  }, [contentKey])

  return (
    <>
      <div ref={ref}>{children}</div>
      {diagrams.map(({ id, host, source }) => createPortal(<SketchButton source={source} />, host, id))}
    </>
  )
}
