// SPDX-License-Identifier: Apache-2.0
'use client'

import { useSearchParams } from 'next/navigation'
import { AML_RISK_LEVELS, AML_STATUSES } from '@/lib/aml/amlCaseContract'
import { DISPUTE_STATUSES } from '@/lib/disputes/disputePortfolio'

export function parseQueueView(domain: 'aml' | 'disputes', query: string) {
  const params = new URLSearchParams(query)
  const statuses: readonly string[] = domain === 'aml' ? AML_STATUSES : DISPUTE_STATUSES
  const status = statuses.find(value => value === params.get('status'))
  const riskLevel = domain === 'aml' && AML_RISK_LEVELS.find(value => value === params.get('riskLevel'))
  const unassigned = domain === 'aml' && params.get('unassigned') === 'true'
  const oldestFirst = domain === 'aml' && params.get('oldestFirst') === 'true'
  const breached = domain === 'disputes' && params.get('breached') === 'true'
  return { status, riskLevel, unassigned, oldestFirst, breached, active: Boolean(status || riskLevel || unassigned || oldestFirst || breached) }
}

export function useQueueView(domain: 'aml' | 'disputes') {
  const query = useSearchParams()?.toString() ?? ''
  return parseQueueView(domain, query)
}

// These are client-side table filters. Keep the current authenticated snapshot
// and any unrelated parameters when clearing the handoff within this tab.
export function clearQueueView(event: { preventDefault(): void }) {
  event.preventDefault()
  const url = new URL(window.location.href)
  for (const key of ['status', 'riskLevel', 'unassigned', 'oldestFirst', 'breached']) {
    url.searchParams.delete(key)
  }
  window.history.replaceState(null, '', url.pathname + url.search + url.hash)
}
