// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { buildCryptoReport, loadCryptoInventory } from '@/lib/security/keys/crypto'

// ── CNSA 2.0 crypto inventory (key exchange, at rest, hashes): READ-ONLY, declared only (#18710) ──
//
// Serves the baked, repo-derived inventory grouped for display. Never reads a Secret, never opens
// a connection, never returns key material. ADR-0056 degradation: always 200 with a typed envelope;
// a missing inventory is `inventoryAvailable: false`, never an empty "all compliant".

export const dynamic = 'force-dynamic'
export const revalidate = 0
export const runtime = 'nodejs'

export async function GET(): Promise<NextResponse> {
  const session = await auth()
  const roles = session?.user?.roles ?? []
  if (!session?.user) return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  if (!hasPermission(roles, 'keys:view')) return NextResponse.json({ error: 'forbidden' }, { status: 403 })

  return NextResponse.json(buildCryptoReport(loadCryptoInventory()), { status: 200, headers: { 'Cache-Control': 'no-store' } })
}
