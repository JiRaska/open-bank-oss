// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Bakes the ONLY text the "Ask the guide" assistant on /docs/markets may point at
// (markets-grounding.json, #16327 slice U7a). The assistant writes no prose: it returns tokens
// naming passages of this corpus, and the page shows the passages verbatim. So this file is the
// whole of what it can "say".
//
//   - docs/adr/<n>-*.md for each ADR in GROUNDING_ADRS, split at its ## / ### headings
//
// ADR-0394 and ADR-0399 are open proposals and may be absent from the branch being built; an
// absent one is recorded `present: false` with no passages, so a question only it could answer
// gets "the guide does not contain this", never text from memory. Any other absence fails.
//
// Usage: node scripts/generate-markets-grounding.mjs [--repo <path>] [--out <file>]

import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const GROUNDING_ADRS = ['0152', '0337', '0352', '0380', '0394', '0399']
export const PROPOSED_ADRS = new Set(['0394', '0399'])
const MAX_PASSAGE = 2400

function fail(message) {
  throw new Error(`generate-markets-grounding: ${message}`)
}

/** Stable slug for a heading: `D2`-style decision ids keep their id, everything else is slugged. */
export function sectionId(heading) {
  const decision = /^(D\d+[a-z]?)\b/.exec(heading)
  if (decision) return decision[1]
  return heading.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 60) || 'section'
}

/** Splits an ADR body (front matter dropped) into heading-titled passages. */
export function splitAdr(markdown) {
  const body = markdown.replace(/^---\n[\s\S]*?\n---\n/, '')
  const passages = []
  let current = null
  const used = new Set()
  for (const line of body.split('\n')) {
    const h = /^(#{2,3})\s+(.+?)\s*$/.exec(line)
    if (h) {
      if (current) passages.push(current)
      let id = sectionId(h[2])
      for (let n = 2; used.has(id); n++) id = `${sectionId(h[2])}-${n}`
      used.add(id)
      current = { section: id, heading: h[2], text: '' }
      continue
    }
    if (current) current.text += `${line}\n`
  }
  if (current) passages.push(current)
  return passages
    .map(p => ({ ...p, text: p.text.trim().slice(0, MAX_PASSAGE) }))
    .filter(p => p.text.length > 0)
}

function statusOf(markdown) {
  const m = /^decision-status:\s*([a-z-]+)/m.exec(markdown)
  return m ? m[1] : null
}

export function buildGrounding(repo) {
  const dir = path.join(repo, 'docs/adr')
  if (!existsSync(dir)) fail(`docs/adr not found under ${repo}`)
  const files = readdirSync(dir)
  const adrs = GROUNDING_ADRS.map(number => {
    const file = files.find(f => f.startsWith(`${number}-`) && f.endsWith('.md'))
    if (!file) {
      if (!PROPOSED_ADRS.has(number)) fail(`ADR-${number} not found in docs/adr`)
      return { number, present: false, proposed: true, title: null, decisionStatus: null, passages: [] }
    }
    const markdown = readFileSync(path.join(dir, file), 'utf8')
    const title = /^#\s+(.+)$/m.exec(markdown)?.[1] ?? null
    const passages = splitAdr(markdown)
    if (passages.length === 0) fail(`ADR-${number} (${file}) has no sections`)
    return { number, present: true, proposed: PROPOSED_ADRS.has(number), title, decisionStatus: statusOf(markdown), file: `docs/adr/${file}`, passages }
  })
  return { schema: 'openbank.markets-grounding/v1', adrs }
}

function arg(name, fallback) {
  const i = process.argv.indexOf(name)
  return i > -1 && process.argv[i + 1] ? process.argv[i + 1] : fallback
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const repo = path.resolve(arg('--repo', path.join(process.cwd(), '..')))
  const out = path.resolve(arg('--out', path.join(process.cwd(), 'markets-grounding.json')))
  try {
    const payload = buildGrounding(repo)
    writeFileSync(out, `${JSON.stringify(payload, null, 2)}\n`, 'utf8')
    const n = payload.adrs.reduce((s, a) => s + a.passages.length, 0)
    console.log(`generate-markets-grounding: ${payload.adrs.filter(a => a.present).length}/${payload.adrs.length} ADR(s), ${n} passage(s) -> ${path.relative(process.cwd(), out)}`)
  } catch (err) {
    console.error(err instanceof Error ? err.message : String(err))
    process.exit(1)
  }
}
