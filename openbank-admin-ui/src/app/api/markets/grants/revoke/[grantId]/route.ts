// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextRequest, NextResponse } from 'next/server'
import { isUuid, MAX_REASON } from '@/lib/markets/grants'
import { passportGrantUpstream } from '@/lib/markets/upstream'

// Revoke a passport grant: it stops admitting new business under that grant.
export async function POST(req: NextRequest, { params }: { params: Promise<{ grantId: string }> }) {
  const { grantId } = await params
  const input = await req.json().catch(() => null) as { reason?: unknown } | null
  const reason = typeof input?.reason === 'string' ? input.reason.trim() : ''
  if (!isUuid(grantId) || !reason || reason.length > MAX_REASON) {
    return NextResponse.json({ error: 'invalid' }, { status: 400 })
  }
  return passportGrantUpstream(
    'markets:grant:revoke', `/api/v2/passport-grants/${encodeURIComponent(grantId.toLowerCase())}/revoke`, { reason },
  )
}
