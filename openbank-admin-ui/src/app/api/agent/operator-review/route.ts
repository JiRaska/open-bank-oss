// SPDX-License-Identifier: Apache-2.0
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { boundedBody, sameOrigin } from '@/lib/agent/actions/origin'
import { ActionError, dispatchAction } from '@/lib/agent/actions/dispatcher'

export const dynamic = 'force-dynamic'

// D3. This endpoint is private to the operator console. It has no MCP descriptor.
// It accepts only the ticket from a staff preview and its exact original operation.
export async function POST(req: NextRequest) {
  const reply = (status: number, body: unknown) =>
    NextResponse.json(body, { status, headers: { 'Cache-Control': 'private, no-store' } })
  if (process.env.OBO_MCP_ENABLED !== 'true') return reply(404, { error: 'disabled' })
  if (!sameOrigin(req) || req.headers.get('x-openbank-review') !== 'human'
    || req.headers.get('content-type')?.split(';')[0].trim() !== 'application/json') {
    return reply(403, { error: 'forbidden' })
  }
  try {
    const user = (await auth())?.user
    if (!user?.id || !user.accessToken || user.error) return reply(401, { error: 'unauthenticated' })
    const body = await boundedBody(req)
    const inspect = body?.inspect === true && Object.hasOwn(body, 'arguments') && Object.keys(body).length === 4
    const commit = body?.confirmed === true && typeof body.challenge === 'string'
      && Object.hasOwn(body, 'arguments')
      && (Object.keys(body).length === 5 || (Object.keys(body).length === 6 && typeof body.confirmation === 'string'))
    if (!body || typeof body.name !== 'string' || typeof body.ticket !== 'string' || !(inspect || commit)) {
      return reply(400, { error: 'review_required' })
    }
    const result = await dispatchAction(req, {
      ...user, id: user.id, roles: user.roles ?? [], accessToken: user.accessToken,
    }, body, inspect ? 'inspect' : 'commit')
    return reply(200, result)
  } catch (error) {
    if (error instanceof ActionError) return reply(error.status, { error: error.message })
    return reply(502, { error: 'outcome_unknown' })
  }
}
