// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * Form-shaped views of filed reports, built ONLY from the attested artefact text.
 *
 * Two kinds, deliberately different:
 * - FINREP templates have an official tabular layout (EBA Reporting Framework annotated templates:
 *   row/column codes and labels). The layout below is data; the code only places the frozen
 *   figures into it. A cell the package carries but the layout does not know is never dropped:
 *   it is listed under "not in layout", so the view can never hide a filed figure.
 * - Statutory (ČNB, GSFT, CRS/FATCA) returns are filed as data, not as a printed form, so they are
 *   shown as a datapoint table. Drawing them as a "form" would invent a layout that does not exist.
 */

export type LayoutRow = { code: string; label: string; indent: number; total?: boolean }
export type TemplateLayout = { templateId: string; title: string; columns: { code: string; label: string }[]; rows: LayoutRow[] }

const r = (code: string, label: string, indent = 0, total = false): LayoutRow => ({ code, label, indent, total })

/**
 * Row codes and labels are verbatim from the EBA annotated table layout, FINREP 4.2 (FINREP9),
 * in the annotated-templates package pinned by sha256 in finrep-service's
 * `src/test/resources/eba/reporting-framework-4.2-datapoints.json`; every row the finrep mappers
 * emit was checked there against its datapoint id. Only emitted rows plus their structural
 * parents are listed; unreported rows show as empty.
 */
export const FINREP_LAYOUTS: Record<string, TemplateLayout> = {
  'F01.01': {
    templateId: 'F01.01',
    title: 'F 01.01 - Balance Sheet Statement: assets',
    columns: [{ code: 'c0010', label: 'Carrying amount' }],
    rows: [
      r('r0010', 'Cash, cash balances at central banks and other demand deposits'),
      r('r0020', 'Cash on hand', 1),
      r('r0030', 'Cash balances at central banks', 1),
      r('r0040', 'Other demand deposits', 1),
      r('r0050', 'Financial assets held for trading'),
      r('r0141', 'Financial assets at fair value through other comprehensive income'),
      r('r0181', 'Financial assets at amortised cost'),
      r('r0182', 'Debt securities', 1),
      r('r0183', 'Loans and advances', 1),
      r('r0360', 'Other assets'),
      r('r0370', 'Non-current assets and disposal groups classified as held for sale'),
      r('r0380', 'Total assets', 0, true),
    ],
  },
  'F01.02': {
    templateId: 'F01.02',
    title: 'F 01.02 - Balance Sheet Statement: liabilities',
    columns: [{ code: 'c0010', label: 'Carrying amount' }],
    rows: [
      r('r0010', 'Financial liabilities held for trading'),
      r('r0110', 'Financial liabilities measured at amortised cost'),
      r('r0120', 'Deposits', 1),
      r('r0130', 'Debt securities issued', 1),
      r('r0140', 'Other financial liabilities', 1),
      r('r0150', 'Derivatives – Hedge accounting'),
      r('r0170', 'Provisions'),
      r('r0240', 'Tax liabilities'),
      r('r0250', 'Current tax liabilities', 1),
      r('r0260', 'Deferred tax liabilities', 1),
      r('r0280', 'Other liabilities'),
      r('r0300', 'Total liabilities', 0, true),
    ],
  },
  'F01.03': {
    templateId: 'F01.03',
    title: 'F 01.03 - Balance Sheet Statement: equity',
    columns: [{ code: 'c0010', label: 'Carrying amount' }],
    rows: [
      r('r0010', 'Capital'),
      r('r0020', 'Paid up capital', 1),
      r('r0030', 'Unpaid capital which has been called up', 1),
      r('r0040', 'Share premium'),
      r('r0070', 'Other equity instruments issued'),
      r('r0090', 'Accumulated other comprehensive income'),
      r('r0190', 'Retained earnings'),
      r('r0200', 'Revaluation reserves'),
      r('r0210', 'Other reserves'),
      r('r0240', '(-) Treasury shares'),
      r('r0250', 'Profit or loss attributable to Owners of the parent'),
      r('r0260', '(-) Interim dividends'),
      r('r0300', 'Total equity', 0, true),
      r('r0310', 'Total equity and total liabilities', 0, true),
    ],
  },
  'F02.00': {
    templateId: 'F02.00',
    title: 'F 02.00 - Statement of profit or loss',
    columns: [{ code: 'c0010', label: 'Current period' }],
    rows: [
      r('r0010', 'Interest income'),
      r('r0051', 'Financial assets at amortised cost', 1),
      r('r0090', '(Interest expense)'),
      r('r0120', '(Financial liabilities measured at amortised cost)', 1),
      r('r0200', 'Fee and commission income'),
      r('r0210', '(Fee and commission Expenses)'),
      r('r0310', 'Exchange differences [gain or (-) loss], net'),
      r('r0355', 'TOTAL OPERATING INCOME, NET', 0, true),
      r('r0460', '(Impairment or (-) reversal of impairment on financial assets not measured at fair value through profit or loss)'),
      r('r0491', '(Financial assets at amortised cost)', 1),
      r('r0610', 'Profit or (-) loss before tax from continuing operations', 0, true),
      r('r0630', 'Profit or (-) loss after tax from continuing operations', 0, true),
      r('r0670', 'Profit or (-) loss for the year', 0, true),
      r('r0690', 'Attributable to owners of the parent', 1),
    ],
  },
  // F 12.01 is table F_12.01.a (IFRS). F 12.00, the national GAAP variant, is not reported by an IFRS bank.
  'F12.01': {
    templateId: 'F12.01',
    title: 'F 12.01 - Movements in allowances and provisions for credit losses',
    columns: [
      { code: 'c0010', label: 'Opening balance' },
      { code: 'c0020', label: 'Increases due to origination and acquisition' },
      { code: 'c0030', label: 'Decreases due to derecognition' },
      { code: 'c0040', label: 'Changes due to change in credit risk (net)' },
      { code: 'c0050', label: 'Changes due to modifications without derecognition (net)' },
      { code: 'c0070', label: 'Changes due to update in the estimation methodology (net)' },
      { code: 'c0080', label: 'Decrease due to write-offs' },
      { code: 'c0090', label: 'Other adjustments' },
      { code: 'c0100', label: 'Closing balance' },
      { code: 'c0110', label: 'Recoveries of previously written-off amounts' },
      { code: 'c0120', label: 'Amounts written off directly to profit or loss' },
      { code: 'c0125', label: 'Gains or losses on derecognition of debt instruments' },
    ],
    rows: [
      r('r0010', 'Allowances for financial assets without increase in credit risk (Stage 1)', 0, true),
      r('r0080', 'Loans and advances', 1),
      r('r0180', 'Allowances for debt instruments with significant increase in credit risk (Stage 2)', 0, true),
      r('r0250', 'Loans and advances', 1),
      r('r0360', 'Allowances for credit-impaired debt instruments (Stage 3)', 0, true),
      r('r0430', 'Loans and advances', 1),
      r('r0520', 'Total allowance for debt instruments', 0, true),
    ],
  },
  'F12.02': {
    templateId: 'F12.02',
    title: 'F 12.02 - Transfers between impairment stages (gross basis)',
    columns: [
      { code: 'c0010', label: 'To Stage 2 from Stage 1' },
      { code: 'c0020', label: 'To Stage 1 from Stage 2' },
      { code: 'c0030', label: 'To Stage 3 from Stage 2' },
      { code: 'c0040', label: 'To Stage 2 from Stage 3' },
      { code: 'c0050', label: 'To Stage 3 from Stage 1' },
      { code: 'c0060', label: 'To Stage 1 from Stage 3' },
    ],
    rows: [r('r0070', 'Loans and advances')],
  },
  // F 18.00 / F 19.00: the EBA column headers are nested; the labels here flatten that nesting.
  'F18.00': {
    templateId: 'F18.00',
    title: 'F 18.00 - Performing and non-performing exposures',
    columns: [
      { code: 'c0010', label: 'Gross carrying amount' },
      { code: 'c0020', label: 'Performing' },
      { code: 'c0030', label: 'Performing: not past due or past due <= 30 days' },
      { code: 'c0055', label: 'Performing: past due > 30 days <= 90 days' },
      { code: 'c0056', label: 'Performing: stage 1' },
      { code: 'c0057', label: 'Performing: stage 2' },
      { code: 'c0060', label: 'Non-performing' },
      { code: 'c0070', label: 'Non-performing: unlikely to pay, not past due or past due <= 90 days' },
      { code: 'c0080', label: 'Non-performing: past due > 90 days <= 180 days' },
      { code: 'c0090', label: 'Non-performing: past due > 180 days <= 1 year' },
      { code: 'c0101', label: 'Non-performing: past due > 1 year <= 2 years' },
      { code: 'c0102', label: 'Non-performing: past due > 2 years <= 5 years' },
      { code: 'c0106', label: 'Non-performing: past due > 5 years <= 7 years' },
      { code: 'c0107', label: 'Non-performing: past due > 7 years' },
      { code: 'c0110', label: 'Non-performing: of which defaulted' },
      { code: 'c0121', label: 'Non-performing: of which stage 3' },
      { code: 'c0130', label: 'Accumulated impairment' },
      { code: 'c0140', label: 'Impairment: performing' },
      { code: 'c0910', label: 'Impairment: performing, past due > 30 days <= 90 days' },
      { code: 'c0141', label: 'Impairment: performing, stage 1' },
      { code: 'c0142', label: 'Impairment: performing, stage 2' },
      { code: 'c0150', label: 'Impairment: non-performing' },
      { code: 'c0160', label: 'Impairment: non-performing, unlikely to pay, <= 90 days' },
      { code: 'c0170', label: 'Impairment: non-performing, > 90 days <= 180 days' },
      { code: 'c0180', label: 'Impairment: non-performing, > 180 days <= 1 year' },
      { code: 'c0191', label: 'Impairment: non-performing, > 1 year <= 2 years' },
      { code: 'c0192', label: 'Impairment: non-performing, > 2 years <= 5 years' },
      { code: 'c0196', label: 'Impairment: non-performing, > 5 years <= 7 years' },
      { code: 'c0197', label: 'Impairment: non-performing, > 7 years' },
      { code: 'c0951', label: 'Impairment: non-performing, stage 3' },
      { code: 'c0201', label: 'Collateral received: performing' },
      { code: 'c0200', label: 'Collateral received: non-performing' },
      { code: 'c0205', label: 'Financial guarantees received: performing' },
      { code: 'c0210', label: 'Financial guarantees received: non-performing' },
    ],
    rows: [r('r0070', 'Loans and advances')],
  },
  'F19.00': {
    templateId: 'F19.00',
    title: 'F 19.00 - Forborne exposures',
    columns: [
      { code: 'c0010', label: 'Gross carrying amount with forbearance measures' },
      { code: 'c0020', label: 'Performing' },
      { code: 'c0030', label: 'Performing: modified terms and conditions' },
      { code: 'c0050', label: 'Performing: under probation, reclassified from non-performing' },
      { code: 'c0060', label: 'Non-performing' },
      { code: 'c0070', label: 'Non-performing: modified terms and conditions' },
      { code: 'c0090', label: 'Non-performing: of which defaulted' },
      { code: 'c0100', label: 'Non-performing: of which impaired' },
      { code: 'c0110', label: 'Non-performing: non-performing prior to forbearance' },
      { code: 'c0120', label: 'Accumulated impairment' },
      { code: 'c0130', label: 'Impairment: performing' },
      { code: 'c0140', label: 'Impairment: non-performing' },
      { code: 'c0150', label: 'Impairment: non-performing, modified terms and conditions' },
      { code: 'c0170', label: 'Collateral received' },
      { code: 'c0175', label: 'Collateral received: non-performing' },
      { code: 'c0180', label: 'Financial guarantees received' },
      { code: 'c0185', label: 'Financial guarantees received: non-performing' },
    ],
    rows: [r('r0070', 'Loans and advances')],
  },
}

export type FinrepCell = { row: string; col: string; currency: string; value: string }
export type FinrepPackage = {
  templateId: string; period: string; revision: string; framework: string; dpm: string; taxonomy: string
  cells: FinrepCell[]
}

/** Parses the frozen package (`manifest=a|b|...` then `row|col|ccy=value` lines). Null when malformed. */
export function parseFinrepPackage(text: string): FinrepPackage | null {
  const lines = text.split('\n').filter(l => l.length > 0)
  const head = lines.shift()
  if (!head?.startsWith('manifest=')) return null
  const m = head.slice('manifest='.length).split('|')
  if (m.length < 6) return null
  const cells: FinrepCell[] = []
  for (const line of lines) {
    const match = /^([^|=]+)\|([^|=]+)\|([^|=]+)=(.+)$/.exec(line)
    if (!match) return null
    cells.push({ row: match[1], col: match[2], currency: match[3], value: match[4] })
  }
  return { templateId: m[0], period: m[1], revision: m[2], framework: m[3], dpm: m[4], taxonomy: m[5], cells }
}

export type FormRow = LayoutRow & { values: (FinrepCell | null)[] }
export type FinrepForm = { layout: TemplateLayout | null; pkg: FinrepPackage; rows: FormRow[]; unplaced: FinrepCell[] }

/** Places every package cell; whatever the layout cannot place is returned in `unplaced`, never dropped. */
export function buildFinrepForm(pkg: FinrepPackage): FinrepForm {
  const layout = FINREP_LAYOUTS[pkg.templateId] ?? null
  if (!layout) return { layout, pkg, rows: [], unplaced: pkg.cells }
  const placed = new Set<FinrepCell>()
  const rows = layout.rows.map(row => ({
    ...row,
    values: layout.columns.map(col => {
      const cell = pkg.cells.find(c => c.row === row.code && c.col === col.code) ?? null
      if (cell) placed.add(cell)
      return cell
    }),
  }))
  return { layout, pkg, rows, unplaced: pkg.cells.filter(c => !placed.has(c)) }
}

export type StatutoryView = { header: [string, string][]; datapoints: [string, string][]; other: string[] }

const HEADER_KEYS = new Set(['catalogue', 'return', 'entity', 'period', 'revision', 'lines'])

/** Statutory canonical content: header keys, then `datapoint=value`; anything else kept verbatim. */
export function parseStatutoryArtefact(text: string): StatutoryView {
  const view: StatutoryView = { header: [], datapoints: [], other: [] }
  for (const line of text.split('\n')) {
    if (!line) continue
    const eq = line.indexOf('=')
    const key = eq > 0 ? line.slice(0, eq) : ''
    if (HEADER_KEYS.has(key)) view.header.push([key, line.slice(eq + 1)])
    else if (eq > 0 && /^[A-Za-z0-9_.:-]+$/.test(key) && /^-?\d+(\.\d+)?$/.test(line.slice(eq + 1))) {
      view.datapoints.push([key, line.slice(eq + 1)])
    } else view.other.push(line)
  }
  return view
}

/** Exact decimal string grouped for reading; never converted through a float. */
export function formatAmount(value: string): string {
  const neg = value.startsWith('-')
  const [int, frac] = (neg ? value.slice(1) : value).split('.')
  const grouped = int.replace(/\B(?=(\d{3})+(?!\d))/g, '\u00a0')
  return (neg ? '-' : '') + grouped + (frac ? `,${frac}` : '')
}
