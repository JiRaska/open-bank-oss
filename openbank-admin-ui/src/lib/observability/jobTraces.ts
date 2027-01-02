// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { parseTempoSearch, parseTempoTrace, type FlatSpan } from './tempo-evidence'
import type { BankPlan } from './scheduledJobs'

export function downstream(spans: FlatSpan[], entry: BankPlan) {
  const services = new Set([entry.owner, 'openbank-' + entry.owner])
  const roots = spans.filter(span => services.has(span.service) && span.name === entry.name)
  const children = new Map<string, FlatSpan[]>()
  for (const span of spans) {
    if (!span.parentSpanId) continue
    const list = children.get(span.parentSpanId) ?? []
    list.push(span)
    children.set(span.parentSpanId, list)
  }
  const seen = new Set<string>()
  const edges = new Set<string>()
  while (roots.length) {
    const parent = roots.pop()!
    if (seen.has(parent.spanId)) continue
    seen.add(parent.spanId)
    for (const child of children.get(parent.spanId) ?? []) {
      if (parent.service !== child.service && parent.service !== 'unknown' && child.service !== 'unknown') {
        edges.add(parent.service + ' → ' + child.service)
      }
      roots.push(child)
    }
  }
  return [...edges].sort()
}

async function request(path: string) {
  const response = await fetch('/api/tempo/api/' + path, { cache: 'no-store', signal: AbortSignal.timeout(8000) })
  if (!response.ok) throw new Error()
  return response.json()
}

export async function dependencies(entry: BankPlan) {
  if (!/^[\w.-]+$/.test(entry.name) || !/^[\w.-]+$/.test(entry.owner)) throw new Error()
  const end = Math.floor(Date.now() / 1000)
  const q = '{ name = "' + entry.name + '" && (resource.service.name = "' + entry.owner +
    '" || resource.service.name = "openbank-' + entry.owner + '") }'
  const traces = parseTempoSearch(await request('search?' + new URLSearchParams({
    q, start: String(end - 86400), end: String(end), limit: '5',
  })))
  if (!traces) throw new Error()
  const edges = await Promise.all(traces.slice(0, 5).map(async trace => {
    const spans = parseTempoTrace(await request('traces/' + trace.traceID))
    if (!spans) throw new Error()
    return downstream(spans, entry)
  }))
  return [...new Set(edges.flat())]
}
