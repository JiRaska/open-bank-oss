// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { auth } from '@/auth'
import { principalNameFromToken } from '@/lib/auth/principal'
import { hasPermission, ROLES, type Permission } from '@/lib/auth/roles'
import type { ActionContext, OperatorAction } from './contract'

type Input = Record<string, unknown>
type Handler = OperatorAction['execute']
function failure(status: number) {
  return Response.json({ error: 'action_unavailable' }, { status })
}

// Recheck the human identity at the boundary. The service derives the actor from
// this same bearer and performs its own authorization and atomic state transition.
export function withStaff(permission: Permission, fn: (args: Input, ctx: ActionContext, token: string) => Promise<Response>): Handler {
  return async (args, ctx) => {
    const user = (await auth())?.user
    if (!user?.accessToken || user.error || user.id !== ctx.userId || !user.roles || user.roles.includes(ROLES.DEMO)
      || !hasPermission(user.roles, permission) || !hasPermission(ctx.roles, permission)) return failure(403)
    ctx.signal.throwIfAborted()
    return fn(args, ctx, user.accessToken)
  }
}

export function independent(maker: string, token: string, ctx: ActionContext) {
  const principal = principalNameFromToken(token)?.trim()
  return !!principal && !!maker.trim() && ![principal, ctx.userId].some(id => id.toLowerCase() === maker.trim().toLowerCase())
}
