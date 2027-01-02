// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { BankPlan } from './scheduledJobs'

const limit = 1000
const record = /\bOBRUN1 ([QT]) ([a-z0-9-]+) ([\w.]+) ([a-f0-9-]{36}) (-|[a-f0-9-]{36}) (STARTED|SUCCEEDED|FAILED|SKIPPED|RUNNING|COMPLETED|CANCELED|TERMINATED|CONTINUED_AS_NEW|TIMED_OUT) (\d+) (\d+) (\d+) (\d+) END\b/

export interface RunRecord {
  id: string
  parent?: string
  name: string
  status: string
  scheduled: number
  start: number
  end: number
  next: number
}

export function records(lines: string[], plans: BankPlan[]) {
  const found = new Map<string, RunRecord>()
  for (const line of lines) {
    const match = record.exec(line)
    if (!match) continue
    const [, kind, service, name, id, parent, status] = match
    if (!plans.some(plan => plan.name === name && (kind === 'T' ? plan.kind === 'Temporal' :
      plan.kind === 'Quarkus' && plan.owner === service))) continue
    const [scheduled, start, event, next] = match.slice(7).map(Number)
    if (!start || [scheduled, start, event, next].some(value => !(value < 8.64e15))) continue
    const end = status === 'STARTED' || status === 'RUNNING' ? 0 : event
    if (found.get(id)?.end && !end) continue
    found.set(id, { id, parent: parent === '-' ? undefined : parent, name, status, scheduled, start, end, next })
  }
  return [...found.values()].sort((a,b) => b.start - a.start)
}

export async function readJournal(plan: BankPlan, before: string | null, related: string | null, inventory: BankPlan[]) {
  const { INFRA } = await import('@/lib/infra/probes')
  const probe = INFRA.find(item => item.id === 'loki')?.probe
  if (probe?.kind !== 'http') throw new Error('No journal')
  const url = new URL('/loki/api/v1/query_range', probe.url)
  const marker = plan.kind === 'Temporal' ? 'T - ' : 'Q ' + plan.owner + ' '
  const now = Date.now()
  const start = BigInt(now - 86400000) * BigInt(1000000)
  const end = BigInt(now) * BigInt(1000000)
  const cursor = before && /^\d{19}$/.test(before) ? BigInt(before) : end
  if (cursor < start || cursor > end) throw new Error('Expired journal window')
  if (related && (plan.kind !== 'Temporal' || !/^[a-f0-9-]{36}$/.test(related))) throw new Error('Invalid run')
  const query = '{namespace=~".+",pod!~"loki-.*"} |= ' + JSON.stringify('OBRUN1 ' + marker + (related ? '' : plan.name + ' ')) +
    (related ? ' |= ' + JSON.stringify(' ' + related + ' ') : '')
  url.search = new URLSearchParams({ query, start: String(start), end: String(cursor), limit: String(limit), direction: 'backward' }).toString()
  const response = await fetch(url, { signal: AbortSignal.timeout(8000), cache: 'no-store', redirect: 'error' })
  if (!response.ok) throw new Error('Journal unavailable')
  const body = await response.json()
  if (body.status !== 'success' || !Array.isArray(body.data?.result)) throw new Error('Invalid journal')
  const samples: [string, string][] = body.data.result.flatMap((item: { values: [string, string][] }) => item.values)
  const oldest = samples.map(([ts]) => ts).sort()[0]
  return {
    items: records(samples.map(([, line]) => line), related ? inventory.filter(row => row.kind === 'Temporal') : [plan])
      .filter(row => !related || row.parent === related || row.id === related),
    before: samples.length >= limit && oldest < String(cursor) ? oldest : null,
    truncated: samples.length >= limit,
  }
}
