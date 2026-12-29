// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, it, expect } from 'vitest'
import DOMPurify from 'dompurify'
import mermaid from 'mermaid'
import { getMermaid } from '@/lib/docs/mermaidClient'
import { MERMAID_CONFIG } from '@/lib/docs/mermaidConfig'

// Mermaid 13 uses native SVG text. Keep checking the sanitized result because
// a label inside foreignObject disappears under the console's SVG profile.
// The exact sanitize config both renderers use.
const SANITIZE_CONFIG = { USE_PROFILES: { svg: true, svgFilters: true } } as const

const FLOWCHART = `flowchart TD
  A[Customer Edge] --> B[Ledger Service]
  B --> C[Outbox Dispatcher]`

function sanitize(svg: string): string {
  return DOMPurify.sanitize(svg, SANITIZE_CONFIG)
}

/** Visible text of the diagram's node labels, <style> excluded. */
function nodeLabelText(svg: string): string {
  const host = document.createElement('div')
  host.innerHTML = svg
  host.querySelectorAll('style').forEach(el => el.remove())
  return [...host.querySelectorAll('.nodes .node > text')]
    .map(n => {
      // SVG rows have visual line breaks but textContent concatenates them.
      // Join rows, not every nested tspan: inline styling must not split words.
      const rows = [...n.querySelectorAll(':scope > tspan[y]')]
      const text = rows.length ? rows.map(row => row.textContent ?? '').join(' ') : n.textContent ?? ''
      return text.replace(/\s+/g, ' ').trim()
    })
    .join(' | ')
}

async function render(id: string, config: object): Promise<string> {
  mermaid.initialize(config)
  const { svg } = await mermaid.render(id, FLOWCHART)
  return svg
}

/** See the note on the render below — this is a correctness test, not a latency one. */
const RENDER_TIMEOUT_MS = 30_000

describe('mermaid diagram labels survive DOMPurify', () => {
  it('renders node label text that survives sanitizing, with the shipped config', async () => {
    const renderer = await getMermaid()
    const { svg } = await renderer.render('t-shipped', FLOWCHART)

    // Mermaid used native <text>, not <foreignObject>.
    expect(svg).not.toContain('foreignObject')
    expect(svg).toContain('<text')

    // The label text is still there after the sanitizer runs — the actual bug.
    const clean = sanitize(svg)
    expect(nodeLabelText(clean)).toContain('Customer Edge')
    expect(nodeLabelText(clean)).toContain('Ledger Service')
    expect(nodeLabelText(clean)).toContain('Outbox Dispatcher')
    // A real mermaid render, not a stub — the slowest case in this file, and it
    // shares the vitest pool with 38 other files. It flaked on the 5 s default
    // for the same reason render-smoke's page mounts did (#2235); nothing here
    // asserts latency, so the timeout is generous on purpose.
  }, RENDER_TIMEOUT_MS)

  it('reads SVG line breaks without inventing spaces within words or missing text', () => {
    const label = (text: string) => `<svg><g class="nodes"><g class="node"><text>${text}</text></g></g></svg>`
    expect(nodeLabelText(sanitize(label(
      '<tspan y="16">Out<tspan>box</tspan></tspan><tspan y="32">Dispatcher</tspan>',
    )))).toBe('Outbox Dispatcher')
    expect(nodeLabelText(sanitize(label('<tspan>OutboxDispatcher</tspan>')))).toBe('OutboxDispatcher')
    expect(nodeLabelText(sanitize(label('<tspan y="16">Outbox</tspan>')))).not.toContain('Dispatcher')
  })

  it('keeps native SVG labels with the legacy flowchart override', async () => {
    const svg = await render('t-flowchart-only', {
      ...MERMAID_CONFIG,
      htmlLabels: undefined,
      flowchart: { useMaxWidth: true, htmlLabels: false },
    })
    expect(svg).not.toContain('foreignObject')
    expect(nodeLabelText(sanitize(svg))).toContain('Customer Edge')
  }, RENDER_TIMEOUT_MS)

  it('strips HTML labels while preserving native SVG labels', () => {
    const svg = '<svg><g class="nodes"><g class="node"><foreignObject><div>hidden</div></foreignObject>' +
      '<text>visible</text></g></g></svg>'
    const clean = sanitize(svg)
    expect(clean).not.toContain('foreignObject')
    expect(clean).not.toContain('hidden')
    expect(nodeLabelText(clean)).toBe('visible')
  })

  it('still strips a script smuggled through the diagram source', () => {
    const clean = sanitize('<svg><text>ok</text><script>alert(1)</script></svg>')
    expect(clean).not.toContain('<script')
    expect(clean).toContain('ok')
  })
})
