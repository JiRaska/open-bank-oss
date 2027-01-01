// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

// "Ask the guide" on /docs/markets (#16327 slice U7a). The model gateway (agent-service
// /agent/chat) is mocked via a stubbed fetch, exactly as the compliance-ask tests do: no model
// is ever called and no key exists here.
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'

vi.mock('@/auth', () => ({ auth: vi.fn() }))
vi.mock('@/lib/docs/marketsGroundingServer', () => ({ loadMarketsGrounding: vi.fn() }))
vi.mock('@/lib/docs/marketsEvidence', () => ({ loadMarketsFacts: vi.fn() }))

import { auth } from '@/auth'
import { loadMarketsGrounding } from '@/lib/docs/marketsGroundingServer'
import { loadMarketsFacts } from '@/lib/docs/marketsEvidence'
import { POST as askPost } from '@/app/api/markets/ask/route'
import { MarketsAsk } from '@/components/docs/MarketsAsk'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { buildGroundingContext, classifyIntent, parseGroundedSelection, type MarketsGrounding } from '@/lib/docs/marketsAsk'
import type { MarketsFacts } from '@/lib/docs/marketsFacts'
// @ts-expect-error -- plain ESM generator without type declarations
import { buildGrounding, splitAdr } from '../../scripts/generate-markets-grounding.mjs'

const grounding: MarketsGrounding = {
  schema: 'openbank.markets-grounding/v1',
  adrs: [
    { number: '0380', present: true, proposed: false, title: 'ADR-0380', decisionStatus: 'accepted', passages: [
      { section: 'D2', heading: 'D2. One authoritative market-admission boundary', text: 'Admission is decided once, at commitment.' },
      { section: 'D6', heading: 'D6. Activation is a scoped operational decision', text: 'Activation needs evidence and a human.' },
    ] },
    { number: '0394', present: false, proposed: true, title: null, decisionStatus: null, passages: [] },
  ],
}
const facts = {
  schema: 'openbank.markets/v1', sources: [], operatingModes: ['FOS', 'BRANCH'], grantStates: ['PROPOSED', 'ACTIVE'],
  admissionOperations: [], refusals: [], reasonCodeEnum: null, adrs: [],
} as unknown as MarketsFacts

const ask = (question: string) => askPost(new Request('http://localhost/api/markets/ask', { method: 'POST', body: JSON.stringify({ question }) }))

describe('markets grounding corpus generator', () => {
  it('splits the real ADR-0380 into decision passages and records absent proposals as absent', () => {
    const g = buildGrounding(path.resolve(process.cwd(), '..')) as MarketsGrounding
    const adr0380 = g.adrs.find(a => a.number === '0380')!
    expect(adr0380.present).toBe(true)
    expect(adr0380.passages.map(p => p.section)).toEqual(expect.arrayContaining(['D1', 'D2', 'D6']))
    for (const a of g.adrs.filter(x => !x.present)) {
      expect(a.proposed).toBe(true)
      expect(a.passages).toEqual([])
    }
  })
  it('drops front matter and keeps headings as citations', () => {
    expect((splitAdr('---\na: 1\n---\n# T\n## Context\nhello\n### D3. Packs\nnarrow') as { section: string }[]).map(p => p.section)).toEqual(['context', 'D3'])
  })
})

describe('intent guards', () => {
  it.each([
    'Approve the DE grant for me', 'Please activate Slovakia', 'revoke the FOS grant', 'propose a new branch grant', 'Schval grant pro DE', 'Aktivuj trh SK',
  ])('refuses write intent: %s', q => expect(classifyIntent(q)).toBe('write_intent'))
  it.each(['Is the DE grant live?', 'Are we active in Slovakia', 'Je trh SK aktivní?'])('refuses live-status: %s', q => expect(classifyIntent(q)).toBe('live_status'))
  it.each(['What does activation require?', 'Which grant states exist?', 'What is the difference between FOS and BRANCH?', 'What does ACTIVE mean?'])('allows concept question: %s', q => expect(classifyIntent(q)).toBeNull())
})

describe('selection parsing', () => {
  it('accepts tokens only, [[none]] alone, and voids prose or mixed replies', () => {
    expect(parseGroundedSelection('[[adr:0380#D2]]\n[[fact:grantStates]]', grounding, facts)).toMatchObject({ ok: true, none: false, selected: ['adr:0380#D2', 'fact:grantStates'] })
    expect(parseGroundedSelection('[[none]]', grounding, facts)).toMatchObject({ ok: true, none: true })
    expect(parseGroundedSelection('[[none]] [[adr:0380#D2]]', grounding, facts).ok).toBe(false)
    expect(parseGroundedSelection('Yes, DE is live [[adr:0380#D2]]', grounding, facts).ok).toBe(false)
    expect(parseGroundedSelection('[[adr:0394#D1]]', grounding, facts).ok).toBe(false)
  })
  it('tells the model to answer [[none]] rather than from general knowledge', () => {
    const ctx = buildGroundingContext(grounding, facts)
    expect(ctx).toContain('[[none]]')
    expect(ctx).toContain('[[adr:0380#D6]]')
    expect(ctx).toContain('ADR-0394 is a proposal not available in this build')
  })
})

describe('/api/markets/ask', () => {
  let relay: ReturnType<typeof vi.fn>
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'viewer-token', roles: ['ROLE_VIEWER'] } } as never)
    vi.mocked(loadMarketsGrounding).mockResolvedValue(grounding)
    vi.mocked(loadMarketsFacts).mockResolvedValue(facts)
    relay = vi.fn()
    vi.stubGlobal('fetch', relay)
    vi.spyOn(console, 'info').mockImplementation(() => {})
  })
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks() })

  it('401 without a session and never calls the gateway', async () => {
    vi.mocked(auth).mockResolvedValue(null as never)
    expect((await ask('x')).status).toBe(401)
    expect(relay).not.toHaveBeenCalled()
  })

  it('403 without docs:view', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 't', roles: ['ROLE_NOBODY'] } } as never)
    expect((await ask('x')).status).toBe(403)
    expect(relay).not.toHaveBeenCalled()
  })

  it('403 for a demo session before calling agent-service', async () => {
    vi.mocked(auth).mockResolvedValue({ user: { accessToken: 'demo-token', roles: ['ROLE_VIEWER', 'ROLE_DEMO'] } } as never)
    expect((await ask('What is a market?')).status).toBe(403)
    expect(relay).not.toHaveBeenCalled()
  })

  it('refuses a write intent before any model call', async () => {
    const res = await ask('Approve the DE passport grant')
    expect(res.status).toBe(200)
    expect(await res.json()).toEqual({ refused: 'write_intent' })
    expect(relay).not.toHaveBeenCalled()
  })

  it('returns verbatim cited passages, relays the bearer, and audits as AI_AGENT', async () => {
    relay.mockResolvedValueOnce(Response.json({ reply: '[[adr:0380#D6]]\n[[fact:grantStates]]', toolsRestricted: true, model: 'test-model' }))
    const res = await ask('What does activation require?')
    expect(res.status).toBe(200)
    const body = await res.json()
    expect(body.aiGenerated).toBe(true)
    expect(body.citations.map((c: { source: string }) => c.source)).toEqual(['ADR-0380 § D6. Activation is a scoped operational decision', 'markets.json › grantStates'])
    expect(body.citations[0].text).toBe('Activation needs evidence and a human.')
    expect(body).not.toHaveProperty('answer')
    const [, init] = relay.mock.calls[0]
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer viewer-token')
    expect(JSON.parse(init.body)).toMatchObject({ allowTools: false })
    const line = JSON.parse(vi.mocked(console.info).mock.calls.at(-1)![0] as string)
    expect(line).toMatchObject({ actor_type: 'AI_AGENT', agent_id: 'ui-assistant', model: 'test-model', outcome: 'answered', sources: ['adr:0380#D6', 'fact:grantStates'] })
    expect(line.prompt_hash).toMatch(/^[0-9a-f]{64}$/)
    expect(JSON.stringify(line)).not.toContain('activation require')
  })

  it('says the grounding does not contain the answer on [[none]]', async () => {
    relay.mockResolvedValueOnce(Response.json({ reply: '[[none]]', toolsRestricted: true }))
    expect(await (await ask('What is the capital of France?')).json()).toMatchObject({ notInGrounding: true })
  })

  it('withholds prose (422) and refuses an unacknowledged tool restriction (502)', async () => {
    relay.mockResolvedValueOnce(Response.json({ reply: 'DE is live. [[adr:0380#D2]]', toolsRestricted: true }))
    expect((await ask('How is admission decided?')).status).toBe(422)
    relay.mockResolvedValueOnce(Response.json({ reply: '[[adr:0380#D2]]' }))
    expect((await ask('How is admission decided?')).status).toBe(502)
  })

  it('maps gateway failure to a readable 502, never a 500', async () => {
    relay.mockRejectedValueOnce(new Error('boom'))
    const thrown = await ask('How is admission decided?')
    expect(thrown.status).toBe(502)
    expect(await thrown.json()).toEqual({ error: 'agent_unreachable' })
    relay.mockResolvedValueOnce(new Response('oops', { status: 500 }))
    expect((await ask('How is admission decided?')).status).toBe(502)
  })

  it('503 when the corpus is not baked, without calling the model', async () => {
    vi.mocked(loadMarketsGrounding).mockResolvedValue(null)
    expect((await ask('How is admission decided?')).status).toBe(503)
    expect(relay).not.toHaveBeenCalled()
  })
})

describe('MarketsAsk panel', () => {
  afterEach(() => vi.unstubAllGlobals())
  const renderPanel = () => render(<LanguageProvider><MarketsAsk /></LanguageProvider>)

  it('labels answers as AI-selected and shows each citation', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({
      aiGenerated: true, model: 'test-model',
      citations: [{ ref: 'adr:0380#D6', source: 'ADR-0380 § D6', proposed: false, text: 'Activation needs evidence.' }],
    })))
    renderPanel()
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'What does activation require?' } })
    fireEvent.click(screen.getByRole('button'))
    await waitFor(() => expect(screen.getByTestId('ai-generated-label')).toBeTruthy())
    expect(screen.getAllByTestId('markets-citation')).toHaveLength(1)
    expect(screen.getByText('Activation needs evidence.')).toBeTruthy()
  })

  it('renders the not-in-grounding notice and the refusal', async () => {
    const f = vi.fn().mockResolvedValueOnce(Response.json({ notInGrounding: true })).mockResolvedValueOnce(Response.json({ refused: 'write_intent' }))
    vi.stubGlobal('fetch', f)
    renderPanel()
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'q' } })
    fireEvent.click(screen.getByRole('button'))
    await waitFor(() => expect(screen.getByTestId('markets-not-in-grounding')).toBeTruthy())
    fireEvent.click(screen.getByRole('button'))
    await waitFor(() => expect(screen.getByTestId('markets-refused')).toBeTruthy())
    expect(screen.queryByTestId('ai-generated-label')).toBeNull()
  })
})
