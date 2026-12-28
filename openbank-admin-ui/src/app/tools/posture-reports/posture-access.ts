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
  carried: z.literal(true).optional(),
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
  coverage: z.array(z.object({
    check: z.string().min(1), scope: z.string().regex(/^(eks-cluster|backup-bucket|evidence-bucket|ledger-pods|namespace:[a-z0-9-]+)$/),
    passed: count, failed: count,
  })).optional(),
  platformEvidence: z.object({
    observedAt: z.string().datetime({ offset: true }),
    checks: z.array(z.object({
      check: z.string(), evidence: z.enum(['configuration', 'operator-status', 'reconciliation', 'restore-drill', 'runtime-audit']),
      status: z.enum(['pass', 'fail', 'unknown']),
      counts: z.object({ passed: count, failed: count, unknown: count }).optional(),
    })),
  }).optional(),
  cisEvidence: z.array(z.object({
    benchmark: z.string(), control: z.string(), status: z.enum(['pass', 'fail', 'partial', 'unknown']),
    measured: count, expected: count, unit: z.literal('checks').optional(),
  })).optional(),
  missingCisCatalogs: z.array(z.string()).optional(),
  // Only in a daily document: the full review that everything the daily scan does not measure comes from.
  review: z.object({
    run: z.string(), finished: z.string().datetime({ offset: true }), sha256: z.string(), carried: count, measuredChecks: count,
  }).optional(),
}).refine(report => !report.activeFindings || report.activeFindings.length === report.active,
  'The list of active findings does not match their count')
  .refine(report => (report.activeFindings ?? []).filter(item => item.carried).length === (report.review?.carried ?? 0),
    'The carried findings do not match the review they come from')

/** The scan runs daily; after two missed runs the numbers no longer describe the present. */
const STALE_AFTER_MS = 48 * 60 * 60 * 1000

export type PostureSnapshot = z.infer<typeof overview> & { stale: boolean; reviewStale: boolean }

export async function loadOverview(): Promise<PostureSnapshot | null> {
  try {
    const report = overview.parse(await readSandboxPostureOverview())
    const isStale = (finished: string) => Date.now() - Date.parse(finished) > STALE_AFTER_MS
    return { ...report, stale: isStale(report.finished), reviewStale: !!report.review && isStale(report.review.finished) }
  } catch {
    return null
  }
}
