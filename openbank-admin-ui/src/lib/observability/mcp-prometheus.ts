// SPDX-License-Identifier: Apache-2.0
import { inCluster } from '@/lib/discovery'

const TIMEOUT_MS = 4000

export function prometheusBase(): string {
  if (process.env.PROMETHEUS_URL) return process.env.PROMETHEUS_URL.replace(/\/$/, '')
  if (inCluster()) return 'http://kube-prometheus-stack-prometheus.observability.svc:9090'
  return process.env.SERVICES_HOST === 'container' ? 'http://prometheus:9090' : 'http://localhost:9090'
}

export type PromVector = { metric: Record<string, string>; value: [number, string] }[]

export async function query(base: string, q: string): Promise<PromVector | null> {
  try {
    const res = await fetch(`${base}/api/v1/query?query=${encodeURIComponent(q)}`, {
      signal: AbortSignal.timeout(TIMEOUT_MS),
      cache: 'no-store',
      headers: { Accept: 'application/json' },
    })
    if (!res.ok) return null
    const body = (await res.json()) as { status?: string; data?: { resultType?: string; result?: PromVector } }
    if (body.status !== 'success' || body.data?.resultType !== 'vector' || !Array.isArray(body.data.result)) return null
    const result = body.data.result
    if (result.some(sample => !sample?.metric || !Array.isArray(sample.value) ||
      typeof sample.value[1] !== 'string' || sample.value[1].trim() === '' || !Number.isFinite(Number(sample.value[1])))) {
      return null
    }
    return result
  } catch {
    return null
  }
}
