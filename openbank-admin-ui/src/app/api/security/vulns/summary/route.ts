// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: the top-bar vulnerability count. Any authenticated staff member may read the
// estate-wide counts. The per-zone split and the findings need vulns:detail.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { readPosture } from '@/lib/security/vulnPostureSource'

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

export async function GET() {
  const roles = (await auth())?.user?.roles ?? []
  const { summary, zones } = await readPosture()
  return NextResponse.json(hasPermission(roles, 'vulns:detail') ? { ...summary, zones } : summary, { headers: { 'Cache-Control': 'no-store' } })
}
