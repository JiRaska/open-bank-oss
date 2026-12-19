// SPDX-License-Identifier: Apache-2.0
import 'server-only'
import { notFound, redirect } from 'next/navigation'
import { z } from 'zod'
import { decideToolAccess } from '@/lib/auth/toolGate'
import { readSandboxPostureOverview } from '@/lib/discovery'

export async function requirePostureViewer() {
  if (!process.env.OPENBANK_SANDBOX_POSTURE_REPORTS_URL) notFound()
  const access = await decideToolAccess('posture-reports')
  if (access === 'unauthenticated') redirect('/auth/login?callbackUrl=%2Ftools%2Fposture-reports')
  if (access !== 'allow') notFound()
}

const count = z.number().int().nonnegative()
const finding = z.object({
  id: z.string(), title: z.string(), severity: z.string(), fact: z.string(), triage: z.string().nullable(),
  firstSeen: z.string().datetime({ offset: true }).nullable().optional(),
  triagedIn: z.string().nullable().optional(),
})
const overview = z.object({
  run: z.string().regex(/^\d{8}T\d{6}Z$/),
  finished: z.string().datetime({ offset: true }),
  active: count,
  unverified: count,
  findings: z.array(finding),
  activeFindings: z.array(finding).optional(),
  cis: z.array(z.object({ title: z.string(), total: count, verified: count, failed: count, partial: count,
    missing: count, manual: count, gaps: z.array(z.object({ id: z.string(), reason: z.string() })) })),
  fixes: z.array(z.object({ id: z.string(), title: z.string(), risk: z.string(), action: z.string(), cost: z.string(), status: z.string() })),
})

export type PostureSnapshot = z.infer<typeof overview>

export async function loadOverview(): Promise<PostureSnapshot | null> {
  try {
    return overview.parse(await readSandboxPostureOverview())
  } catch {
    return null
  }
}
