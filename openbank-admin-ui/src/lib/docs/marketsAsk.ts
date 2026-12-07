// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// "Ask the guide" on /docs/markets (#16327 slice U7a). Same contract as the compliance trace
// assistant (ADR-0379 phase 3): the model writes no prose that reaches the reader. It may only
// answer with tokens naming passages of the grounding corpus (ADR sections baked by
// scripts/generate-markets-grounding.mjs, and markets.json fields), or [[none]] when the corpus
// does not answer the question. The page shows the passages verbatim, each with its citation.
//
// Consequences that are properties of the code, not of a prompt:
//   - every shown answer is cited, because a passage IS its citation;
//   - nothing from general knowledge can be shown, because only corpus text renders;
//   - no grant or market can be called "live": the corpus holds rules, not runtime state;
//   - write intents (approve, activate, revoke, propose, submit) are refused BEFORE the model is
//     called and pointed at the human UI (ADR-0031 human in the loop, ADR-0380 D6).

import type { MarketsFacts } from './marketsFacts'

export interface GroundingPassage { section: string; heading: string; text: string }
export interface GroundingAdr {
  number: string
  present: boolean
  proposed: boolean
  title: string | null
  decisionStatus: string | null
  passages: GroundingPassage[]
}
export interface MarketsGrounding { schema: string; adrs: GroundingAdr[] }

export function isMarketsGrounding(value: unknown): value is MarketsGrounding {
  const v = value as MarketsGrounding
  return !!v && v.schema === 'openbank.markets-grounding/v1' && Array.isArray(v.adrs)
    && v.adrs.every(a => typeof a.number === 'string' && Array.isArray(a.passages))
}

export const FACT_FIELDS = ['operatingModes', 'grantStates', 'admissionOperations', 'refusals', 'reasonCodeEnum'] as const
type FactField = typeof FACT_FIELDS[number]
const FACT_LABEL: Record<FactField, string> = {
  operatingModes: 'Operating modes declared by the passport contract (OpenAPI, event schema and PassportMode agree)',
  grantStates: 'Lifecycle states of a passport grant (passport-grant-changed-v1 event schema)',
  admissionOperations: 'Operations the market-admission check accepts, per scope',
  refusals: 'How an admission refusal appears on the wire (409 responses on passport operations)',
  reasonCodeEnum: 'Declared enum of admission refusal reason codes (null = none declared)',
}

export const MAX_CITED = 6
const MAX_EXCERPT_FOR_MODEL = 280

// ── Intent guards (run before any model call) ─────────────────────────────────────────────────

const WRITE_INTENT = new RegExp([
  // English imperative / request forms
  String.raw`\b(approve|activate|deactivate|revoke|suspend|reinstate|propose|submit|publish|sign[- ]?off|certify)\b`,
  // Czech stems (schvál-, aktivuj-, deaktivuj-, odvolej-/odvolat, pozastav-, navrhn-, odešli/odeslat, povol-, zakaž-, publikuj-, certifikuj-)
  String.raw`(schv[aá]l|aktivuj|aktivovat|deaktivuj|odvolej|odvolat|odeber|pozastav|navrhni|navrhnout|ode[sš]li|odeslat|podej|podat|povol|zaka[zž]|publikuj|certifikuj)`,
].join('|'), 'i')

/** Questions about the meaning of a word ("what does activate mean") stay allowed. */
const DEFINITIONAL = /\b(what (is|does|are)|meaning of|define|explain|how does|why)\b|co znamen|co je|vysvětli|jak funguje|proč/i

const LIVE_STATUS = new RegExp([
  String.raw`\b(is|are)\b[^?]{0,80}\b(live|active|enabled|activated|running|in force)\b`,
  String.raw`\b(currently|right now|today)\b[^?]{0,60}\b(live|active|granted|allowed)\b`,
  String.raw`(je|jsou)[^?]{0,80}(aktivn|živ|spuštěn|povolen)`,
  String.raw`(aktuálně|právě teď|dnes)[^?]{0,60}(aktivn|povolen|udělen)`,
].join('|'), 'i')

export type Refusal = 'write_intent' | 'live_status'

export function classifyIntent(question: string): Refusal | null {
  const q = question.normalize('NFKC')
  if (WRITE_INTENT.test(q) && !DEFINITIONAL.test(q)) return 'write_intent'
  if (LIVE_STATUS.test(q) && !/\b(mean|meaning)\b|znamen/i.test(q)) return 'live_status'
  return null
}

// ── Selection context and parsing ─────────────────────────────────────────────────────────────

const TOKEN = /\[\[(adr:\d{4}#[A-Za-z0-9-]{1,64}|fact:[A-Za-z]{1,40}|none)\]\]/g

export function buildGroundingContext(grounding: MarketsGrounding, facts: MarketsFacts | null): string {
  const lines = [
    'You answer questions about the markets and distribution guide by pointing at passages below.',
    `Reply with ONLY the tokens of the passages that answer the question, one per line, at most ${MAX_CITED}, most relevant first.`,
    'If no passage answers it, reply with exactly [[none]]. Do not use general knowledge.',
    'Write no other text: no words, no punctuation, no explanation. Anything besides tokens makes the reply void.',
    '',
  ]
  for (const adr of grounding.adrs) {
    if (!adr.present) {
      lines.push(`(ADR-${adr.number} is a proposal not available in this build; it has no passages.)`)
      continue
    }
    for (const p of adr.passages) {
      const excerpt = p.text.replace(/\s+/g, ' ').slice(0, MAX_EXCERPT_FOR_MODEL)
      lines.push(`[[adr:${adr.number}#${p.section}]] ADR-${adr.number}${adr.proposed ? ' (PROPOSED)' : ''} § ${p.heading}: ${excerpt}`)
    }
  }
  if (facts) for (const f of FACT_FIELDS) lines.push(`[[fact:${f}]] markets.json ${f}: ${FACT_LABEL[f]}`)
  return lines.join('\n')
}

export interface GroundedSelection {
  ok: boolean
  /** The model said the corpus does not answer the question. */
  none: boolean
  selected: string[]
  unknown: string[]
  extraText: boolean
}

export function knownTokens(grounding: MarketsGrounding, facts: MarketsFacts | null): Set<string> {
  const known = new Set<string>()
  for (const adr of grounding.adrs) for (const p of adr.passages) known.add(`adr:${adr.number}#${p.section}`)
  if (facts) for (const f of FACT_FIELDS) known.add(`fact:${f}`)
  return known
}

export function parseGroundedSelection(reply: string, grounding: MarketsGrounding, facts: MarketsFacts | null): GroundedSelection {
  const known = knownTokens(grounding, facts)
  const selected: string[] = []
  const unknown: string[] = []
  let none = false
  for (const m of reply.matchAll(TOKEN)) {
    if (m[1] === 'none') { none = true; continue }
    if (!known.has(m[1])) { if (!unknown.includes(m[1])) unknown.push(m[1]) } else if (!selected.includes(m[1])) selected.push(m[1])
  }
  const extraText = /[^ \t\r\n,]/.test(reply.replace(TOKEN, ''))
  // [[none]] mixed with passages is contradictory: void, like any other malformed reply.
  const okNone = none && selected.length === 0 && unknown.length === 0 && !extraText
  return {
    ok: okNone || (!none && selected.length > 0 && unknown.length === 0 && !extraText),
    none: okNone,
    selected: selected.slice(0, MAX_CITED), unknown, extraText,
  }
}

export interface Citation {
  ref: string
  /** Human-readable source: "ADR-0380 § D2 ..." or "markets.json › operatingModes". */
  source: string
  proposed: boolean
  text: string
}

export function citedPassages(grounding: MarketsGrounding, facts: MarketsFacts | null, selected: string[]): Citation[] {
  return selected.map(ref => {
    if (ref.startsWith('fact:')) {
      const field = ref.slice(5) as FactField
      return { ref, source: `markets.json › ${field}`, proposed: false, text: `${FACT_LABEL[field]}:\n${JSON.stringify(facts?.[field] ?? null, null, 2)}` }
    }
    const [num, section] = ref.slice(4).split('#')
    const adr = grounding.adrs.find(a => a.number === num)!
    const p = adr.passages.find(x => x.section === section)!
    return { ref, source: `ADR-${num} § ${p.heading}`, proposed: adr.proposed, text: p.text }
  })
}
