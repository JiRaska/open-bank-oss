// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import { NextResponse } from 'next/server'
import { promises as fs } from 'node:fs'
import path from 'node:path'
import { requireApiPermission } from '@/lib/auth/api-permission'
import { parseBcpPolicy } from '@/lib/bcp/continuityModel'
import { resolveAdminUiContent } from '@/lib/evidence/contentSource'

export const dynamic = 'force-dynamic'
export const runtime = 'nodejs'

const MAX_POLICY_BYTES = 64 * 1024
const POLICY_CACHE_TTL_MS = 60_000
type Policy = ReturnType<typeof parseBcpPolicy>
interface CachedPolicy {
  promise: Promise<Policy>
  expiresAtMs: number
}
let cachedPolicy: CachedPolicy | undefined

async function loadPolicy() {
  const configuredPath = process.env.OPENBANK_BCP_POLICY_FILE
  const candidates = configuredPath
    ? [configuredPath]
    : [path.resolve(process.cwd(), 'bcp-policy.md'), path.resolve(process.cwd(), '../docs/bcp/bcp-policy.md')]
  for (const filename of candidates) {
    try {
      const file = await fs.open(filename, 'r')
      try {
        const stat = await file.stat()
        if (stat.size > MAX_POLICY_BYTES) return null
        const markdown = await file.readFile('utf8')
        return parseBcpPolicy(markdown)
      } finally {
        await file.close()
      }
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code === 'ENOENT' && filename !== candidates.at(-1)) continue
      return null
    }
  }
  return null
}

export async function GET() {
  const access = await requireApiPermission('compliance:view')
  if (!access.ok) {
    return NextResponse.json({ error: access.error }, { status: access.status })
  }
  const now = Date.now()
  if (!cachedPolicy || (cachedPolicy.expiresAtMs !== Number.POSITIVE_INFINITY && now >= cachedPolicy.expiresAtMs)) {
    const entry: CachedPolicy = {
      // Expiry starts after the read settles. Infinity keeps simultaneous requests
      // on this same promise even if an unusually slow read crosses the TTL.
      expiresAtMs: Number.POSITIVE_INFINITY,
      promise: Promise.resolve(null),
    }
    entry.promise = loadPolicy().catch(() => null).finally(() => {
      if (cachedPolicy === entry) entry.expiresAtMs = Date.now() + POLICY_CACHE_TTL_MS
    })
    cachedPolicy = entry
  }
  const resolved = await resolveAdminUiContent(
    snapshot => parseBcpPolicy(snapshot.content.bcpPolicyMarkdown),
    () => cachedPolicy!.promise,
  )
  const policy = resolved.value
  return NextResponse.json(
    policy ? { available: true, policy, contentSource: resolved.contentSource } : { available: false, policy: null, contentSource: resolved.contentSource },
    { status: policy ? 200 : 503, headers: { 'Cache-Control': 'no-store, max-age=0' } },
  )
}
