// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: the finding list behind the top-bar count. Gated by system:view in
// ROUTE_PREFIXES: which images carry which CVE is reconnaissance material.

import { NextResponse } from 'next/server'
import { readPosture } from '@/lib/security/vulnPostureSource'

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

const MAX_FINDINGS = 500

export async function GET() {
  const { summary, findings } = await readPosture()
  return NextResponse.json(
    { summary, findings: findings.slice(0, MAX_FINDINGS), truncated: findings.length > MAX_FINDINGS },
    { headers: { 'Cache-Control': 'no-store' } },
  )
}
