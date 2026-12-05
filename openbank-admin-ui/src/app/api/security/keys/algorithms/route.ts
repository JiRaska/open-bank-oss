// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { buildAlgorithmsReport, loadInventory } from '@/lib/security/keys/algorithms'

// ── Signing algorithms & crypto agility: READ-ONLY, metadata only (ADR-0391) ───
//
// Joins the DECLARED inventory (derived from the repo at build time) with the MEASURED public
// JWKS of each realm. Never reads a Secret, never calls OpenBao, never returns key material:
// the JWKS is projected to algorithm names inside lib/security/keys/algorithms.ts.
//
// ADR-0056 degradation: always 200 with a typed envelope. A realm that did not answer is
// `reachable: false`; a missing inventory is `inventoryAvailable: false` — never an empty "all EC".

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

export async function GET(): Promise<NextResponse> {
  const session = await auth()
  const roles = session?.user?.roles ?? []
  if (!session?.user) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  if (!hasPermission(roles, 'keys:view')) return NextResponse.json({ error: 'forbidden' }, { status: 403 })

  const report = await buildAlgorithmsReport(loadInventory())
  return NextResponse.json(report, { status: 200, headers: { 'Cache-Control': 'no-store' } })
}
