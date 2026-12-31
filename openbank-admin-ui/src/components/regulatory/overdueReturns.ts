// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { EMPTY_FILTER, loadRegisterPage, type Failure, type RegisterEntry, type RegisterSource } from './submissionRegister'
import { loadBreaches, type UncheckedReturn } from './statutoryReturns'

/**
 * A dry run is never a filing obligation (`filingObligation: false` in the GSFT catalogue), so its
 * due date is not a deadline. The catalogue endpoint is closed to COMPLIANCE, hence the constant.
 */
const NOT_AN_OBLIGATION = new Set(['cz-gsft/GSFT-DIW-TEST'])

/** Read limits per source; beyond them the result says it is incomplete instead of looking clean. */
const MAX_PAGES = 10
const PAGE_SIZE = 200

/** The bank's accounting day, not the browser's and not UTC. */
export function bankToday(now: Date = new Date()): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Europe/Prague', year: 'numeric', month: '2-digit', day: '2-digit' }).format(now)
}

/** Past its due date with nothing held by the regulator. */
export function isOverdue(entry: RegisterEntry, today: string): boolean {
  if (entry.dueDate === null || entry.dueDate >= today) return false
  if (entry.catalogue && NOT_AN_OBLIGATION.has(`${entry.catalogue.id}/${entry.catalogue.returnCode}`)) return false
  return entry.stage !== 'FILED' && entry.stage !== 'ACCEPTED'
}

export type OverdueItem = { key: string; catalogueId: string | null; code: string; subject: string | null; period: string; dueDate: string
  /** Null when only the deadline check knows the return, so its state is not at hand. */
  status: string | null
  started: boolean }

export type OverdueReport = {
  items: OverdueItem[]
  /** Sources that could not be read in full: an empty list is then not "nothing is overdue". */
  unread: RegisterSource[]
  /** Sources the reader's role may not open: a matter of access, not an outage. An expired session (401) is not that. */
  denied: RegisterSource[]
  /** Whether the service could say which returns were never started at all. */
  neverStartedKnown: boolean
  neverStartedDenied: boolean
  /** Returns whose never-started periods the service could not judge, with its reason. */
  unchecked: UncheckedReturn[]
}

async function readAll(source: RegisterSource): Promise<{ entries: RegisterEntry[]; complete: boolean; denied: boolean }> {
  const entries: RegisterEntry[] = []
  let cursor: string | null = null
  for (let page = 0; page < MAX_PAGES; page++) {
    const result: Awaited<ReturnType<typeof loadRegisterPage>> | Failure = await loadRegisterPage(source, EMPTY_FILTER, cursor, PAGE_SIZE)
    if (!result.ok) return { entries, complete: false, denied: result.status === 403 }
    entries.push(...result.entries)
    if (!result.nextCursor) return { entries, complete: result.complete, denied: false }
    cursor = result.nextCursor
  }
  return { entries, complete: false, denied: false }
}

const keyOf = (catalogueId: string, code: string, subject: string, period: string) => JSON.stringify([catalogueId, code, subject, period])

/**
 * Every filing past its due date that the regulator does not have. FINREP/COREP and AML rows carry
 * no due date, so only the statutory returns and §38d can be judged. As in the service's own deadline
 * check, the latest revision of a return decides: a filed correction closes a rejected one.
 */
export async function loadOverdue(today: string = bankToday()): Promise<OverdueReport> {
  const [statutory, withholding, breaches] = await Promise.all([readAll('statutory'), readAll('withholding'), loadBreaches()])
  const latest = new Map<string, RegisterEntry>()
  for (const entry of statutory.entries) {
    const key = keyOf(entry.catalogue?.id ?? '', entry.catalogue?.returnCode ?? entry.code, entry.subject, entry.period)
    const seen = latest.get(key)
    if (!seen || (entry.revision ?? 0) > (seen.revision ?? 0)) latest.set(key, entry)
  }
  const items: OverdueItem[] = [...latest].filter(([, entry]) => isOverdue(entry, today)).map(([key, entry]) => ({
    key, catalogueId: entry.catalogue?.id ?? null, code: entry.catalogue?.returnCode ?? entry.code,
    subject: entry.subject, period: entry.period, dueDate: entry.dueDate as string, status: entry.status, started: true,
  }))
  for (const entry of withholding.entries.filter(e => isOverdue(e, today))) {
    items.push({ key: entry.id, catalogueId: null, code: entry.code, subject: null, period: entry.period, dueDate: entry.dueDate as string, status: entry.status, started: true })
  }
  if (breaches.known) {
    for (const b of breaches.items) {
      const key = keyOf(b.catalogueId, b.returnCode, b.entityId, b.period)
      // A return the history did not deliver is still late, whatever kind of miss the service reports.
      if (latest.has(key)) continue
      items.push({ key, catalogueId: b.catalogueId, code: b.returnCode, subject: b.entityId, period: b.period, dueDate: b.dueDate, status: null, started: b.kind !== 'NOT_ASSEMBLED' })
    }
  }
  items.sort((a, b) => a.dueDate.localeCompare(b.dueDate))
  const unread: RegisterSource[] = []
  const denied: RegisterSource[] = []
  for (const [id, read] of [['statutory', statutory], ['withholding', withholding]] as const) {
    if (!read.complete) (read.denied ? denied : unread).push(id)
  }
  return { items, unread, denied, neverStartedKnown: breaches.known, neverStartedDenied: !breaches.known && breaches.denied === true,
    unchecked: breaches.known ? breaches.unchecked : [] }
}
