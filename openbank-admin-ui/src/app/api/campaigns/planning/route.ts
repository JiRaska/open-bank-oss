// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { serverSvcUrl } from '@/lib/services/bff'
import { requireApiPermission } from '@/lib/auth/api-permission'

export const dynamic = 'force-dynamic'

/**
 * The server owns cadence interpretation. This proxy deliberately does not calculate a date from a
 * browser clock or duplicate a cron expression: stale UI code must not invent the next campaign run.
 */
export async function GET() {
  const access = await requireApiPermission('campaign:view')
  if (!access.ok) return NextResponse.json({ error: access.error }, { status: access.status })
  const session = await auth()
  if (!session?.user?.accessToken) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  try {
    const res = await fetch(serverSvcUrl('campaign-service', 'campaign', 8128, '/api/v1/campaigns/planning'), {
      headers: { authorization: `Bearer ${session.user.accessToken}` },
      signal: AbortSignal.timeout(4000),
      cache: 'no-store',
    })
    if (!res.ok) {
      return NextResponse.json({
        items: [],
        state: res.status === 401 || res.status === 403 ? 'unauthorized' : res.status === 404 ? 'unavailable' : 'unreachable',
      })
    }
    return NextResponse.json({ items: await res.json(), state: 'ok' })
  } catch {
    return NextResponse.json({ items: [], state: 'unreachable' })
  }
}
