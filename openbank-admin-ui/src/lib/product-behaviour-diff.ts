// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0352 phase 5 (Studio): the behavioural diff / backtest panel. This module holds NO product-IR
// semantics. The only producer of a diff is the catalog's
// `POST /api/v2/offerings/{o}/revisions/{r}/backtest`, which replays the portfolio through the pure
// interpreter on the server. Here we only sort the server's answer into the state the panel shows,
// and the one rule that matters is that a failure is never rendered as "no differences".

import { CatalogV2Error } from '@/lib/product-catalog-v2'

export type Amount = string
export interface Pair { a: Amount; b: Amount; delta: Amount }
export interface Movement { debit: Amount; credit: Amount; net: Amount }
export interface PostedRow { ruleId: string; accountingClass: string; a: Movement; b: Movement; deltaNet: Amount }
export interface CountRow { ruleId: string; kind: string; a: number; b: number; delta: number }
export interface AccountRow {
  account: string
  outcome: Pair
  finalBalance: Pair
  rejectedPostings: { a: number; b: number }
  signChanged: boolean
  thresholdCrossed: boolean
  posted: PostedRow[]
  instructionCounts: CountRow[]
}
export interface RevisionRef { productCode: string; revisionHash: string; irVersion: number }

/** `openbank.product-behaviour-diff.v1` (product-ir/behaviour-diff.v1.schema.json), as the panel reads it. */
export interface BehaviourDiffDocument {
  schema: 'openbank.product-behaviour-diff.v1'
  revisionA: RevisionRef
  revisionB: RevisionRef
  range: { from: string; to: string; zone: string; days: number }
  portfolio: { accounts: number; seed: string | null }
  materialityThreshold: Amount
  valid: boolean
  identical: boolean
  changedAccounts: number
  aggregate: { outcome: Pair; posted: PostedRow[]; instructionCounts: CountRow[] }
  signChanged: string[]
  thresholdCrossed: string[]
  accounts: AccountRow[]
  conservation: { a: { conserved: boolean }; b: { conserved: boolean } }
}

export type BacktestFailure =
  | 'unauthorized'   // 401/403: no session or no catalog.author
  | 'bad_request'    // 400: the portfolio or range was refused
  | 'not_found'      // 404: offering or revision unknown
  | 'conflict'       // 409: e.g. a revision without behaviour, or no published baseline
  | 'busy'           // 429: the replica's two backtest slots are taken
  | 'unavailable'    // the catalog is not deployed, scaled to zero, or unreachable
  | 'server_error'   // 5xx
  | 'invalid_diff'   // 200 with valid=false: an interpreter defect, never a result (ADR-0352)
  | 'malformed'      // 200 whose body is not a behaviour-diff.v1 document

export type BacktestView =
  | { state: 'identical'; diff: BehaviourDiffDocument }
  | { state: 'changed'; diff: BehaviourDiffDocument }
  | { state: 'error'; failure: BacktestFailure; status?: number; message: string }

/** Sort a 200 body. Anything that is not a well-formed, valid diff is an error. */
export function viewOfBacktestResponse(body: unknown): BacktestView {
  const doc = body as Partial<BehaviourDiffDocument> | null
  if (!doc || typeof doc !== 'object' || doc.schema !== 'openbank.product-behaviour-diff.v1' ||
    typeof doc.valid !== 'boolean' || typeof doc.identical !== 'boolean' || !doc.aggregate ||
    !Array.isArray(doc.accounts)) {
    return { state: 'error', failure: 'malformed', message: 'response is not an openbank.product-behaviour-diff.v1 document' }
  }
  const diff = doc as BehaviourDiffDocument
  if (!diff.valid) {
    return { state: 'error', failure: 'invalid_diff', message: 'the backtest reported an interpreter defect (valid=false)' }
  }
  return diff.identical ? { state: 'identical', diff } : { state: 'changed', diff }
}

/** Sort a failed call. Never returns an `identical` view. */
export function viewOfBacktestError(error: unknown): BacktestView {
  const message = error instanceof Error ? error.message : String(error)
  if (!(error instanceof CatalogV2Error)) return { state: 'error', failure: 'unavailable', message }
  const { status, kind } = error
  if (kind === 'unauthorized') return { state: 'error', failure: 'unauthorized', status, message }
  if (kind === 'not_deployed' || kind === 'scaled_to_zero' || kind === 'unreachable' || kind === 'discovery_unavailable') {
    return { state: 'error', failure: 'unavailable', status, message }
  }
  if (status === 400) return { state: 'error', failure: 'bad_request', status, message }
  if (status === 404) return { state: 'error', failure: 'not_found', status, message }
  if (status === 409) return { state: 'error', failure: 'conflict', status, message }
  if (status === 429) return { state: 'error', failure: 'busy', status, message }
  return { state: 'error', failure: 'server_error', status, message }
}

export type PortfolioParse = { ok: true; portfolio: Record<string, unknown> } | { ok: false; error: string }

/** JSON syntax only; whether the portfolio is acceptable is the server's call. */
export function parsePortfolioText(text: string): PortfolioParse {
  let value: unknown
  try {
    value = JSON.parse(text)
  } catch (error) {
    return { ok: false, error: error instanceof Error ? error.message : String(error) }
  }
  if (!value || typeof value !== 'object' || Array.isArray(value)) return { ok: false, error: 'a portfolio is a JSON object' }
  return { ok: true, portfolio: value as Record<string, unknown> }
}
