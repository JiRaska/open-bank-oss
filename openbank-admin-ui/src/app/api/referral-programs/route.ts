// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { requireApiPermission } from '@/lib/auth/api-permission'

import { createReferralDraft, referralServiceUrl } from '@/lib/referrals/createDraft'

export const dynamic = 'force-dynamic'

interface ReferralProgramReference {
  id: string
  name: string
  version: number
}

function isPublishedCatalogue(body: unknown): body is ReferralProgramReference[] {
  if (!Array.isArray(body)) return false
  return body.every(item => {
    if (!item || typeof item !== 'object') return false
    const reference = item as Partial<ReferralProgramReference>
    return typeof reference.id === 'string' && reference.id.length > 0 &&
      typeof reference.name === 'string' && reference.name.trim().length > 0 &&
      Number.isInteger(reference.version) && (reference.version ?? 0) > 0
  })
}

export const POST = createReferralDraft

export async function GET() {
  const access = await requireApiPermission('campaign:view')
  if (!access.ok) return NextResponse.json({ error: access.error }, { status: access.status })
  const session = await auth()
  if (!session?.user?.accessToken) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  try {
    const response = await fetch(`${referralServiceUrl}/api/v1/referrals/programs`, {
      headers: { authorization: `Bearer ${session.user.accessToken}` },
      signal: AbortSignal.timeout(4000),
      cache: 'no-store',
    })
    if (!response.ok) {
      const state = response.status === 401 || response.status === 403
        ? 'unauthorized'
        : response.status === 404
          ? 'not_deployed'
          : 'unreachable'
      return NextResponse.json({ items: [], state })
    }
    const body: unknown = await response.json()
    if (!isPublishedCatalogue(body)) return NextResponse.json({ items: [], state: 'unreachable' })
    // The admin edge is a data-minimising contract boundary. Even if an upstream regression adds
    // Referral-owned reward, qualification, or party fields, Campaign Studio receives only its
    // immutable selection reference.
    const items = body.map(({ id, name, version }) => ({ id, name, version }))
    return NextResponse.json({ items, state: 'ok' })
  } catch {
    return NextResponse.json({ items: [], state: 'unreachable' })
  }
}
