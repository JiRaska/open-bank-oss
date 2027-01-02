// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { auth } from '@/auth'
import { inCluster, resolveInClusterService } from '@/lib/discovery'
import { getProxyAllowlist } from '@/lib/services/fleet'
import { hasPermission, type Permission } from '@/lib/auth/roles'
import type { ActionContext } from './contract'
import type { ReviewedServiceKey } from './pendingDecisions'
import type { ApprovedQueueKey } from './businessApprovals'

// Resolve only these fixed services. Every path below is selected by the domain
// operation. The only variable path segments are validated UUIDs or declared roles.
export async function service(key: 'factoring-service' | 'product-catalog' | 'lending-service' | ApprovedQueueKey | ReviewedServiceKey, context: ActionContext, permission: Permission) {
  const user = (await auth())?.user
  if (user?.error || !user?.accessToken || user.id !== context.userId
    || !hasPermission(user.roles ?? [], permission) || !hasPermission(context.roles, permission)) return null
  const allowed = getProxyAllowlist()
  if (!Object.hasOwn(allowed, key)) return null
  const target = allowed[key]
  let baseUrl: string
  if (inCluster()) {
    const found = await resolveInClusterService(key)
    if (found.state !== 'found' || found.service.scaledToZero) return null
    baseUrl = found.baseUrl
  } else {
    const host = process.env.SERVICES_HOST === 'container' ? target.container : process.env.SERVICES_HOST ?? 'localhost'
    baseUrl = `http://${host}:${target.port}`
  }
  const fetcher: typeof fetch = (path, init = {}) => {
    const headers = new Headers(init.headers)
    headers.set('Authorization', 'Bearer ' + user.accessToken)
    if (init.method === 'POST' || init.method === 'PATCH') headers.set('Idempotency-Key', context.requestId)
    return fetch(path, {
      ...init, headers, signal: AbortSignal.any([context.signal, AbortSignal.timeout(8000)]),
      redirect: 'error', cache: 'no-store',
    })
  }
  return { baseUrl, fetcher }
}

// Keep the receivable target and its native approval permission inseparable.
export function invoiceService(context: ActionContext) {
  return service('factoring-service', context, 'factoring:approve')
}
