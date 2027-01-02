// SPDX-License-Identifier: Apache-2.0
import { NextRequest } from 'next/server'
import type { ActionContext } from './contract'

type Input = Record<string, unknown>

// Re-enter the existing handlers with the current session. Never accept a bearer,
// actor, origin, idempotency key, or a destination URL in tool arguments.
export function formRequest(ctx: ActionContext, path: string, method: 'GET' | 'POST' | 'PATCH' | 'DELETE', payload?: Input) {
  const headers = new Headers()
  const body = payload === undefined ? undefined : JSON.stringify(payload)
  if (method !== 'GET') {
    for (const header of ['origin', 'sec-fetch-site']) {
      const value = ctx.request.headers.get(header)
      if (value) headers.set(header, value)
    }
    headers.set('Idempotency-Key', ctx.requestId)
    if (body !== undefined) {
      headers.set('Content-Type', 'application/json')
      headers.set('Content-Length', String(new TextEncoder().encode(body).length))
    }
  }
  return new NextRequest(new URL(path, ctx.request.url), { method, headers, body, signal: ctx.signal })
}
