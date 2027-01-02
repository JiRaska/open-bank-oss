// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { isDeepStrictEqual } from 'node:util'
import { auth } from '@/auth'
import { principalNameFromToken } from '@/lib/auth/principal'
import type { ActionContext } from './contract'

export function failure(status: number) {
  return Response.json({ error: 'approval_unavailable' }, { status })
}

// Subject and checker name come from the same signed-in session as the downstream bearer.
// A different display name or a client-supplied "checker" cannot confer authority.
export async function checker(context: ActionContext) {
  const user = (await auth())?.user
  if (user?.error || !user?.accessToken || user.id !== context.userId) return null
  return principalNameFromToken(user.accessToken)?.trim() || null
}

export function independent(maker: string | null, principal: string | null, context: ActionContext) {
  if (!principal || !maker?.trim()) return false
  const proposed = maker.trim().toLowerCase()
  return ![principal, context.userId].some(actor => actor.toLowerCase() === proposed)
}


// The dispatcher has already checked and consumed the operator ticket. Bind the
// final service read too, so another saved draft cannot replace the confirmed one
// between dispatch and selecting If-Match.
export async function confirmed(evidence: Response, context: ActionContext) {
  return context.reviewed && isDeepStrictEqual(context.reviewed, await evidence.clone().json())
}
