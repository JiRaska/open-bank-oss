// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// The header and the detail page share the same admin-only posture data.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { readPosture } from '@/lib/security/vulnPostureSource'

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

export async function GET() {
  const user = (await auth())?.user
  if (!user) return NextResponse.json({ error: 'unauthorized' }, { status: 401 })
  if (!hasPermission(user.roles ?? [], 'security:view')) return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  const { summary, zones } = await readPosture()
  return NextResponse.json({ ...summary, zones }, { headers: { 'Cache-Control': 'no-store' } })
}
