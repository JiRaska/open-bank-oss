// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import Link from 'next/link'
import { useMemo, useRef, useState } from 'react'
import * as Dialog from '@radix-ui/react-dialog'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { bi, localize, pick, type Localized } from '@/lib/i18n/bilingual'
import { classifyBffFailure, svcUrl, type BffFailure } from '@/lib/services/bff'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { blockReasonCopy, evaluateExportReadiness, type BalanceVerdict } from '@/lib/regulatory/exportReadiness'
import { Ban } from 'lucide-react'
import { FileText, CheckCircle2, AlertTriangle, ExternalLink, Calendar, Check, Eye, X, Table as TableIcon, FileJson, FileSpreadsheet, RefreshCw } from 'lucide-react'
import { ProvenanceBadge } from '@/components/balance-sheet/ProvenanceBadge'
import {
  defaultPeriod, isGeneratedReportId, nextDeadline, periodKindOf, selectablePeriods,
  type DeadlineRule, type GeneratedReport,
} from '@/lib/regulatory/generatedReports'
import { PageHeader } from '@/components/ui/PageHeader'
import { OverduePanel } from '@/components/regulatory/OverduePanel'

type Report = Localized<(typeof REPORT_CATALOG)[number]>

// A single, shared shape for what an export contains — used both to render the
// visual preview table and to serialise to JSON/CSV, so the operator sees
// exactly what will be downloaded (no drift between preview and file).
interface ExportRow {
  field: string
  value: string
}

interface RegulatoryCell {
  rowRef: string
  colRef: string
  value: number
  currency: string
  label?: string
  isDataGap?: boolean
  gapReason?: string | null
  /** A non-numeric value from a generated report (identifier, date, name), rendered verbatim. */
  text?: string
}

interface RegulatoryTemplate {
  templateId: string
  period: string
  cells: RegulatoryCell[]
  isBalanced?: boolean
  /** Which of the two independent balance verdicts objected (finrep, issue #6011). */
  balanceVerdict?: BalanceVerdict
  hasDataGaps?: boolean
  /** FINREP: why official cells are missing or incomplete, one finding per cause. */
  dataGaps?: { code: string; affectedScope: string; reason: string }[]
  /** finrep 1.14.0: the risk-engine snapshot run the figures came from, and its provenance (ADR-0313 D13). */
  sourceRunId?: string
  provenance?: 'synthetic' | 'production'
}

// A genuine backend answer that a COREP template id is unknown or not yet implemented there —
// distinct from `not_deployed` (the whole finrep-service is missing from this environment) and
// from `not_found` (a real 404 for something else). `CorepService.getTemplate` on main throws
// `IllegalArgumentException` for an id its `when` does not match, which libs-runtime maps to 400;
// an unmatched route on an older/newer contract could equally answer a plain 404. Both mean the
// same thing to an operator: the shape exists in this UI's catalogue, the backend side of it does
// not exist yet.
type TemplateNotDeployedKind = 'template_not_deployed'

type PreviewData =
  | { status: 'idle' | 'loading' }
  | { status: 'unavailable'; kind: BffFailure | TemplateNotDeployedKind }
  | { status: 'no-periods' }
  | { status: 'unsupported' }
  | { status: 'ready'; templates: RegulatoryTemplate[]; evidence: Evidence; sources?: string[] }

// FROZEN / LIVE_PREVIEW: finrep over the sealed or the working trial balance. GENERATED: a
// catalogue report aggregated from the operational systems of record over a CLOSED period
// (`/api/regulatory/returns`); a generated report over a running period is LIVE_PREVIEW.
type Evidence = 'FROZEN' | 'LIVE_PREVIEW' | 'GENERATED'

type TemplateLoadResult = { template: RegulatoryTemplate } | { kind: BffFailure | TemplateNotDeployedKind }

const TEMPLATE_PATHS: Record<string, string[]> = {
  'cnb-finrep': [
    '/api/v1/finrep/templates/F01.01',
    '/api/v1/finrep/templates/F01.02',
    '/api/v1/finrep/templates/F01.03',
    '/api/v1/finrep/templates/F02.00',
  ],
  // Its own report: both templates always carry data gaps, which must not block the export of the
  // balance sheet and the income statement above.
  'cnb-finrep-credit-quality': ['/api/v1/finrep/templates/F18.00', '/api/v1/finrep/templates/F19.00'],
  // Its own report for the same reason. F12.01 also needs every month of the year closed, like F02.00.
  'cnb-finrep-loss-allowance': ['/api/v1/finrep/templates/F12.01', '/api/v1/finrep/templates/F12.02'],
  // C_02.00 (Own Funds Requirements) shares the C_01.00 render/export path — same CorepCell shape
  // (rowRef/colRef/label/value/isDataGap/gapReason).
  'cnb-capital': ['/api/v1/corep/templates/C_01.00', '/api/v1/corep/templates/C_02.00'],
  // LCR group (Delegated Regulation (EU) 2015/61): C_72.00 buffer assets, C_73.00 outflows,
  // C_74.00 inflows, C_76.00 the LCR calculation itself (#11053/#11098/#11100/#11112). Same
  // CorepCell shape as cnb-capital, with one difference: C_76.00's r0030 (the ratio) carries unit
  // `%` in `currency` rather than an ISO code — `cellValueText` below renders that as a
  // percentage, never as "% 123.45". Until all four finrep PRs are merged, a fetch here answers
  // 400/404 for an unknown template id, rendered as `template_not_deployed` below rather than a
  // generic error.
  'cnb-lcr': [
    '/api/v1/corep/templates/C_72.00',
    '/api/v1/corep/templates/C_73.00',
    '/api/v1/corep/templates/C_74.00',
    '/api/v1/corep/templates/C_76.00',
  ],
}

// This is the canonical environment tag already embedded in the browser bundle. Unknown
// environments fail safe as non-production: missing deployment metadata must never remove a
// TEST_ONLY mark from a regulatory artefact.
const DEPLOYMENT_ENVIRONMENT = process.env.NEXT_PUBLIC_GLITCHTIP_ENVIRONMENT?.trim() || 'unknown'
const IS_TEST_ENVIRONMENT = DEPLOYMENT_ENVIRONMENT !== 'production'

/** @czech-artefact FINREP cell names as filed with the CNB; used only in the Czech export artefact. */
const CELL_LABELS: Record<string, string> = {
  'F01.01:r0010:c0010': 'Hotovost, centrální banky a vklady na požádání',
  'F01.01:r0040:c0010': 'Ostatní vklady na požádání',
  'F01.01:r0181:c0010': 'Finanční aktiva v naběhlé hodnotě',
  'F01.01:r0183:c0010': 'Úvěry a pohledávky',
  'F01.01:r0360:c0010': 'Ostatní aktiva',
  'F01.01:r0380:c0010': 'Celková aktiva',
  'F01.02:r0110:c0010': 'Finanční závazky v naběhlé hodnotě',
  'F01.02:r0120:c0010': 'Vklady klientů',
  'F01.02:r0240:c0010': 'Daňové závazky',
  'F01.02:r0250:c0010': 'Splatná daň',
  'F01.02:r0300:c0010': 'Celkové závazky',
  'F01.03:r0010:c0010': 'Kapitál',
  'F01.03:r0020:c0010': 'Splacený kapitál',
  'F01.03:r0040:c0010': 'Emisní ážio',
  'F01.03:r0070:c0010': 'Ostatní vydané kapitálové nástroje',
  'F01.03:r0190:c0010': 'Nerozdělený zisk',
  'F01.03:r0210:c0010': 'Ostatní rezervy',
  'F01.03:r0250:c0010': 'Zisk nebo ztráta vlastníků mateřské společnosti',
  'F01.03:r0300:c0010': 'Celkový vlastní kapitál',
  'F01.03:r0310:c0010': 'Celkový vlastní kapitál a závazky',
  'F02.00:r0010:c0010': 'Úrokové výnosy',
  'F02.00:r0051:c0010': 'Úrokové výnosy z aktiv v naběhlé hodnotě',
  'F02.00:r0090:c0010': 'Úrokové náklady',
  'F02.00:r0120:c0010': 'Úrokové náklady ze závazků v naběhlé hodnotě',
  'F02.00:r0200:c0010': 'Výnosy z poplatků a provizí',
  'F02.00:r0310:c0010': 'Kurzové rozdíly',
  'F02.00:r0355:c0010': 'Čistý provozní výnos',
  'F02.00:r0460:c0010': 'Znehodnocení finančních aktiv',
  'F02.00:r0491:c0010': 'Znehodnocení aktiv v naběhlé hodnotě',
  'F02.00:r0610:c0010': 'Zisk před zdaněním z pokračujících činností',
  'F02.00:r0630:c0010': 'Zisk po zdanění z pokračujících činností',
  'F02.00:r0670:c0010': 'Zisk / ztráta za období',
  'F02.00:r0690:c0010': 'Zisk / ztráta vlastníků mateřské společnosti',
  'F12.01:r0080:c0010': 'Opravné položky k úvěrům, stupeň 1 – Počáteční stav',
  'F12.01:r0080:c0020': 'Opravné položky k úvěrům, stupeň 1 – Zvýšení z nově poskytnutých úvěrů',
  'F12.01:r0080:c0030': 'Opravné položky k úvěrům, stupeň 1 – Snížení z ukončených úvěrů',
  'F12.01:r0080:c0040': 'Opravné položky k úvěrům, stupeň 1 – Změna úvěrového rizika (netto)',
  'F12.01:r0080:c0080': 'Opravné položky k úvěrům, stupeň 1 – Snížení z odpisů',
  'F12.01:r0080:c0090': 'Opravné položky k úvěrům, stupeň 1 – Ostatní úpravy',
  'F12.01:r0080:c0100': 'Opravné položky k úvěrům, stupeň 1 – Konečný stav',
  'F12.01:r0250:c0010': 'Opravné položky k úvěrům, stupeň 2 – Počáteční stav',
  'F12.01:r0250:c0020': 'Opravné položky k úvěrům, stupeň 2 – Zvýšení z nově poskytnutých úvěrů',
  'F12.01:r0250:c0030': 'Opravné položky k úvěrům, stupeň 2 – Snížení z ukončených úvěrů',
  'F12.01:r0250:c0040': 'Opravné položky k úvěrům, stupeň 2 – Změna úvěrového rizika (netto)',
  'F12.01:r0250:c0080': 'Opravné položky k úvěrům, stupeň 2 – Snížení z odpisů',
  'F12.01:r0250:c0090': 'Opravné položky k úvěrům, stupeň 2 – Ostatní úpravy',
  'F12.01:r0250:c0100': 'Opravné položky k úvěrům, stupeň 2 – Konečný stav',
  'F12.01:r0430:c0010': 'Opravné položky k úvěrům, stupeň 3 – Počáteční stav',
  'F12.01:r0430:c0020': 'Opravné položky k úvěrům, stupeň 3 – Zvýšení z nově poskytnutých úvěrů',
  'F12.01:r0430:c0030': 'Opravné položky k úvěrům, stupeň 3 – Snížení z ukončených úvěrů',
  'F12.01:r0430:c0040': 'Opravné položky k úvěrům, stupeň 3 – Změna úvěrového rizika (netto)',
  'F12.01:r0430:c0080': 'Opravné položky k úvěrům, stupeň 3 – Snížení z odpisů',
  'F12.01:r0430:c0090': 'Opravné položky k úvěrům, stupeň 3 – Ostatní úpravy',
  'F12.01:r0430:c0100': 'Opravné položky k úvěrům, stupeň 3 – Konečný stav',
  'F12.02:r0070:c0010': 'Úvěry a pohledávky – Přesun ze stupně 1 do stupně 2',
  'F12.02:r0070:c0020': 'Úvěry a pohledávky – Přesun ze stupně 2 do stupně 1',
  'F12.02:r0070:c0030': 'Úvěry a pohledávky – Přesun ze stupně 2 do stupně 3',
  'F12.02:r0070:c0040': 'Úvěry a pohledávky – Přesun ze stupně 3 do stupně 2',
  'F12.02:r0070:c0050': 'Úvěry a pohledávky – Přesun ze stupně 1 do stupně 3',
  'F12.02:r0070:c0060': 'Úvěry a pohledávky – Přesun ze stupně 3 do stupně 1',
  'F18.00:r0070:c0010': 'Úvěry a pohledávky – Hrubá účetní hodnota',
  'F18.00:r0070:c0020': 'Úvěry a pohledávky – Výkonné',
  'F18.00:r0070:c0030': 'Úvěry a pohledávky – Výkonné: do 30 dnů po splatnosti',
  'F18.00:r0070:c0055': 'Úvěry a pohledávky – Výkonné: 31 až 90 dnů po splatnosti',
  'F18.00:r0070:c0056': 'Úvěry a pohledávky – Výkonné: stupeň 1',
  'F18.00:r0070:c0057': 'Úvěry a pohledávky – Výkonné: stupeň 2',
  'F18.00:r0070:c0060': 'Úvěry a pohledávky – Nevýkonné',
  'F18.00:r0070:c0070': 'Úvěry a pohledávky – Nevýkonné: pravděpodobně nesplatí, do 90 dnů po splatnosti',
  'F18.00:r0070:c0080': 'Úvěry a pohledávky – Nevýkonné: 91 až 180 dnů po splatnosti',
  'F18.00:r0070:c0090': 'Úvěry a pohledávky – Nevýkonné: 181 dnů až 1 rok po splatnosti',
  'F18.00:r0070:c0101': 'Úvěry a pohledávky – Nevýkonné: 1 až 2 roky po splatnosti',
  'F18.00:r0070:c0102': 'Úvěry a pohledávky – Nevýkonné: 2 až 5 let po splatnosti',
  'F18.00:r0070:c0106': 'Úvěry a pohledávky – Nevýkonné: 5 až 7 let po splatnosti',
  'F18.00:r0070:c0107': 'Úvěry a pohledávky – Nevýkonné: více než 7 let po splatnosti',
  'F18.00:r0070:c0110': 'Úvěry a pohledávky – Nevýkonné: z toho v selhání',
  'F18.00:r0070:c0121': 'Úvěry a pohledávky – Nevýkonné: z toho stupeň 3',
  'F18.00:r0070:c0130': 'Úvěry a pohledávky – Kumulované znehodnocení',
  'F18.00:r0070:c0140': 'Úvěry a pohledávky – Znehodnocení: výkonné',
  'F18.00:r0070:c0910': 'Úvěry a pohledávky – Znehodnocení: výkonné, 31 až 90 dnů po splatnosti',
  'F18.00:r0070:c0141': 'Úvěry a pohledávky – Znehodnocení: výkonné, stupeň 1',
  'F18.00:r0070:c0142': 'Úvěry a pohledávky – Znehodnocení: výkonné, stupeň 2',
  'F18.00:r0070:c0150': 'Úvěry a pohledávky – Znehodnocení: nevýkonné',
  'F18.00:r0070:c0160': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, do 90 dnů po splatnosti',
  'F18.00:r0070:c0170': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, 91 až 180 dnů po splatnosti',
  'F18.00:r0070:c0180': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, 181 dnů až 1 rok po splatnosti',
  'F18.00:r0070:c0191': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, 1 až 2 roky po splatnosti',
  'F18.00:r0070:c0192': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, 2 až 5 let po splatnosti',
  'F18.00:r0070:c0196': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, 5 až 7 let po splatnosti',
  'F18.00:r0070:c0197': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, více než 7 let po splatnosti',
  'F18.00:r0070:c0951': 'Úvěry a pohledávky – Znehodnocení: nevýkonné, stupeň 3',
  'F18.00:r0070:c0201': 'Úvěry a pohledávky – Přijaté zajištění: výkonné',
  'F18.00:r0070:c0200': 'Úvěry a pohledávky – Přijaté zajištění: nevýkonné',
  'F18.00:r0070:c0205': 'Úvěry a pohledávky – Přijaté finanční záruky: výkonné',
  'F18.00:r0070:c0210': 'Úvěry a pohledávky – Přijaté finanční záruky: nevýkonné',
  'F19.00:r0070:c0010': 'Úvěry a pohledávky – S úlevou: hrubá účetní hodnota',
  'F19.00:r0070:c0020': 'Úvěry a pohledávky – S úlevou: výkonné',
  'F19.00:r0070:c0030': 'Úvěry a pohledávky – S úlevou: výkonné, změna podmínek',
  'F19.00:r0070:c0050': 'Úvěry a pohledávky – S úlevou: výkonné ve zkušební době, dříve nevýkonné',
  'F19.00:r0070:c0060': 'Úvěry a pohledávky – S úlevou: nevýkonné',
  'F19.00:r0070:c0070': 'Úvěry a pohledávky – S úlevou: nevýkonné, změna podmínek',
  'F19.00:r0070:c0090': 'Úvěry a pohledávky – S úlevou: nevýkonné, z toho v selhání',
  'F19.00:r0070:c0100': 'Úvěry a pohledávky – S úlevou: nevýkonné, z toho znehodnocené',
  'F19.00:r0070:c0110': 'Úvěry a pohledávky – S úlevou: nevýkonné už před úlevou',
  'F19.00:r0070:c0120': 'Úvěry a pohledávky – S úlevou: kumulované znehodnocení',
  'F19.00:r0070:c0130': 'Úvěry a pohledávky – S úlevou: znehodnocení, výkonné',
  'F19.00:r0070:c0140': 'Úvěry a pohledávky – S úlevou: znehodnocení, nevýkonné',
  'F19.00:r0070:c0150': 'Úvěry a pohledávky – S úlevou: znehodnocení, nevýkonné, změna podmínek',
  'F19.00:r0070:c0170': 'Úvěry a pohledávky – S úlevou: přijaté zajištění',
  'F19.00:r0070:c0175': 'Úvěry a pohledávky – S úlevou: přijaté zajištění, nevýkonné',
  'F19.00:r0070:c0180': 'Úvěry a pohledávky – S úlevou: přijaté finanční záruky',
  'F19.00:r0070:c0185': 'Úvěry a pohledávky – S úlevou: přijaté finanční záruky, nevýkonné',
}

function cellLabel(template: RegulatoryTemplate, cell: RegulatoryCell): string {
  // A backend-supplied label (every COREP cell carries one; FINREP falls back to CELL_LABELS
  // above) is rendered VERBATIM — including a bracketed marker such as "[row code UNVERIFIED]".
  // Stripping or reformatting it here would hide a caveat the backend deliberately attached to
  // this specific row/column, which is exactly the kind of thing an operator reading a
  // regulatory preview must see, not have filtered out.
  return cell.label ?? CELL_LABELS[`${template.templateId}:${cell.rowRef}:${cell.colRef}`] ?? `${cell.rowRef} / ${cell.colRef}`
}

// A gap cell's `value` is a flagged, non-attested zero (openapi.yaml: "MUST NOT be read as an
// attested zero balance") — never render it as if it were a real monetary figure. Show the gap
// badge plus its reason instead of the underlying number; `money(cell.value, ...)` is used ONLY
// for a cell that is not a data gap.
function cellValueText(cell: RegulatoryCell): string {
  if (cell.isDataGap) {
    return cell.gapReason ? `DATOVÁ MEZERA — ${cell.gapReason}` : 'DATOVÁ MEZERA'
  }
  if (cell.text !== undefined) return cell.text
  // `ks` = a count (generated statistical reports), never money.
  if (cell.currency === 'ks') return new Intl.NumberFormat('cs-CZ', { maximumFractionDigits: 0 }).format(cell.value)
  // `currency` is reused by the backend as a general unit tag, not always an ISO code — COREP
  // C 76.00's r0030 (Liquidity coverage ratio) carries `%` there (finrep openapi.yaml's
  // `CorepCell.currency` has no enum restricting it). Render that as a percentage; everything
  // else is money as before.
  return cell.currency === '%' ? percent(cell.value) : money(cell.value, cell.currency)
}

function money(value: number, currency: string): string {
  return new Intl.NumberFormat('cs-CZ', { style: 'currency', currency, maximumFractionDigits: 2 }).format(value)
}

// The backend already scales the ratio to a percentage number (e.g. 123.45 meaning 123.45 %), so
// divide back to a fraction for Intl's `percent` style, which expects 1 = 100 %.
function percent(value: number): string {
  return new Intl.NumberFormat('cs-CZ', { style: 'percent', minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(value / 100)
}

/**
 * Classify a template-endpoint `Response`, distinguishing "this template id is not implemented
 * on the backend yet" from the generic BFF failure kinds. A plain `classifyBffFailure` call
 * cannot make that distinction: it reads 400 as `error` and a 404 with no proxy-shaped body as
 * `not_found`, both of which render as an unexplained failure even though the operator can do
 * nothing about either — the fix is on the backend, not in this browser tab. Only applied to the
 * per-template fetches (never the `/periods` call, whose 404s mean something else entirely).
 */
async function classifyTemplateFailure(res: Response): Promise<BffFailure | TemplateNotDeployedKind> {
  if (res.status === 400) return 'template_not_deployed'
  if (res.status === 404) {
    let error = ''
    try {
      const body = (await res.clone().json()) as { error?: unknown }
      if (typeof body?.error === 'string') error = body.error
    } catch {
      // non-JSON body — fall through, this is not the proxy's "Unknown service" shape
    }
    if (!error.startsWith('Unknown service')) return 'template_not_deployed'
  }
  return classifyBffFailure(res)
}

function lastCompletedMonthEnd(): string {
  const now = new Date()
  return new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), 0)).toISOString().slice(0, 10)
}

/** @czech-artefact The export is a Czech regulatory filing preview, independent of the UI language. */
function buildExportRows(shown: Report, data: PreviewData): ExportRow[] {
  // The artefact is a Czech regulatory filing preview regardless of the UI language.
  const catalogEntry = REPORT_CATALOG.find(r => r.id === shown.id)
  const report: Report = catalogEntry ? localize(catalogEntry, 'cs') : shown
  const meta: ExportRow[] = [
    { field: 'Klasifikace artefaktu', value: IS_TEST_ENVIRONMENT ? 'TEST_ONLY' : 'INTERNÍ REGULATORNÍ NÁHLED' },
    { field: 'Prostředí', value: DEPLOYMENT_ENVIRONMENT },
    {
      field: 'Povolené použití',
      value: IS_TEST_ENVIRONMENT
        ? 'TESTOVACÍ DATA — NESMÍ BÝT ODESLÁNO REGULÁTOROVI'
        : 'Interní kontrola; odeslání regulátorovi není připojeno',
    },
    { field: 'ID výkazu', value: report.id },
    { field: 'Název', value: report.name },
    { field: 'Autorita', value: report.authority },
    { field: 'Regulace', value: report.regulation },
    { field: 'Kód SDAT', value: report.sdatCode },
    { field: 'Frekvence', value: report.frequency },
    { field: 'Termín', value: report.deadline },
    { field: 'Datový zdroj', value: TEMPLATE_PATHS[report.id]
      ? 'Implementovaný náhled — data se ověřují při načtení'
      : isGeneratedReportId(report.id) ? 'Generovaný výkaz — agregace ze systémů záznamu při načtení' : 'Katalog — datový zdroj není připojen' },
    { field: 'Odeslání regulátorovi', value: 'Není připojeno' },
    { field: 'Příští termín', value: dueOf(report) },
  ]
  if (data.status === 'ready') {
    const rendered = data.templates.flatMap(template => [
      { field: `Šablona ${template.templateId}`, value: `Období ${template.period}${template.isBalanced === false ? ' · nevyvážená' : ''}${template.hasDataGaps ? ' · obsahuje datové mezery' : ''}` },
      ...(template.provenance === 'synthetic'
        ? [{ field: `${template.templateId} · Původ dat`, value: `SYNTETICKÁ DATA — riskový snímek ${template.sourceRunId ?? '—'}` }]
        : []),
      ...template.cells.map((cell) => ({
        field: `${template.templateId} · ${cellLabel(template, cell)}`,
        value: cellValueText(cell),
      })),
      ...(template.dataGaps ?? []).map(gap => ({
        field: `Datová mezera · ${gap.affectedScope}`,
        value: gap.reason,
      })),
    ])
    const source = data.sources
      ? `${data.sources.join(', ')} ← ${data.evidence === 'GENERATED' ? 'uzavřené období' : 'běžící období (PRACOVNÍ NÁHLED, měnitelné)'}`
      : data.evidence === 'FROZEN'
        ? 'finrep-service ← zmrazená ledger předvaha (FROZEN / LINES_V1)'
        : 'finrep-service ← živá ledger předvaha (PRACOVNÍ NÁHLED, měnitelná)'
    return [...meta, { field: 'Zdroj', value: source }, ...rendered]
  }
  const message = data.status === 'loading' || data.status === 'idle'
    ? 'Načítám…'
    : data.status === 'unsupported'
      ? 'Zatím není napojeno na datový zdroj'
      : 'Zdroj dat není dostupný'
  return [...meta, ...report.fields.map((field) => ({ field, value: message }))]
}

// RFC-4180-ish CSV escaping: wrap in quotes and double any embedded quote.
function csvCell(s: string): string {
  return `"${String(s).replace(/"/g, '""')}"`
}

function triggerDownload(filename: string, content: string, mime: string) {
  const blob = new Blob([content], { type: mime })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

// Catalogue entries carry { cs, en } for every user-visible field; the page resolves them
// with localize() for the active language, while the export artefact stays Czech (filed in Czech).
const REPORT_CATALOG = [
  {
    id: 'sdat-payments',
    name: bi('SDAT — Platební statistika', 'SDAT — Payment statistics'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('Vyhláška č. 314/2013 Sb.', 'Decree No. 314/2013 Coll.'),
    frequency: bi('Měsíčně', 'Monthly'),
    deadline: bi('15. den následujícího měsíce', '15th day of the following month'),
    deadlineRule: { kind: 'monthly-day', day: 15 } as DeadlineRule,
    description: bi('Statistika platebního styku — počty a objemy plateb dle kanálu, typu a měny', 'Payment statistics — payment counts and volumes by channel, type and currency'),
    sdatCode: 'PLAT',
    fields: [bi('Počet transakcí', 'Transaction count'), bi('Objem v CZK', 'Volume in CZK'), bi('Počet SEPA plateb', 'SEPA payment count'), bi('Počet domácích plateb', 'Domestic payment count'), bi('Počet přeshraničních plateb', 'Cross-border payment count')],
  },
  {
    id: 'sdat-accounts',
    name: bi('SDAT — Statistika vkladů', 'SDAT — Deposit statistics'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('Vyhláška č. 314/2013 Sb.', 'Decree No. 314/2013 Coll.'),
    frequency: bi('Měsíčně', 'Monthly'),
    deadline: bi('15. den následujícího měsíce', '15th day of the following month'),
    deadlineRule: { kind: 'monthly-day', day: 15 } as DeadlineRule,
    description: bi('Statistika vkladů a úvěrů — zůstatky, úrokové sazby, počty účtů', 'Deposit and loan statistics — balances, interest rates, account counts'),
    sdatCode: 'VKLA',
    fields: [bi('Celkové vklady CZK', 'Total deposits CZK'), bi('Celkové vklady EUR', 'Total deposits EUR'), bi('Průměrná úroková sazba', 'Average interest rate'), bi('Počet aktivních účtů', 'Active account count')],
  },
  {
    id: 'aml-far',
    name: bi('FAÚ — Hlášení podezřelých obchodů (SAR)', 'FAÚ — Suspicious activity report (SAR)'),
    authority: bi('FAÚ (Finanční analytický úřad)', 'FAÚ (Financial Analytical Office)'),
    regulation: bi('Zákon č. 253/2008 Sb. (AML zákon)', 'Act No. 253/2008 Coll. (AML Act)'),
    frequency: bi('Ad-hoc (do 24h od zjištění)', 'Ad-hoc (within 24h of detection)'),
    deadline: bi('Do 24 hodin', 'Within 24 hours'),
    deadlineRule: { kind: 'ad-hoc' } as DeadlineRule,
    description: bi('Hlášení podezřelých obchodů a transakcí dle AML zákona', 'Reporting of suspicious trades and transactions under the AML Act'),
    sdatCode: 'SAR',
    fields: [bi('ID zákazníka', 'Customer ID'), bi('Popis podezřelé aktivity', 'Description of suspicious activity'), bi('Výše transakce', 'Transaction amount'), bi('Datum zjištění', 'Detection date'), bi('Kontaktní osoba MLRO', 'MLRO contact person')],
  },
  {
    id: 'cnb-capital',
    name: bi('CNB — Kapitálová přiměřenost (COREP)', 'CNB — Capital adequacy (COREP)'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('CRR/CRD IV (EU 575/2013)', 'CRR/CRD IV (EU 575/2013)'),
    frequency: bi('Čtvrtletně', 'Quarterly'),
    deadline: bi('30 dní po konci čtvrtletí', '30 days after quarter end'),
    deadlineRule: { kind: 'days-after-quarter', days: 30 } as DeadlineRule,
    description: bi('Common Reporting — kapitálová přiměřenost, rizikové expozice, pákový poměr', 'Common Reporting — capital adequacy, risk exposures, leverage ratio'),
    sdatCode: 'COREP',
    fields: [bi('Tier 1 kapitál', 'Tier 1 capital'), bi('Tier 2 kapitál', 'Tier 2 capital'), bi('RWA', 'RWA'), bi('CAR ratio', 'CAR ratio'), bi('Leverage ratio', 'Leverage ratio')],
  },
  {
    id: 'cnb-finrep',
    name: bi('CNB — Finanční výkazy (FINREP)', 'CNB — Financial statements (FINREP)'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('IAS/IFRS + EBA ITS', 'IAS/IFRS + EBA ITS'),
    frequency: bi('Čtvrtletně', 'Quarterly'),
    // EBA remittance dates 12 May / 11 Aug / 11 Nov / 11 Feb = 42 days after quarter end
    // (register: cnb-finrep cadence).
    deadline: bi('Podle remitenčních dat EBA (12. 5., 11. 8., 11. 11., 11. 2.)', 'Per EBA remittance dates (12 May, 11 Aug, 11 Nov, 11 Feb)'),
    deadlineRule: { kind: 'days-after-quarter', days: 42 } as DeadlineRule,
    description: bi('Financial Reporting — rozvaha, výkaz zisku a ztráty, podrozvahové položky', 'Financial Reporting — balance sheet, profit and loss, off-balance-sheet items'),
    sdatCode: 'FINREP',
    fields: [bi('Aktiva celkem', 'Total assets'), bi('Závazky celkem', 'Total liabilities'), bi('Vlastní kapitál', 'Equity'), bi('Čistý úrokový výnos', 'Net interest income'), bi('Provozní náklady', 'Operating expenses')],
  },
  {
    id: 'cnb-finrep-credit-quality',
    name: bi('CNB — FINREP: kvalita úvěrů (F 18, F 19)', 'CNB — FINREP: credit quality (F 18, F 19)'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('CRR čl. 47a a 47b + EBA ITS', 'CRR Art. 47a and 47b + EBA ITS'),
    frequency: bi('Čtvrtletně', 'Quarterly'),
    deadline: bi('Podle remitenčních dat EBA (12. 5., 11. 8., 11. 11., 11. 2.)', 'Per EBA remittance dates (12 May, 11 Aug, 11 Nov, 11 Feb)'),
    deadlineRule: { kind: 'days-after-quarter', days: 42 } as DeadlineRule,
    description: bi('Výkonné a nevýkonné úvěry podle doby po splatnosti, úvěry s úlevou, znehodnocení a přijaté zajištění', 'Performing and non-performing loans by days past due, forborne loans, impairment and collateral received'),
    sdatCode: 'FINREP',
    fields: [bi('Nevýkonné úvěry', 'Non-performing loans'), bi('Doba po splatnosti', 'Days past due'), bi('Úvěry s úlevou', 'Forborne loans'), bi('Kumulované znehodnocení', 'Accumulated impairment'), bi('Přijaté zajištění', 'Collateral received')],
  },
  {
    id: 'cnb-finrep-loss-allowance',
    name: bi('CNB — FINREP: opravné položky k úvěrům (F 12)', 'CNB — FINREP: loan loss allowances (F 12)'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('IFRS 9 + EBA ITS', 'IFRS 9 + EBA ITS'),
    frequency: bi('Čtvrtletně', 'Quarterly'),
    deadline: bi('Podle remitenčních dat EBA (12. 5., 11. 8., 11. 11., 11. 2.)', 'Per EBA remittance dates (12 May, 11 Aug, 11 Nov, 11 Feb)'),
    deadlineRule: { kind: 'days-after-quarter', days: 42 } as DeadlineRule,
    description: bi('Pohyby opravných položek od začátku roku podle stupňů IFRS 9 a přesuny úvěrů mezi stupni. Šablona F 12.00 je jen pro národní účetní standardy, banka účtující podle IFRS ji nevykazuje.', 'Allowance movements since the start of the year by IFRS 9 stage, and loans moved between stages. Template F 12.00 is only for national GAAP; a bank reporting under IFRS does not file it.'),
    sdatCode: 'FINREP',
    fields: [bi('Počáteční a konečný stav', 'Opening and closing balance'), bi('Nové úvěry', 'Origination'), bi('Změna úvěrového rizika', 'Change in credit risk'), bi('Odpisy', 'Write-offs'), bi('Přesuny mezi stupni', 'Stage transfers')],
  },
  {
    id: 'cnb-lcr',
    name: bi('CNB — Krytí likvidity (LCR)', 'CNB — Liquidity coverage (LCR)'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('CRR/CRD IV (EU 575/2013) + nařízení v přenesené pravomoci (EU) 2015/61', 'CRR/CRD IV (EU 575/2013) + Delegated Regulation (EU) 2015/61'),
    frequency: bi('Měsíčně', 'Monthly'),
    deadline: bi('15 kalendářních dnů po referenčním dni', '15 calendar days after the reference date'),
    deadlineRule: { kind: 'days-after-month', days: 15 } as DeadlineRule,
    description: bi('Liquidity Coverage Ratio — likvidní aktiva, odtoky, přítoky a výpočet ukazatele LCR', 'Liquidity Coverage Ratio — liquid assets, outflows, inflows and the LCR calculation'),
    sdatCode: 'LCR',
    // Per-template Czech labels rather than field names: this report is a bundle of four COREP
    // templates (like cnb-capital's C_01.00 + C_02.00), so "key fields" is more useful as
    // "which template" than as a flattened field list.
    fields: [bi('C 72.00 – Likvidní aktiva', 'C 72.00 – Liquid assets'), bi('C 73.00 – Odtoky', 'C 73.00 – Outflows'), bi('C 74.00 – Přítoky', 'C 74.00 – Inflows'), bi('C 76.00 – Výpočet LCR', 'C 76.00 – LCR calculation')],
  },
  {
    id: 'ecb-payments',
    name: bi('ECB — Statistika platebního styku', 'ECB — Payment statistics'),
    authority: bi('ECB / ČNB', 'ECB / CNB'),
    regulation: bi('ECB/2013/43 Regulation', 'ECB/2013/43 Regulation'),
    frequency: bi('Ročně', 'Annually'),
    deadline: bi('31. března', '31 March'),
    deadlineRule: { kind: 'annual', month: 3, day: 31 } as DeadlineRule,
    description: bi('Statistika platebního styku pro ECB — počty a hodnoty platebních transakcí', 'Payment statistics for the ECB — counts and values of payment transactions'),
    sdatCode: 'ECB-PAYM',
    fields: [bi('Počet platebních účtů', 'Payment account count'), bi('Počet karet', 'Card count'), bi('Objem bezhotovostních plateb', 'Cashless payment volume'), bi('Počet ATM', 'ATM count')],
  },
  {
    id: 'fatca-report',
    name: bi('FATCA — Hlášení US osob', 'FATCA — US persons report'),
    authority: bi('Finanční správa ČR / IRS', 'Czech Financial Administration / IRS'),
    regulation: bi('FATCA (US zákon) + CRS OECD', 'FATCA (US law) + OECD CRS'),
    frequency: bi('Ročně', 'Annually'),
    deadline: bi('30. června', '30 June'),
    deadlineRule: { kind: 'annual', month: 6, day: 30 } as DeadlineRule,
    description: bi('Hlášení účtů US osob a entit finančnímu úřadu pro přeposlání IRS', 'Reporting of accounts held by US persons and entities to the tax office for forwarding to the IRS'),
    sdatCode: 'FATCA',
    fields: [bi('Jméno US osoby', 'US person name'), bi('TIN (US daňové číslo)', 'TIN (US tax number)'), bi('Zůstatek účtu', 'Account balance'), bi('Příjmy z US zdrojů', 'US-source income')],
  },
  {
    id: 'dora-ict',
    name: bi('DORA — ICT Incident Reporting', 'DORA — ICT Incident Reporting'),
    authority: bi('CNB / EBA', 'CNB / EBA'),
    regulation: bi('DORA (EU 2022/2554) — od 17.1.2025', 'DORA (EU 2022/2554) — since 17 Jan 2025'),
    frequency: bi('Ad-hoc (při závažném incidentu)', 'Ad-hoc (on a major incident)'),
    deadline: bi('Počáteční hlášení do 4 h od klasifikace, nejpozději 24 h od zjištění', 'Initial report within 4h of classification, at the latest 24h from detection'),
    deadlineRule: { kind: 'ad-hoc' } as DeadlineRule,
    description: bi('Hlášení závažných ICT incidentů dle DORA — počáteční, průběžné a závěrečné hlášení', 'Reporting of major ICT incidents under DORA — initial, intermediate and final reports'),
    sdatCode: 'DORA-INC',
    fields: [bi('Klasifikace incidentu', 'Incident classification'), bi('Dopad na zákazníky', 'Customer impact'), bi('RTO/RPO', 'RTO/RPO'), bi('Příčina', 'Root cause'), bi('Nápravná opatření', 'Remediation')],
  },
  // Assembled, approved and delivered by tax-reporting-service (ADR-0336); this page only
  // lists them and links to the statutory-returns workbench, which owns their lifecycle.
  {
    id: 'cz-gsft',
    name: bi('GSFT — Údaje o pojištěných vkladech', 'GSFT — Insured deposit data'),
    authority: bi('Garanční systém finančního trhu', 'Financial Market Guarantee System'),
    regulation: bi('Zákon č. 21/1992 Sb., o bankách — pojištění vkladů', 'Act No. 21/1992 Coll., on Banks — deposit insurance'),
    frequency: bi('Na vyžádání GSFT', 'On request of GSFT'),
    deadline: bi('Ve lhůtě stanovené GSFT', 'Within the period set by GSFT'),
    deadlineRule: { kind: 'ad-hoc' } as DeadlineRule,
    description: bi('Pojištěné nároky na vkladatele k rozhodnému dni, předávané GSFT zašifrovaným balíkem', 'Insured claims per depositor as of the relevant day, delivered to GSFT as an encrypted package'),
    sdatCode: 'GSFT',
    fields: [bi('Vkladatel', 'Depositor'), bi('Pojištěný nárok', 'Insured claim'), bi('Rozhodný den', 'Relevant day')],
    workbench: '/regulatory/statutory-returns',
  },
  {
    id: 'cz-ceu',
    name: bi('CEÚ — Denní přehled změn účtů', 'CEÚ — Daily account change overview'),
    authority: bi('CNB', 'CNB'),
    regulation: bi('Zákon č. 300/2016 Sb., o centrální evidenci účtů', 'Act No. 300/2016 Coll., on the Central Register of Accounts'),
    frequency: bi('Každý pracovní den', 'Every working day'),
    deadline: bi('Do 12:00 pracovního dne za změny od předchozího pracovního dne', 'By 12:00 each working day, for changes since the previous working day'),
    deadlineRule: { kind: 'ad-hoc' } as DeadlineRule,
    description: bi('Přehled změn účtů a jejich vazeb pro centrální evidenci účtů ČNB, předávaný přes SDAT', 'Account and relationship changes for the ČNB central register of accounts, delivered through SDAT'),
    sdatCode: 'CEUSIFE10',
    fields: [bi('Změny účtů', 'Account changes'), bi('Vazby osob na účty', 'Person–account ties'), bi('Reference SDAT', 'SDAT reference')],
    workbench: '/regulatory/statutory-returns',
  },
]

const DATA_SOURCE_CONFIG = {
  implemented: { label: bi('Implementovaný náhled', 'Implemented preview'), text: 'var(--info-text)', bg: 'var(--info-bg)', border: 'var(--info-border)', icon: <FileText size={13} /> },
  catalog: { label: bi('Katalog — bez zdroje', 'Catalogue — no source'), text: 'var(--text-tertiary)', bg: 'var(--surface-2)', border: 'var(--border)', icon: <AlertTriangle size={13} /> },
  workbench: { label: bi('Statutární výkaz — workbench', 'Statutory return — workbench'), text: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)', icon: <CheckCircle2 size={13} /> },
}

function workbenchOf(report: Report): string | null {
  return ('workbench' in report && report.workbench) || null
}

function dataSourceOf(report: Report): keyof typeof DATA_SOURCE_CONFIG {
  if (workbenchOf(report)) return 'workbench'
  return TEMPLATE_PATHS[report.id] || isGeneratedReportId(report.id) ? 'implemented' : 'catalog'
}

/** Next filing deadline computed from the report's rule — never a stale literal date. */
function dueOf(report: Report): string {
  // Workbench returns (GSFT on request, CEÚ every working day) have no calendar rule here;
  // their deadline text is the honest answer, and the workbench shows the live revisions.
  if (workbenchOf(report)) return report.frequency
  return nextDeadline(report.deadlineRule, new Date()) ?? 'Ad-hoc'
}

export default function RegulatoryPage() {
  const [selected, setSelected] = useState<string | null>(null)
  const { t, language } = useLanguage()
  const REPORTS = useMemo(() => localize(REPORT_CATALOG, language), [language])
  const [downloadMessage, setDownloadMessage] = useState<string | null>(null)
  // The export now opens a visual preview first (operator visually checks the
  // table before committing to a download) — `preview` holds the report whose
  // export is being inspected.
  const [preview, setPreview] = useState<Report | null>(null)
  const previewTriggerRef = useRef<HTMLElement | null>(null)
  const [previewData, setPreviewData] = useState<PreviewData>({ status: 'idle' })
  const [reportingDate, setReportingDate] = useState('')
  const [reportingPeriods, setReportingPeriods] = useState<string[]>([])
  const [reportingEvidence, setReportingEvidence] = useState<Evidence>('FROZEN')

  async function loadPreview(
    report: Report,
    requestedAsOf?: string,
    requestedEvidence: Evidence = 'FROZEN',
  ) {
    if (isGeneratedReportId(report.id)) {
      await loadGenerated(report.id, requestedAsOf)
      return
    }
    const paths = TEMPLATE_PATHS[report.id]
    if (!paths) {
      setPreviewData({ status: 'unsupported' })
      return
    }
    setPreviewData({ status: 'loading' })
    try {
      let asOf = requestedAsOf
      let evidence = requestedEvidence
      if (!asOf) {
        const periodsResponse = await fetch(svcUrl('finrep-service', '/api/v1/finrep/periods'), {
          cache: 'no-store', signal: AbortSignal.timeout(15_000),
        })
        if (!periodsResponse.ok) {
          setPreviewData({ status: 'unavailable', kind: await classifyBffFailure(periodsResponse) })
          return
        }
        const available = await periodsResponse.json() as { latest: string | null; periods: string[] }
        setReportingPeriods(available.periods)
        if (!available.latest) {
          asOf = lastCompletedMonthEnd()
          evidence = 'LIVE_PREVIEW'
          setReportingPeriods([asOf])
          setReportingDate(asOf)
          setReportingEvidence(evidence)
        } else {
          asOf = available.latest
          setReportingDate(asOf)
          setReportingEvidence(evidence)
        }
      }
      const results: TemplateLoadResult[] = await Promise.all(paths.map(async (path): Promise<TemplateLoadResult> => {
        const response = await fetch(svcUrl('finrep-service', path, { asOf, evidence }), {
          cache: 'no-store', signal: AbortSignal.timeout(15_000),
        })
        return response.ok
          ? { template: await response.json() as RegulatoryTemplate }
          : { kind: await classifyTemplateFailure(response) }
      }))
      const failed = results.find((result): result is { kind: BffFailure | TemplateNotDeployedKind } => 'kind' in result)
      if (failed) {
        setPreviewData({ status: 'unavailable', kind: failed.kind })
        return
      }
      setPreviewData({
        status: 'ready',
        evidence,
        templates: results.filter((result): result is { template: RegulatoryTemplate } => 'template' in result).map(result => result.template),
      })
    } catch {
      setPreviewData({ status: 'unavailable', kind: 'unreachable' })
    }
  }

  async function loadGenerated(reportId: string, requestedPeriod?: string) {
    if (!isGeneratedReportId(reportId)) return
    const kind = periodKindOf(reportId)
    const now = new Date()
    const period = requestedPeriod ?? defaultPeriod(kind, now)
    setReportingPeriods(selectablePeriods(kind, now))
    setReportingDate(period)
    setPreviewData({ status: 'loading' })
    try {
      // Generation aggregates whole rosters server-side, so it gets more time than a template read.
      const response = await fetch(`/api/regulatory/returns/${reportId}?${new URLSearchParams({ period })}`, {
        cache: 'no-store', signal: AbortSignal.timeout(120_000),
      })
      if (!response.ok) {
        setPreviewData({ status: 'unavailable', kind: await classifyBffFailure(response) })
        return
      }
      const report = await response.json() as GeneratedReport
      const evidence: Evidence = report.closed ? 'GENERATED' : 'LIVE_PREVIEW'
      setReportingEvidence(evidence)
      setPreviewData({ status: 'ready', evidence, sources: report.sources, templates: report.templates })
    } catch {
      setPreviewData({ status: 'unavailable', kind: 'unreachable' })
    }
  }

  function openPreview(id: string, e: React.MouseEvent) {
    e.stopPropagation()
    previewTriggerRef.current = e.currentTarget as HTMLElement
    const report = REPORTS.find(r => r.id === id)
    if (report) {
      setPreview(report)
      void loadPreview(report)
    }
  }

  function exportJson(report: Report) {
    // Guarded at the handler, not only by the disabled button: a disabled attribute is a UI
    // affordance, not a control. Both paths must refuse the same inputs (issue #5904).
    if (!evaluateExportReadiness(previewData).ok) return
    const rows = buildExportRows(report, previewData)
    const data = {
      ...Object.fromEntries(rows.map(r => [r.field, r.value])),
      keyFields: report.fields,
      exportedAt: new Date().toISOString(),
    }
    triggerDownload(
      `${IS_TEST_ENVIRONMENT ? 'TEST_ONLY_' : ''}report_${report.sdatCode}_${new Date().toISOString().slice(0, 10)}.json`,
      JSON.stringify(data, null, 2),
      'application/json',
    )
    flashDownloaded(report.id)
  }

  function exportCsv(report: Report) {
    if (!evaluateExportReadiness(previewData).ok) return
    const rows = buildExportRows(report, previewData)
    const header = `${csvCell(t('Pole', 'Field'))},${csvCell(t('Hodnota', 'Value'))}`
    const body = rows.map(r => `${csvCell(r.field)},${csvCell(r.value)}`).join('\n')
    triggerDownload(
      `${IS_TEST_ENVIRONMENT ? 'TEST_ONLY_' : ''}report_${report.sdatCode}_${new Date().toISOString().slice(0, 10)}.csv`,
      `${header}\n${body}\n`,
      'text/csv;charset=utf-8',
    )
    flashDownloaded(report.id)
  }

  function flashDownloaded(id: string) {
    setDownloadMessage(id)
    setTimeout(() => setDownloadMessage(null), 3000)
  }

  // Whether an export may be produced at all. Derived from the SAME `previewData` the operator is
  // looking at, so the buttons can never disagree with the table above them (issue #5904).
  const exportReadiness = evaluateExportReadiness(previewData)

  const implementedPreviewCount = REPORTS.filter(r => dataSourceOf(r) === 'implemented').length
  const workbenchCount = REPORTS.filter(r => workbenchOf(r) !== null).length
  const catalogueOnlyCount = REPORTS.length - implementedPreviewCount - workbenchCount

  const authorities = REPORTS.reduce((acc, r) => {
    const key = r.authority.includes('CNB') ? t('ČNB', 'CNB') : r.authority.includes('FAÚ') ? 'FAÚ' : r.authority.includes('ECB') ? 'ECB' : t('Ostatní', 'Other')
    acc[key] = (acc[key] || 0) + 1
    return acc
  }, {} as Record<string, number>)

  const today = new Date().toISOString().slice(0, 10)
  const upcoming = [...REPORTS]
    .filter(r => dueOf(r) !== 'Ad-hoc' && dueOf(r) >= today)
    .sort((a, b) => dueOf(a).localeCompare(dueOf(b)))
    .slice(0, 3)

  return (
    <div>
      <PageHeader
        icon={<FileText size={18} aria-hidden="true" />}
        title={t('Regulatorní výkaznictví', 'Regulatory Reporting')}
        subtitle={t('CNB SDAT · FAÚ · COREP/FINREP · ECB · FATCA/CRS · DORA ICT incidenty', 'CNB SDAT · FAÚ · COREP/FINREP · ECB · FATCA/CRS · DORA ICT incidents')}
        breadcrumb={<div className="breadcrumb"><span>OpenBank</span><span className="breadcrumb-sep">/</span><span className="breadcrumb-current">{t('Regulatorní výkaznictví', 'Regulatory Reporting')}</span></div>}
        actions={<a href="https://www.cnb.cz/cs/dohled-financni-trh/vykaznictvi/" target="_blank" rel="noreferrer" className="btn btn-secondary">
          <ExternalLink size={13} aria-hidden="true" />
          {t('CNB Výkaznictví', 'CNB Reporting')}
        </a>}
      />

      <p style={{ marginBottom: 20 }}>
        <Link href="/regulatory/statutory-returns" className="btn btn-secondary">
          {t('Statutární výkazy a termíny', 'Statutory returns and deadlines')}
        </Link>
        {' '}
        <Link href="/regulatory/obligations" className="btn btn-secondary">
          {t('Regulatorní povinnosti a jejich zdroje', 'Regulatory obligations and their sources')}
        </Link>
      </p>

      <OverduePanel />

      {/* Summary */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(150px, 1fr))', gap: '12px', marginBottom: '20px' }}>
        {[
          { label: t('Katalog výkazů', 'Report catalogue'), value: REPORTS.length, color: 'var(--accent)' },
          { label: t('Implementovaný náhled', 'Implemented preview'), value: implementedPreviewCount, color: 'var(--info-text)' },
          { label: t('Ve statutárních výkazech', 'In statutory returns'), value: workbenchCount, color: 'var(--success-text)' },
          { label: t('Bez datového zdroje', 'No data source'), value: catalogueOnlyCount, color: 'var(--text-tertiary)' },
          { label: t('Napojené odesílání', 'Connected submission'), value: 0, color: 'var(--warning-text)' },
        ].map(s => (
          <div key={s.label} className="card" style={{ padding: '14px 16px' }}>
            <div style={{ fontSize: '22px', fontWeight: 700, color: s.color }}>{s.value}</div>
            <div style={{ fontSize: '11px', color: 'var(--text-tertiary)', marginTop: '2px' }}>{s.label}</div>
          </div>
        ))}
      </div>

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(300px, 1fr))', gap: '16px', marginBottom: '24px' }}>
        <div className="card" style={{ padding: '16px' }}>
          <h3 style={{ fontSize: '13px', fontWeight: 700, marginBottom: '12px', color: 'var(--text-secondary)', display: 'flex', alignItems: 'center', gap: '6px' }}><FileText size={14} /> {t('Pokrytí implementovanými náhledy', 'Implemented preview coverage')}</h3>
          <div style={{ display: 'flex', height: '20px', borderRadius: '6px', overflow: 'hidden', marginBottom: '16px' }}>
            {(['implemented', 'workbench', 'catalog'] as const).map(st => {
              const count = REPORTS.filter(r => dataSourceOf(r) === st).length
              if (count === 0) return null;
              const percent = (count / REPORTS.length) * 100;
              const color = DATA_SOURCE_CONFIG[st].text;
              return <div key={st} style={{ width: `${percent}%`, background: color }} title={`${pick(DATA_SOURCE_CONFIG[st].label, language)}: ${count}`} />
            })}
          </div>
          <div style={{ display: 'flex', gap: '16px', fontSize: '12px' }}>
            {(['implemented', 'workbench', 'catalog'] as const).map(st => {
              const count = REPORTS.filter(r => dataSourceOf(r) === st).length;
              const cfg = DATA_SOURCE_CONFIG[st];
              return (
                <div key={st} style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
                  <div style={{ width: '10px', height: '10px', borderRadius: '2px', background: cfg.text }} />
                  <span style={{ color: 'var(--text-secondary)' }}>{pick(cfg.label, language)}</span>
                  <span style={{ fontWeight: 600 }}>{count}</span>
                </div>
              )
            })}
          </div>
        </div>

        <div className="card" style={{ padding: '16px' }}>
          <h3 style={{ fontSize: '13px', fontWeight: 700, marginBottom: '16px', color: 'var(--text-secondary)', display: 'flex', alignItems: 'center', gap: '6px' }}><FileText size={14} /> {t('Dle autority', 'By authority')}</h3>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '10px' }}>
            {Object.entries(authorities).sort((a, b) => b[1] - a[1]).map(([auth, count]) => {
              const percent = (count / REPORTS.length) * 100;
              return (
                <div key={auth} style={{ display: 'flex', alignItems: 'center', gap: '10px', fontSize: '12px' }}>
                  <div style={{ width: '45px', fontWeight: 600, color: 'var(--text-primary)' }}>{auth}</div>
                  <div style={{ flex: 1, height: '6px', background: 'var(--border)', borderRadius: '3px', overflow: 'hidden' }}>
                    <div style={{ width: `${percent}%`, height: '100%', background: 'var(--accent)', borderRadius: '3px' }} />
                  </div>
                  <div style={{ width: '20px', textAlign: 'right', color: 'var(--text-secondary)', fontWeight: 500 }}>{count}</div>
                </div>
              )
            })}
          </div>
        </div>

        <div className="card" style={{ padding: '16px' }}>
          <h3 style={{ fontSize: '13px', fontWeight: 700, marginBottom: '16px', color: 'var(--text-secondary)', display: 'flex', alignItems: 'center', gap: '6px' }}><Calendar size={14} /> {t('Nejbližší termíny podání', 'Upcoming filing deadlines')}</h3>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '12px' }}>
            {upcoming.length === 0 && <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>{t('Žádný pravidelný termín není naplánován.', 'No recurring deadline is scheduled.')}</div>}
            {upcoming.map((report) => (
              <div key={report.id} style={{ display: 'flex', alignItems: 'flex-start', gap: '10px' }}>
                <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', minHeight: '28px', marginTop: '3px' }}>
                  <div style={{ width: '8px', height: '8px', borderRadius: '50%', border: '2px solid var(--accent)', background: 'var(--surface-1)' }} />
                  <div style={{ width: '2px', flex: 1, background: 'var(--border)', marginTop: '4px', minHeight: '12px' }} />
                </div>
                <div style={{ flex: 1 }}>
                  <div style={{ fontSize: '12px', fontWeight: 600, color: 'var(--text-primary)', marginBottom: '2px' }}>{dueOf(report)}</div>
                  <div style={{ fontSize: '11px', color: 'var(--text-secondary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis', maxWidth: '200px' }} title={report.name}>{`${report.sdatCode} · ${report.name}`}</div>
                </div>
              </div>
            ))}
          </div>
        </div>
      </div>

      {/* Reports list */}
      <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
        {REPORTS.map(report => {
          const source = dataSourceOf(report)
          const cfg = DATA_SOURCE_CONFIG[source]
          const isSelected = selected === report.id
          return (
            <div key={report.id} id={report.id} className="card" style={{ overflow: 'hidden', borderLeft: `3px solid ${cfg.border}` }}>
              <div style={{ display: 'flex', alignItems: 'stretch', flexWrap: 'wrap' }}>
                <button type="button" aria-expanded={isSelected} aria-controls={`regulatory-report-${report.id}`}
                  aria-label={`${report.name} — ${isSelected ? t('Sbalit detail', 'Collapse details') : t('Rozbalit detail', 'Expand details')}`}
                  style={{ padding: '14px 16px', display: 'flex', alignItems: 'center', gap: '12px', cursor: 'pointer', flex: '1 1 520px', minWidth: 0, flexWrap: 'wrap', border: 0, background: 'transparent', color: 'inherit', font: 'inherit', textAlign: 'left' }}
                  onClick={() => setSelected(s => s === report.id ? null : report.id)}>
                {/* Status */}
                <span style={{ color: cfg.text, flexShrink: 0 }}>{cfg.icon}</span>

                {/* Name + authority */}
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' }}>
                    <span style={{ fontSize: '13px', fontWeight: 700 }}>{report.name}</span>
                    <span style={{ fontSize: '10px', padding: '2px 6px', background: cfg.bg, color: cfg.text, borderRadius: '4px', border: `1px solid ${cfg.border}`, fontWeight: 600 }}>
                      {pick(cfg.label, language)}
                    </span>
                    <span style={{ fontSize: '10px', color: 'var(--text-tertiary)', fontFamily: 'JetBrains Mono, monospace' }}>{report.sdatCode}</span>
                  </div>
                  <div style={{ fontSize: '12px', color: 'var(--text-secondary)', marginTop: '2px' }}>{report.authority} · {report.frequency}</div>
                </div>

                {/* Next due */}
                <div style={{ textAlign: 'right', flexShrink: 0 }}>
                  <div style={{ fontSize: '11px', color: 'var(--text-tertiary)' }}>{t('Příští termín', 'Next deadline')}</div>
                  <div style={{ fontSize: '12px', fontWeight: 600, color: 'var(--text-primary)', display: 'flex', alignItems: 'center', gap: '4px' }}>
                    <Calendar size={11} />
                    {dueOf(report)}
                  </div>
                </div>

                </button>

                {/* Actions remain a sibling of the disclosure button, never a nested interactive control. */}
                <div style={{ display: 'flex', alignItems: 'center', gap: '6px', flexShrink: 0, padding: '10px 16px 10px 0' }}>
                  {source === 'workbench' ? (
                    <Link href={workbenchOf(report)!} className="btn btn-secondary" style={{ fontSize: '11px', padding: '5px 10px' }}>
                      <ExternalLink size={11} /> {t('Otevřít workbench', 'Open workbench')}
                    </Link>
                  ) : source === 'implemented' ? (
                    <button type="button" className="btn btn-secondary" style={{ fontSize: '11px', padding: '5px 10px' }}
                      onClick={(e) => openPreview(report.id, e)}>
                      {downloadMessage === report.id ? <><Check size={11} style={{ color: 'var(--success-text)' }} /> {t('Staženo', 'Downloaded')}</> : <><Eye size={11} /> {t('Náhled exportu', 'Preview export')}</>}
                    </button>
                  ) : (
                    <span role="status" style={{ fontSize: '11px', padding: '5px 10px', color: 'var(--text-tertiary)' }}>
                      {t('Náhled není dostupný', 'Preview unavailable')}
                    </span>
                  )}
                </div>
              </div>

              {/* Detail */}
              {isSelected && (
                <div id={`regulatory-report-${report.id}`} style={{ padding: '16px', borderTop: '1px solid var(--border)', background: 'var(--surface-2)' }}>
                  <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '16px', marginBottom: '12px' }}>
                    <div>
                      <div style={{ fontSize: '11px', fontWeight: 700, textTransform: 'uppercase', letterSpacing: '0.06em', color: 'var(--text-tertiary)', marginBottom: '6px' }}>{t('Popis', 'Description')}</div>
                      <div style={{ fontSize: '13px', color: 'var(--text-primary)' }}>{report.description}</div>
                      <div style={{ marginTop: '8px', fontSize: '12px', color: 'var(--text-secondary)' }}>
                        <strong>{t('Regulace:', 'Regulation:')}</strong> {report.regulation}
                      </div>
                      <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>
                        <strong>{t('Termín:', 'Deadline:')}</strong> {report.deadline}
                      </div>
                      <div style={{ fontSize: '12px', color: 'var(--text-secondary)' }}>
                        <strong>{t('Datový zdroj:', 'Data source:')}</strong> {source === 'workbench'
                          ? t('tax-reporting-service; sestavení, schválení a odeslání ve workbenchi statutárních výkazů', 'tax-reporting-service; assembly, approval and delivery in the statutory-returns workbench')
                          : isGeneratedReportId(report.id)
                          ? t('generováno z provozních systémů záznamu (agregace při načtení, bez částečných čtení)', 'generated from the operational systems of record (aggregated on load, no partial reads)')
                          : source === 'implemented'
                            ? t('implementovaný náhled přes finrep-service; dostupnost se ověřuje při načtení', 'implemented preview through finrep-service; availability is checked on load')
                            : t('zatím nenapojeno', 'not connected yet')}
                      </div>
                    </div>
                    <div>
                      <div style={{ fontSize: '11px', fontWeight: 700, textTransform: 'uppercase', letterSpacing: '0.06em', color: 'var(--text-tertiary)', marginBottom: '6px' }}>{t('Klíčová pole výkazu', 'Key report fields')}</div>
                      <div style={{ display: 'flex', flexDirection: 'column', gap: '4px' }}>
                        {report.fields.map((f, i) => (
                          <div key={i} style={{ fontSize: '12px', color: 'var(--text-secondary)', display: 'flex', alignItems: 'center', gap: '6px' }}>
                            <CheckCircle2 size={11} style={{ color: 'var(--success-text)', flexShrink: 0 }} />
                            {f}
                          </div>
                        ))}
                      </div>
                    </div>
                  </div>

                  {/* Reporting transport is deliberately not represented as implemented. */}
                  <div style={{ padding: '10px 12px', background: 'var(--info-bg)', border: '1px solid var(--info-border)', borderRadius: '6px', fontSize: '12px', color: 'var(--info-text)' }}>
                    <strong>{t('Stav odeslání:', 'Submission status:')}</strong> {t('Přenos k regulátorovi zatím není v Admin UI ani v backendu napojen. Kód výkazu je jen katalogová informace, ne důkaz podání.', 'Regulator transmission is not connected in the Admin UI or backend yet. The report code is catalogue metadata, not proof of submission.')}
                    {' '}{t('Kód výkazu:', 'Report code:')} <code style={{ fontFamily: 'JetBrains Mono, monospace', background: 'var(--surface-3)', padding: '1px 4px', borderRadius: '3px' }}>{report.sdatCode}</code>.
                  </div>
                </div>
              )}
            </div>
          )
        })}
      </div>

      {/* Export preview — visual control before download. Shows the exact
          field/value table that will be serialised, plus JSON and CSV export. */}
      <Dialog.Root open={preview !== null} onOpenChange={open => { if (!open) setPreview(null) }}>
      {preview && (
        <Dialog.Portal>
        <Dialog.Overlay
          style={{
            position: 'fixed', inset: 0, zIndex: 1000,
            background: 'rgba(0,0,0,0.45)',
          }}
        />
          <Dialog.Content
            className="card"
            aria-modal="true"
            onCloseAutoFocus={event => {
              event.preventDefault()
              if (previewTriggerRef.current?.isConnected) previewTriggerRef.current.focus()
            }}
            style={{
              position: 'fixed', zIndex: 1001, top: '50%', left: '50%', transform: 'translate(-50%, -50%)',
              width: 'calc(100% - 48px)', maxWidth: '680px', maxHeight: '86vh',
              display: 'flex', flexDirection: 'column', overflow: 'hidden', padding: 0,
            }}
          >
            {/* Modal header */}
            <div style={{ padding: '16px 20px', borderBottom: '1px solid var(--border)', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '10px', minWidth: 0 }}>
                <TableIcon size={16} style={{ color: 'var(--accent)', flexShrink: 0 }} />
                <div style={{ minWidth: 0 }}>
                  <Dialog.Title style={{ fontSize: '14px', fontWeight: 700, color: 'var(--text-primary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                    {t('Náhled exportu', 'Export preview')} · {preview.sdatCode}
                  </Dialog.Title>
                  <Dialog.Description style={{ fontSize: '12px', color: 'var(--text-tertiary)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>{preview.name}</Dialog.Description>
                </div>
              </div>
              <Dialog.Close asChild>
                <button type="button" className="btn btn-secondary" style={{ padding: '5px', flexShrink: 0 }} aria-label={t('Zavřít náhled exportu', 'Close export preview')}>
                  <X size={15} aria-hidden="true" />
                </button>
              </Dialog.Close>
            </div>

            {(TEMPLATE_PATHS[preview.id] || isGeneratedReportId(preview.id)) && (
              <div style={{ padding: '10px 20px', borderBottom: '1px solid var(--border)', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '10px', flexWrap: 'wrap', background: 'var(--surface-2)' }}>
                <label style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '12px', color: 'var(--text-secondary)' }}>
                  {isGeneratedReportId(preview.id) ? t('Vykazované období', 'Reporting period') : t('Referenční datum', 'Reference date')}
                  <select
                    value={reportingDate}
                    onChange={e => setReportingDate(e.target.value)}
                    style={{ font: 'inherit', color: 'var(--text-primary)', border: '1px solid var(--border)', borderRadius: '4px', padding: '4px 6px', background: 'var(--surface-1)' }}
                  >
                    {reportingPeriods.map(period => <option key={period} value={period}>{period}</option>)}
                  </select>
                </label>
                <button type="button" className="btn btn-secondary" style={{ fontSize: '12px' }} onClick={() => void loadPreview(preview, reportingDate || undefined, reportingEvidence)} disabled={previewData.status === 'loading' || !reportingDate} aria-busy={previewData.status === 'loading'} aria-label={t('Načíst data pro náhled', 'Load preview data')}>
                  <RefreshCw size={13} aria-hidden="true" className={previewData.status === 'loading' ? 'animate-spin' : ''} />
                  {t('Načíst data', 'Load data')}
                </button>
              </div>
            )}

            {IS_TEST_ENVIRONMENT && (
              <div role="status" data-testid="test-data-watermark" style={{ padding: '10px 20px', color: 'var(--danger-text)', background: 'var(--danger-bg)', borderBottom: '1px solid var(--danger-border)', fontSize: '12px', fontWeight: 700 }}>
                {DEPLOYMENT_ENVIRONMENT.toUpperCase()} / {t('TESTOVACÍ DATA — náhled ani stažený soubor nesmí být odeslán regulátorovi.', 'TEST DATA — neither this preview nor a downloaded file may be submitted to a regulator.')}
              </div>
            )}

            {/* Visual control table */}
            <div style={{ overflowY: 'auto', padding: '0' }}>
              {previewData.status === 'unavailable' ? (
                <DataUnavailable
                  // DataUnavailable only knows the BFF failure kinds plus `no_data`; a
                  // `template_not_deployed` result is rendered on the `not_found` base icon/copy,
                  // then fully replaced below via the `title`/`detail` overrides.
                  kind={previewData.kind === 'template_not_deployed' ? 'not_found' : previewData.kind}
                  service={isGeneratedReportId(preview.id) ? 'regulatory reporting sources' : 'FINREP / COREP service'}
                  feature={t('regulatorní šablony', 'regulatory templates')}
                  lang={language}
                  dense
                  // C_02.00 has a dependency the other templates do not: finrep-service's read from
                  // openbank-risk-engine's Pillar 1 snapshot (RISK_ENGINE_UNAVAILABLE — a real
                  // failure of that read, distinct from the risk-engine read being disabled or
                  // having no tied snapshot, both of which render as an ordinary isDataGap cell,
                  // never as this unavailable state). A generic "service did not answer" message
                  // would leave an operator debugging finrep-service itself; name the actual
                  // dependency so they know to check the risk engine instead.
                  //
                  // `template_not_deployed` (cnb-lcr, until #11053/#11098/#11100/#11112 all merge):
                  // finrep-service answers the LCR template ids with a plain 400/404, because the
                  // route matches but nothing implements that template id yet. That reads exactly
                  // like a generic backend error unless named — an operator would otherwise go
                  // looking for an outage that does not exist.
                  title={previewData.kind === 'template_not_deployed'
                    ? t('Šablona zatím není na backendu nasazena', 'Template is not deployed on the backend yet')
                    : undefined}
                  detail={preview.id === 'cnb-capital' && previewData.kind === 'error'
                    ? t(
                        'finrep-service odpověděla chybou při načítání C 02.00 (Kapitálové požadavky) — pravděpodobně selhalo čtení z risk-engine (Pillar 1 kapitálový výpočet). Hodnoty se nezobrazí, dokud se čtení z risk-engine neobnoví; zkuste náhled načíst znovu.',
                        'finrep-service returned an error rendering C 02.00 (Own Funds Requirements) — most likely its read from the risk engine failed (the Pillar 1 capital calculation). Values will not display until the risk-engine read recovers; try loading the preview again.',
                      )
                    : previewData.kind === 'template_not_deployed'
                      ? t(
                        'finrep-service ještě neobsahuje implementaci této šablony COREP LCR — čeká na sloučení odpovídajícího finrep pull requestu. Jakmile bude nasazena, náhled se načte automaticky bez dalšího zásahu.',
                        'finrep-service does not implement this COREP LCR template yet — it is waiting for the matching finrep pull request to merge. Once deployed, the preview loads automatically with no further action.',
                      )
                      : undefined}
                />
              ) : (
                <>
                {previewData.status === 'ready' && previewData.evidence === 'LIVE_PREVIEW' && (
                  <div role="status" style={{ padding: '12px 20px', color: 'var(--warning-text)', background: 'var(--warning-bg)', borderBottom: '1px solid var(--warning-border)', fontSize: '12px' }}>
                    <strong>{t('Pracovní náhled skutečných hodnot', 'Working preview of actual values')}</strong>
                    {' — '}{isGeneratedReportId(preview.id)
                      ? t('vykazované období ještě neskončilo. Hodnoty se mohou změnit; export zůstává zablokovaný.', 'the reporting period has not ended yet. Values may change; export remains blocked.')
                      : t('období ještě není zapečetěné. Hodnoty se mohou změnit; finální regulatorní export zůstává zablokovaný.', 'the period is not sealed yet. Values may change; final regulatory export remains blocked.')}
                  </div>
                )}
                {previewData.status === 'ready' && previewData.templates.filter(tpl => tpl.provenance === 'synthetic').map(tpl => (
                  <div key={tpl.templateId} role="status" data-testid={`synthetic-provenance-${tpl.templateId}`} style={{ padding: '10px 20px', display: 'flex', alignItems: 'center', gap: '10px', fontSize: '12px', color: 'var(--warning-text)', background: 'var(--warning-bg)', borderBottom: '1px solid var(--warning-border)' }}>
                    <ProvenanceBadge provenance="synthetic" />
                    <span>{tpl.templateId}{' — '}{t('vypočteno ze syntetického běhu rizikového enginu', 'computed from a synthetic risk-engine run')}{tpl.sourceRunId ? <> {'('}{t('běh', 'run')} <code>{tpl.sourceRunId}</code>{')'}</> : null}</span>
                  </div>
                ))}
                <table className="data-table" style={{ width: '100%' }}>
                  <thead>
                    <tr>
                      <th style={{ width: '42%' }}>{t('Pole', 'Field')}</th>
                      <th>{t('Hodnota', 'Value')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {buildExportRows(preview, previewData).map((row, i) => (
                      <tr key={i}>
                        <td style={{ fontSize: '12px', color: 'var(--text-secondary)', fontWeight: 500 }}>{row.field}</td>
                        <td style={{ fontSize: '12px', color: row.value.includes('DATOVÁ MEZERA') ? 'var(--warning-text)' : 'var(--text-primary)', fontFamily: row.value === '—' ? 'inherit' : 'JetBrains Mono, monospace' }}>{row.value}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
                </>
              )}
            </div>

            {/* Footer: note + export actions */}
            <div style={{ padding: '14px 20px', borderTop: '1px solid var(--border)', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', flexWrap: 'wrap' }}>
              <div
                role="status"
                data-testid="export-readiness"
                style={{ fontSize: '11px', color: 'var(--text-tertiary)', maxWidth: '320px' }}
              >
                {exportReadiness.ok ? (
                  <div style={{ display: 'flex', gap: '8px', alignItems: 'flex-start', marginBottom: '8px', color: 'var(--success-text)' }}>
                    <CheckCircle2 size={14} aria-hidden="true" style={{ flexShrink: 0, marginTop: '1px' }} />
                    <strong>{t('Připraveno pro interní export', 'Ready for internal export')}</strong>
                  </div>
                ) : (() => {
                  const copy = blockReasonCopy(exportReadiness.reason, exportReadiness.templateIds, t('cs', 'en') as 'cs' | 'en')
                  return (
                    <div
                      data-testid="export-blocked"
                      data-block-reason={exportReadiness.reason}
                      style={{ display: 'flex', gap: '8px', alignItems: 'flex-start', marginBottom: '8px', color: 'var(--danger-text)' }}
                    >
                      <Ban size={14} aria-hidden="true" style={{ flexShrink: 0, marginTop: '1px' }} />
                      <span>
                        <strong style={{ display: 'block' }}>{copy.title}</strong>
                        <span style={{ color: 'var(--text-tertiary)' }}>{copy.detail}</span>
                      </span>
                    </div>
                  )
                })()}
                {!exportReadiness.ok && (exportReadiness.reason === 'no_closed_periods' || exportReadiness.reason === 'provisional_data') && (
                  <Link href="/day-end?tab=regulatory" style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', marginBottom: '8px', color: 'var(--accent)', fontWeight: 700 }}>
                    {t('Otevřít regulatorní uzávěrku', 'Open regulatory close')} <ExternalLink size={11} aria-hidden="true" />
                  </Link>
                )}
                {isGeneratedReportId(preview.id)
                  ? t('Výkaz se generuje z provozních systémů záznamu s tokenem přihlášeného operátora; neúplné čtení výkaz odmítne. Odeslání regulátorovi není součástí generování.', 'The report is generated from the operational systems of record with the signed-in operator\'s token; an incomplete read refuses the report. Transmission to the regulator is not part of generation.')
                  : previewData.status === 'unsupported'
                  ? t('Tento katalogový výkaz zatím nemá implementovaný datový zdroj ani odeslání. Nezobrazuje fiktivní hodnoty.', 'This catalogue report has no implemented data source or submission path yet. It does not show fictional values.')
                  : t('FINREP/COREP se při načtení ověřují ve finrep-service nad ledger trial balance; při nedostupnosti se hodnoty nezobrazí. ClickHouse ani ČNB XBRL/SDAT přenos nejsou součástí tohoto náhledu.', 'FINREP/COREP are verified on load from finrep-service over the ledger trial balance; values are not shown when unavailable. ClickHouse and ČNB XBRL/SDAT transmission are not part of this preview.')}
              </div>
              <div style={{ display: 'flex', gap: '8px', flexShrink: 0 }}>
                <button type="button" className="btn btn-secondary" aria-label={t('Exportovat náhled jako CSV', 'Export preview as CSV')} style={{ fontSize: '12px' }} onClick={() => exportCsv(preview)} disabled={!exportReadiness.ok}>
                  <FileSpreadsheet size={13} aria-hidden="true" /> {t('Export CSV', 'Export CSV')}
                </button>
                <button type="button" className="btn btn-primary" aria-label={t('Exportovat náhled jako JSON', 'Export preview as JSON')} style={{ fontSize: '12px' }} onClick={() => exportJson(preview)} disabled={!exportReadiness.ok}>
                  <FileJson size={13} aria-hidden="true" /> {t('Export JSON', 'Export JSON')}
                </button>
              </div>
            </div>
          </Dialog.Content>
        </Dialog.Portal>
      )}
      </Dialog.Root>
    </div>
  )
}
