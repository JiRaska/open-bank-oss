// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D4: the triage notes of the vuln-intel-watcher agent. Gated by vulns:detail here and in
// ROUTE_PREFIXES; the service checks the role and the audience of the same user token again.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { NOTES_UNAVAILABLE, parseVulnNotes, type VulnNotes } from '@/lib/security/vulnNotes'

export const dynamic = 'force-dynamic'

function watcherBase(): string {
  if (process.env.SERVICES_HOST === 'container') return 'http://vuln-intel-watcher.vuln-intel-watcher.svc:8174'
  return process.env.VULN_INTEL_WATCHER_URL ?? 'http://localhost:8174'
}

async function readNotes(accessToken: string): Promise<VulnNotes> {
  try {
    const res = await fetch(`${watcherBase()}/api/v1/vuln-intel-watcher/findings`, {
      headers: { Authorization: `Bearer ${accessToken}` },
      cache: 'no-store',
      signal: AbortSignal.timeout(10_000),
    })
    return res.ok ? parseVulnNotes(await res.json()) : NOTES_UNAVAILABLE
  } catch {
    return NOTES_UNAVAILABLE
  }
}

export async function GET() {
  const user = (await auth())?.user
  if (!hasPermission(user?.roles ?? [], 'vulns:detail') || !user?.accessToken) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }
  return NextResponse.json(await readNotes(user.accessToken), { headers: { 'Cache-Control': 'no-store' } })
}
