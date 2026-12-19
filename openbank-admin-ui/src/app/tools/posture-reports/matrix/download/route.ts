// SPDX-License-Identifier: Apache-2.0
import { decideToolAccess } from '@/lib/auth/toolGate'
import { readSandboxPostureArtifact } from '@/lib/discovery'

export const dynamic = 'force-dynamic'

export async function GET(): Promise<Response> {
  const headers = { 'Cache-Control': 'private, no-store', 'X-Content-Type-Options': 'nosniff' }
  if (!process.env.OPENBANK_SANDBOX_POSTURE_REPORTS_URL) return new Response(null, { status: 404, headers })
  const access = await decideToolAccess('posture-reports')
  if (access !== 'allow') return new Response(null, { status: access === 'forbidden' ? 403 : 401, headers })
  try {
    const report = await readSandboxPostureArtifact('compliance.json.gz')
    return new Response(new Uint8Array(report), { headers: {
      ...headers, 'Content-Type': 'application/gzip',
      'Content-Disposition': 'attachment; filename="sandbox-compliance.json.gz"',
    } })
  } catch {
    return new Response(null, { status: 503, headers })
  }
}
