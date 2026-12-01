// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4 (first slice): customer MCP channel health for the delegation console.
//
// A FIXED set of instant queries over the D1 series mcp-service emits — the browser never sends
// PromQL (ADR-0056: the BFF is the only path, and a free-text query proxy would let any operator
// read any series). No party, grant or key is a label on those series, so nothing here can name a
// customer; per-party history is the warehouse's job (ADR-0384 D3), not this route's.
//
// An empty vector means the metric has no samples for the query. A failed query is reported
// separately, and a genuine zero remains a measured value.

import { NextResponse } from 'next/server'
import { auth } from '@/auth'
import { prometheusBase, query, type PromVector } from '@/lib/observability/mcp-prometheus'
import { hasPermission } from '@/lib/auth/roles'

export const dynamic = 'force-dynamic'
export const revalidate = 0

const QUERIES = {
  customerCalls: 'sum(increase(openbank_mcp_tool_calls_total{channel="customer",synthetic="false"}[1h]))',
  syntheticCalls: 'sum(increase(openbank_mcp_tool_calls_total{channel="customer",synthetic="true"}[1h]))',
  agentCalls: 'sum(increase(openbank_mcp_tool_calls_total{channel=~"agent|operator"}[1h]))',
  successfulBalanceReads: 'sum(increase(openbank_mcp_tool_calls_total{channel="customer",synthetic="false",tool="get_balance",result="SUCCESS"}[1h]))',
  successfulDraftRequests: 'sum(increase(openbank_mcp_tool_calls_total{channel="customer",synthetic="false",tool="propose_payment",result="SUCCESS"}[1h]))',
  rejectsByLayer: 'sum by (layer) (increase(openbank_mcp_customer_rejected_total{synthetic="false"}[1h]))',
  firingAlerts: 'count by (alertname) (ALERTS{alertstate="firing",alertname=~"McpCustomer.*"})',
  activeGrants: 'openbank_mcp_channel_active_grants',
  connectedClients: 'openbank_mcp_channel_connected_clients',
} as const

/** One scalar from a `sum(...)`: null when the series is absent (empty vector) or the query failed. */
function scalar(v: PromVector | null): number | null {
  if (!v || v.length === 0) return null
  const n = Number(v[0].value[1])
  return Number.isFinite(n) ? Math.round(n) : null
}

export async function GET() {
  const session = await auth()
  if (!session?.user?.accessToken) {
    return NextResponse.json({ error: 'unauthenticated' }, { status: 401 })
  }
  // The page's route permission is a UX gate; the data route enforces the same permission itself.
  if (!hasPermission(session.user.roles ?? [], 'delegations:view')) {
    return NextResponse.json({ error: 'forbidden' }, { status: 403 })
  }

  const base = prometheusBase()
  const [customer, synthetic, agent, balance, drafts, rejects, alerts, grants, clients] = await Promise.all([
    query(base, QUERIES.customerCalls),
    query(base, QUERIES.syntheticCalls),
    query(base, QUERIES.agentCalls),
    query(base, QUERIES.successfulBalanceReads),
    query(base, QUERIES.successfulDraftRequests),
    query(base, QUERIES.rejectsByLayer),
    query(base, QUERIES.firingAlerts),
    query(base, QUERIES.activeGrants),
    query(base, QUERIES.connectedClients),
  ])

  const vectors = {
    customerCalls: customer,
    syntheticCalls: synthetic,
    agentCalls: agent,
    successfulBalanceReads: balance,
    successfulDraftRequests: drafts,
    rejectsByLayer: rejects,
    firingAlerts: alerts,
    activeGrants: grants,
    connectedClients: clients,
  }
  const unavailableMetrics = Object.entries(vectors).filter(([, samples]) => samples === null).map(([metric]) => metric)

  if (unavailableMetrics.length === Object.keys(vectors).length) {
    return NextResponse.json({ state: 'unavailable' })
  }

  const rejectsByLayer: Record<string, number> = {}
  for (const s of rejects ?? []) {
    const n = Number(s.value[1])
    if (s.metric.layer && Number.isFinite(n)) rejectsByLayer[s.metric.layer] = Math.round(n)
  }

  return NextResponse.json({
    state: 'ok',
    window: '1h',
    customerCalls: scalar(customer),
    syntheticCalls: scalar(synthetic),
    agentCalls: scalar(agent),
    successfulBalanceReads: scalar(balance),
    successfulDraftRequests: scalar(drafts),
    unavailableMetrics,
    // An empty vector means no layer series supplied samples for the window.
    rejectsByLayer: rejects && rejects.length > 0 ? rejectsByLayer : null,
    // null = the ALERTS query failed: "unknown", which must not render as "none firing".
    firingAlerts: alerts === null ? null : alerts.map(a => a.metric.alertname).filter(Boolean).sort(),
    activeGrants: scalar(grants),
    connectedClients: scalar(clients),
  })
}
