// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// "Ask the guide" for /docs/markets (#16327 slice U7a). Reuses the compliance-ask contract
// (src/app/api/compliance/ask/route.ts): the question goes to agent-service's governed chat, which
// runs as the `ui-assistant` charter (ADR-0031), with tool execution disabled and the server's
// acknowledgement of that required. The model may only answer with passage tokens from the
// grounding corpus or [[none]]; the response carries those passages verbatim, never model prose.
// See src/lib/docs/marketsAsk.ts for why each guardrail is a property of the code.
//
// This route exposes no tool and writes nothing. Write intents are refused before any model call.

import { createHash } from 'node:crypto'
import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission, ROLES } from '@/lib/auth/roles'
import { loadMarketsFacts } from '@/lib/docs/marketsEvidence'
import { loadMarketsGrounding } from '@/lib/docs/marketsGroundingServer'
import { buildGroundingContext, citedPassages, classifyIntent, parseGroundedSelection } from '@/lib/docs/marketsAsk'

export const dynamic = 'force-dynamic'

const MAX_QUESTION = 1000
const AGENT_ID = 'ui-assistant'

function agentBase(): string {
  if (process.env.SERVICES_HOST === 'container') return 'http://openbank-agent-service:8109'
  return process.env.AGENT_SERVICE_URL?.replace(/\/mcp$/, '') ?? 'http://localhost:8109'
}

/**
 * BFF-side audit line (ADR-0031 D5). agent-service records the model call itself
 * (AI_AGENT, model_call, prompt_hash); this records what the page did with it. Question text is
 * not logged, only its hash, so operator input never lands in logs verbatim.
 */
function audit(record: { outcome: string; promptHash: string; model?: string; sources?: string[]; actor?: string }) {
  console.info(JSON.stringify({
    event: 'markets.ask', actor_type: 'AI_AGENT', agent_id: AGENT_ID, on_behalf_of: record.actor ?? null,
    model: record.model ?? null, prompt_hash: record.promptHash, sources: record.sources ?? [], outcome: record.outcome,
  }))
}

export async function POST(request: Request) {
  const session = await auth()
  const accessToken = session?.user?.accessToken
  if (!accessToken) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  // The route guard already requires this; checked again so a guard regression cannot open it.
  if (!hasPermission(session.user?.roles ?? [], 'docs:view')) return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  // docs:view includes VIEWER, and a demo session also carries ROLE_VIEWER. Keep the
  // markets guide readable, but do not let ROLE_DEMO spend an agent-service chat turn.
  if ((session.user?.roles ?? []).includes(ROLES.DEMO)) return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  const actor = (session.user as { id?: string } | undefined)?.id

  let question: unknown
  try {
    question = ((await request.json()) as { question?: unknown }).question
  } catch {
    return NextResponse.json({ error: 'invalid_json' }, { status: 400 })
  }
  if (typeof question !== 'string' || !question.trim() || question.length > MAX_QUESTION) {
    return NextResponse.json({ error: 'question must be a non-empty string of at most 1000 characters' }, { status: 400 })
  }
  const q = question.trim()

  const refusal = classifyIntent(q)
  if (refusal) {
    audit({ outcome: `refused_${refusal}`, promptHash: createHash('sha256').update(q).digest('hex'), actor })
    return NextResponse.json({ refused: refusal })
  }

  const [grounding, facts] = await Promise.all([loadMarketsGrounding(), loadMarketsFacts()])
  if (!grounding) return NextResponse.json({ error: 'grounding_unavailable' }, { status: 503 })

  const context = buildGroundingContext(grounding, facts)
  const promptHash = createHash('sha256').update(context).update('\n').update(q).digest('hex')

  let reply = ''
  let model: string | undefined
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), 30000)
  try {
    const res = await fetch(`${agentBase()}/agent/chat`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${accessToken}` },
      body: JSON.stringify({ messages: [{ role: 'user', content: q }], context, allowTools: false }),
      signal: ctrl.signal,
      cache: 'no-store',
    })
    if (!res.ok) {
      audit({ outcome: 'agent_unreachable', promptHash, actor })
      return NextResponse.json({ error: 'agent_unreachable' }, { status: 502 })
    }
    const body = (await res.json()) as { reply?: unknown; toolsRestricted?: unknown; model?: unknown }
    if (body.toolsRestricted !== true) {
      audit({ outcome: 'tools_not_restricted', promptHash, actor })
      return NextResponse.json({ error: 'tools_not_restricted' }, { status: 502 })
    }
    reply = String(body.reply ?? '')
    model = typeof body.model === 'string' ? body.model : undefined
  } catch {
    audit({ outcome: 'agent_unreachable', promptHash, actor })
    return NextResponse.json({ error: 'agent_unreachable' }, { status: 502 })
  } finally {
    clearTimeout(timer)
  }

  const selection = parseGroundedSelection(reply, grounding, facts)
  if (!selection.ok) {
    audit({ outcome: 'void_reply', promptHash, model, actor })
    return NextResponse.json({ error: 'not_tokens_only' }, { status: 422 })
  }
  if (selection.none) {
    audit({ outcome: 'not_in_grounding', promptHash, model, actor })
    return NextResponse.json({ notInGrounding: true, model: model ?? null })
  }
  const citations = citedPassages(grounding, facts, selection.selected)
  audit({ outcome: 'answered', promptHash, model, sources: selection.selected, actor })
  return NextResponse.json({ citations, model: model ?? null, aiGenerated: true })
}
