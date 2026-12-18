// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: the top-bar vulnerability count. Any authenticated staff member may read the
// counts; the findings themselves live behind /api/security/vulns/findings (system:view).

import { NextResponse } from 'next/server'
import { readPosture } from '@/lib/security/vulnPostureSource'

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

export async function GET() {
  const { summary } = await readPosture()
  return NextResponse.json(summary, { headers: { 'Cache-Control': 'no-store' } })
}
