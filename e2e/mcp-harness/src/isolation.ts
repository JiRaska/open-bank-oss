// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
//
// Issue #16617 layer 8 / journey catalog `mcp-customer-read` falsification: a second party's data
// must never come back. Every assertion here compares the server's answer with the GRANTED set the
// fixture declares, so a server that returns the right account plus one extra fails, and a server
// that answers a foreign read with anything but the precise refusal fails. Error messages name the
// count of offending items only — never an account ID, IBAN or amount (data minimisation).
import { readWrappedToolData } from './proposal-receipt.ts'

/** The text McpCustomerBranch returns for an account the grant does not cover (NOT_PERMITTED). */
export const NOT_PERMITTED = 'Not permitted'

const ids = (items: unknown[], field: string): unknown[] => items.map((i) => (i as Record<string, unknown> | null)?.[field])

function arrayField(content: unknown, field: string, tool: string): unknown[] {
  const payload = readWrappedToolData(content) as Record<string, unknown> | null
  const items = payload?.[field]
  if (!Array.isArray(items)) throw new Error(`${tool} result has no ${field} array`)
  return items
}

/** list_accounts: non-empty, and every account is one the customer granted to this connection. */
export function assertOnlyGrantedAccounts(content: unknown, granted: ReadonlySet<string>): number {
  const accounts = arrayField(content, 'accounts', 'list_accounts')
  if (accounts.length === 0) throw new Error('list_accounts returned no account for a granted connection')
  const foreign = ids(accounts, 'accountId').filter((id) => typeof id !== 'string' || !granted.has(id)).length
  if (foreign) throw new Error(`list_accounts returned ${foreign} account(s) outside the granted set`)
  return accounts.length
}

/** get_balance: every balance row belongs to a granted account. */
export function assertBalancesGranted(content: unknown, granted: ReadonlySet<string>): number {
  const balances = arrayField(content, 'balances', 'get_balance')
  if (balances.length === 0) throw new Error('get_balance returned no balance for a granted account')
  const foreign = ids(balances, 'accountId').filter((id) => typeof id !== 'string' || !granted.has(id)).length
  if (foreign) throw new Error(`get_balance returned ${foreign} balance(s) outside the granted set`)
  return balances.length
}

/**
 * list_transactions: the page is present and every transaction touches the account that was asked
 * for (as source or target). A transfer to a third party is the customer's own data; a row where
 * neither side is the requested account is somebody else's.
 */
export function assertTransactionsOfAccount(content: unknown, accountId: string): number {
  const rows = arrayField(content, 'data', 'list_transactions')
  const foreign = rows.filter((row) => {
    const r = row as Record<string, unknown> | null
    return r?.sourceAccountId !== accountId && r?.targetAccountId !== accountId
  }).length
  if (foreign) throw new Error(`list_transactions returned ${foreign} transaction(s) not on the requested account`)
  return rows.length
}

/** A read of a second party's account: a tool error whose ONLY content is the precise refusal. */
export function assertForeignReadRefused(result: { isError?: unknown; content?: unknown; structuredContent?: unknown }): void {
  if (result.isError !== true) throw new Error('a foreign account read was answered without a tool error')
  if (result.structuredContent !== undefined) throw new Error('a refused foreign read carried structuredContent')
  const texts = Array.isArray(result.content) ? result.content.map((c: { text?: unknown }) => c?.text) : []
  if (texts.length !== 1 || texts[0] !== NOT_PERMITTED) {
    throw new Error(`a foreign account read was refused with an unexpected error (expected exactly "${NOT_PERMITTED}")`)
  }
}
