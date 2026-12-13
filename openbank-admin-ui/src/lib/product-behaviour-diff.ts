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
  | 'timeout'        // the call ran past the client budget (kept under the BFF proxy's own 10 s abort)
  | 'server_error'   // 5xx
  | 'invalid_diff'   // 200 with valid=false: an interpreter defect, never a result (ADR-0352)
  | 'malformed'      // 200 whose body is not a behaviour-diff.v1 document

export type BacktestView =
  | { state: 'identical'; diff: BehaviourDiffDocument }
  | { state: 'changed'; diff: BehaviourDiffDocument }
  | { state: 'error'; failure: BacktestFailure; status?: number; message: string }

const isObj = (v: unknown): v is Record<string, unknown> => Boolean(v) && typeof v === 'object' && !Array.isArray(v)
const isStr = (v: unknown): v is string => typeof v === 'string'
const isInt = (v: unknown): v is number => typeof v === 'number' && Number.isInteger(v)
const isBool = (v: unknown): v is boolean => typeof v === 'boolean'
const isArr = <T>(v: unknown, item: (x: unknown) => x is T): v is T[] => Array.isArray(v) && v.every(item)
const isRevision = (v: unknown): v is RevisionRef => isObj(v) && isStr(v.productCode) && isStr(v.revisionHash) && isInt(v.irVersion)
const isPair = (v: unknown): v is Pair => isObj(v) && isStr(v.a) && isStr(v.b) && isStr(v.delta)
const isMovement = (v: unknown): v is Movement => isObj(v) && isStr(v.debit) && isStr(v.credit) && isStr(v.net)
const isPosted = (v: unknown): v is PostedRow =>
  isObj(v) && isStr(v.ruleId) && isStr(v.accountingClass) && isMovement(v.a) && isMovement(v.b) && isStr(v.deltaNet)
const isCount = (v: unknown): v is CountRow =>
  isObj(v) && isStr(v.ruleId) && isStr(v.kind) && isInt(v.a) && isInt(v.b) && isInt(v.delta)
const isAccount = (v: unknown): v is AccountRow =>
  isObj(v) && isStr(v.account) && isPair(v.outcome) && isPair(v.finalBalance) &&
  isObj(v.rejectedPostings) && isInt(v.rejectedPostings.a) && isInt(v.rejectedPostings.b) &&
  isBool(v.signChanged) && isBool(v.thresholdCrossed) && isArr(v.posted, isPosted) && isArr(v.instructionCounts, isCount)
const isConservation = (v: unknown) => isObj(v) && isBool(v.conserved)

/**
 * Structural check of every member the schema requires and the panel renders, recursively. It
 * checks shapes only (no amount arithmetic, no IR); anything short of it is `malformed`.
 */
export function isBehaviourDiffDocument(v: unknown): v is BehaviourDiffDocument {
  return isObj(v) && v.schema === 'openbank.product-behaviour-diff.v1' &&
    isRevision(v.revisionA) && isRevision(v.revisionB) &&
    isObj(v.range) && isStr(v.range.from) && isStr(v.range.to) && isStr(v.range.zone) && isInt(v.range.days) &&
    isObj(v.portfolio) && isInt(v.portfolio.accounts) && (v.portfolio.seed === null || isStr(v.portfolio.seed)) &&
    isStr(v.materialityThreshold) && isBool(v.valid) && isBool(v.identical) && isInt(v.changedAccounts) &&
    isObj(v.aggregate) && isPair(v.aggregate.outcome) && isArr(v.aggregate.posted, isPosted) &&
    isArr(v.aggregate.instructionCounts, isCount) &&
    isArr(v.signChanged, isStr) && isArr(v.thresholdCrossed, isStr) && isArr(v.accounts, isAccount) &&
    isObj(v.conservation) && isConservation(v.conservation.a) && isConservation(v.conservation.b)
}

/** Sort a 200 body. Anything that is not a well-formed, valid diff is an error. */
export function viewOfBacktestResponse(body: unknown): BacktestView {
  // valid=false is reported before the full shape check so an interpreter defect is named as such.
  if (isObj(body) && body.schema === 'openbank.product-behaviour-diff.v1' && body.valid === false) {
    return { state: 'error', failure: 'invalid_diff', message: 'the backtest reported an interpreter defect (valid=false)' }
  }
  if (!isBehaviourDiffDocument(body)) {
    return { state: 'error', failure: 'malformed', message: 'response is not a complete openbank.product-behaviour-diff.v1 document' }
  }
  if (!body.valid) {
    return { state: 'error', failure: 'invalid_diff', message: 'the backtest reported an interpreter defect (valid=false)' }
  }
  return body.identical ? { state: 'identical', diff: body } : { state: 'changed', diff: body }
}

/** Sort a failed call. Never returns an `identical` view. */
export function viewOfBacktestError(error: unknown): BacktestView {
  const message = error instanceof Error ? error.message : String(error)
  const name = error instanceof Error || (typeof DOMException !== 'undefined' && error instanceof DOMException) ? (error as Error).name : ''
  if (name === 'TimeoutError') return { state: 'error', failure: 'timeout', message }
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
