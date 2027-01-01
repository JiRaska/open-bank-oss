// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission, type Permission } from '@/lib/auth/roles'
import type { GrantFailure } from '@/lib/markets/grants'

export const PASSPORT_CATALOG = process.env.PRODUCT_CATALOG_URL ?? 'http://openbank-product-catalog:8104'
const NO_STORE = { 'Cache-Control': 'no-store' }

const fail = (error: GrantFailure, status: number) => NextResponse.json({ error }, { status, headers: NO_STORE })

/**
 * Bearer relay for the passport-grant write routes (ADR-0056, admin-ui rule #7).
 *
 * Checks the session AND the admin-ui permission before any upstream call (hiding a button is not
 * the control), forwards the operator's own token, and maps every backend outcome to a readable
 * envelope: upstream bodies never reach the browser and no outcome is a 500. The backend remains
 * authoritative and re-checks scope, staff identity and MFA itself.
 */
export async function passportGrantUpstream(permission: Permission, path: string, body: unknown): Promise<NextResponse> {
  const session = await auth()
  const token = session?.user?.accessToken
  if (!session?.user || !token) return fail('unauthorized', 401)
  if (!hasPermission(session.user.roles ?? [], permission)) return fail('forbidden', 403)

  let response: Response
  try {
    response = await fetch(`${PASSPORT_CATALOG}${path}`, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      body: JSON.stringify(body),
      cache: 'no-store',
      signal: AbortSignal.timeout(10_000),
    })
  } catch {
    return fail('unreachable', 502)
  }

  if (response.ok) {
    const parsed = response.status === 204 ? null : await response.json().catch(() => null) as { grantId?: unknown } | null
    if (parsed && typeof parsed.grantId === 'string') {
      return NextResponse.json({ grantId: parsed.grantId }, { status: 201, headers: NO_STORE })
    }
    return NextResponse.json({ ok: true }, { status: 200, headers: NO_STORE })
  }
  switch (response.status) {
    case 400: case 422: return fail('invalid', 400)
    case 401: return fail('unauthorized', 401)
    case 403: return fail('forbidden', 403)
    case 404: return fail('not_found', 404)
    case 409: return fail('conflict', 409)
    default:
      console.error(`passport-grant upstream answered ${response.status}`)
      return fail('upstream_error', 502)
  }
}
