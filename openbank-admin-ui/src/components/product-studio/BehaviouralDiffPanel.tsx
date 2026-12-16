// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { Component, useEffect, useRef, useState, type ReactNode } from 'react'
import { GitCompareArrows } from 'lucide-react'
import type { CatalogOperationResponse } from '@/lib/generated/product-catalog-v2'
import { catalogV2Operation, type ProductRevision } from '@/lib/product-catalog-v2'
import {
  parsePortfolioText, viewOfBacktestError, viewOfBacktestResponse,
  type BacktestFailure, type BacktestView, type BehaviourDiffDocument,
} from '@/lib/product-behaviour-diff'

/** The default baseline: the server picks the offering's currently effective published revision. */
const PUBLISHED_BASELINE = ''
// The BFF proxy (/api/svc/...) aborts any upstream call at 10 s and answers 502 upstream_unreachable,
// which would read as "unavailable". The client budget stays just under it so a slow replay ends as a
// client-side TimeoutError and is shown as a timeout. The documented replay at the size cap takes a
// few seconds (product-ir.md, MAX_ACCOUNT_DAYS), so 9 s leaves headroom without widening the proxy.
export const BACKTEST_TIMEOUT_MS = 9_000

/**
 * ADR-0352 phase 5 (Studio): behavioural diff / backtest of two revisions over a recorded portfolio.
 * The replay runs in the catalog (`backtestOfferingRevisionV2`); this panel only sends the inputs and
 * renders the canonical diff. It is read-only: nothing is stored, signed or published. The page keys it
 * by offering and selected revision, so a stale result is never shown against another revision.
 */
type PanelProps = {
  offeringId: string
  revisions: ProductRevision[]
  selectedRevisionId: string
  t: (cs: string, en: string) => string
}

/** The panel behind an error boundary: a render failure becomes an error, never a blank or a "no differences". */
export function BehaviouralDiffPanel(props: PanelProps) {
  return <DiffRenderBoundary t={props.t}><BehaviouralDiffPanelInner {...props} /></DiffRenderBoundary>
}

class DiffRenderBoundary extends Component<{ t: PanelProps['t']; children: ReactNode }, { failed: boolean }> {
  state = { failed: false }
  static getDerivedStateFromError() { return { failed: true } }
  render() {
    if (!this.state.failed) return this.props.children
    const { t } = this.props
    return (
      <section aria-label={t('Behaviorální diff / backtest', 'Behavioural diff / backtest')} data-testid="behavioural-diff-panel">
        <div role="alert" data-testid="backtest-render-error">
          <p>{t('Výsledek backtestu nelze zobrazit; nejde o „žádné rozdíly“.', 'The backtest result could not be displayed; this is not "no differences".')}</p>
          <button type="button" className="btn btn-secondary" onClick={() => this.setState({ failed: false })}>{t('Zkusit znovu', 'Try again')}</button>
        </div>
      </section>
    )
  }
}

function BehaviouralDiffPanelInner({ offeringId, revisions, selectedRevisionId, t }: PanelProps) {
  const [candidateId, setCandidateId] = useState(selectedRevisionId)
  const [baselineId, setBaselineId] = useState(PUBLISHED_BASELINE)
  const [portfolioText, setPortfolioText] = useState('')
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [threshold, setThreshold] = useState('')
  const [accountId, setAccountId] = useState('')
  const [trace, setTrace] = useState<CatalogOperationResponse<'explainOfferingRevisionV2'> | null>(null)
  const [traceError, setTraceError] = useState('')
  const [view, setView] = useState<BacktestView | null>(null)
  const [inputError, setInputError] = useState('')
  const [busy, setBusy] = useState(false)
  // Each run supersedes the previous one; any input change supersedes the current one. A response
  // from a superseded run is dropped, so a result is only ever shown for the inputs it was computed on.
  const runRef = useRef(0)
  const abortRef = useRef<AbortController | null>(null)
  useEffect(() => () => abortRef.current?.abort(), [])

  const supersede = () => {
    runRef.current += 1
    abortRef.current?.abort()
    abortRef.current = null
    setView(null)
    setTrace(null)
    setTraceError('')
    setBusy(false)
  }
  const edit = <T,>(setter: (value: T) => void) => (value: T) => { supersede(); setter(value) }

  const run = async (mode: 'backtest' | 'explain') => {
    supersede()
    const runId = runRef.current
    setInputError('')
    const parsed = parsePortfolioText(portfolioText)
    if (!parsed.ok) { setView(null); setInputError(t('Portfolio není validní JSON', 'Portfolio is not valid JSON') + `: ${parsed.error}`); return }
    const controller = new AbortController()
    abortRef.current = controller
    setBusy(true)
    try {
      const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(BACKTEST_TIMEOUT_MS)])
      if (mode === 'explain') {
        const result = await catalogV2Operation('explainOfferingRevisionV2', {
          pathParameters: { offeringId, revisionId: candidateId },
          body: { portfolio: parsed.portfolio, accountId: accountId.trim(), from, to },
          signal,
        })
        if (runId === runRef.current) setTrace(result)
        return
      }
      const result = await catalogV2Operation('backtestOfferingRevisionV2', {
        pathParameters: { offeringId, revisionId: candidateId },
        body: {
          portfolio: parsed.portfolio,
          from,
          to,
          ...(baselineId ? { baselineRevisionId: baselineId } : {}),
          ...(threshold.trim() ? { materialityThreshold: threshold.trim() } : {}),
        },
        signal,
      })
      if (runId !== runRef.current) return
      setView(viewOfBacktestResponse(result))
    } catch (error) {
      if (runId !== runRef.current) return
      if (mode === 'explain') {
        const message = error instanceof Error ? error.message : String(error)
        setTraceError(message || t('Pravidla nelze vysvětlit.', 'Could not explain the rules.'))
      } else {
        setView(viewOfBacktestError(error))
      }
    } finally {
      if (runId === runRef.current) { setBusy(false); abortRef.current = null }
    }
  }

  const canRun = Boolean(offeringId && candidateId && portfolioText.trim() && from && to) && !busy

  return (
    <section aria-label={t('Behaviorální diff / backtest', 'Behavioural diff / backtest')} data-testid="behavioural-diff-panel">
      <h3><GitCompareArrows size={14} aria-hidden /> {t('Behaviorální diff / backtest', 'Behavioural diff / backtest')}</h3>
      <p>{t('Přehraje zaznamenané portfolio pod dvěma revizemi na serveru katalogu a ukáže, jak se liší výsledky. Nic se neukládá ani nepublikuje.',
        'Replays a recorded portfolio under two revisions in the catalog service and shows how the outcomes differ. Nothing is stored or published.')}</p>
      <div>
        <label htmlFor="studio-backtest-baseline">{t('Revize A (základ)', 'Revision A (baseline)')}</label>
        <select id="studio-backtest-baseline" className="input" value={baselineId} onChange={e => edit(setBaselineId)(e.target.value)}>
          <option value={PUBLISHED_BASELINE}>{t('Aktuálně účinná publikovaná', 'Currently effective published')}</option>
          {revisions.map(item => <option key={item.id} value={item.id}>#{item.number} · {item.state}</option>)}
        </select>
        <label htmlFor="studio-backtest-candidate">{t('Revize B (kandidát)', 'Revision B (candidate)')}</label>
        <select id="studio-backtest-candidate" className="input" value={candidateId} onChange={e => edit(setCandidateId)(e.target.value)}>
          <option value="">{t('Vyberte revizi', 'Select a revision')}</option>
          {revisions.map(item => <option key={item.id} value={item.id}>#{item.number} · {item.state}</option>)}
        </select>
        <label htmlFor="studio-backtest-from">{t('Od', 'From')}</label>
        <input id="studio-backtest-from" className="input" type="date" value={from} onChange={e => edit(setFrom)(e.target.value)} />
        <label htmlFor="studio-backtest-to">{t('Do', 'To')}</label>
        <input id="studio-backtest-to" className="input" type="date" value={to} onChange={e => edit(setTo)(e.target.value)} />
        <label htmlFor="studio-backtest-threshold">{t('Práh materiality', 'Materiality threshold')}</label>
        <input id="studio-backtest-threshold" className="input" inputMode="decimal" placeholder="1.00" value={threshold} onChange={e => edit(setThreshold)(e.target.value)} />
      </div>
      <label htmlFor="studio-backtest-portfolio">{t('Zaznamenané portfolio (JSON)', 'Recorded portfolio (JSON)')}</label>
      <textarea id="studio-backtest-portfolio" className="input" rows={8} spellCheck={false} value={portfolioText}
        onChange={e => edit(setPortfolioText)(e.target.value)} placeholder='{"zone": "Europe/Prague", "accounts": [...]}' />
      <div>
        <button type="button" className="btn btn-secondary" onClick={() => void run('backtest')} disabled={!canRun} aria-busy={busy}>
          {busy ? t('Přehrávám…', 'Replaying…') : t('Spustit backtest', 'Run backtest')}
        </button>
      </div>
      <div>
        <label htmlFor="studio-explain-account">{t('ID účtu v portfoliu', 'Account ID in portfolio')}</label>
        <input id="studio-explain-account" className="input" value={accountId}
          onChange={e => edit(setAccountId)(e.target.value)} />
        <button type="button" className="btn btn-secondary" disabled={!canRun || !accountId.trim()}
          onClick={() => void run('explain')}>
          {t('Vysvětlit pravidla kandidáta', 'Explain candidate rules')}
        </button>
      </div>
      {traceError && <p role="alert">{traceError}</p>}
      {trace && (
        <section aria-label={t('Průběh pravidel', 'Rule trace')}>
          <h4>{t('Průběh pravidel', 'Rule trace')} · {trace.accountId}</h4>
          <p>{t('Hash revize', 'Revision hash')} <code>{trace.revisionHash}</code></p>
          {trace.trace.length === 0 && <p>{t('V tomto období nevznikly žádné instrukce.', 'No instructions were emitted in this period.')}</p>}
          {trace.trace.map(day => (
            <details key={day.on}>
              <summary>{day.on} · {day.instructions.length} {t('instrukcí', 'instructions')}</summary>
              <ol>
                {day.instructions.map((instruction, index) => (
                  <li key={index}>
                    <code>{String(instruction.type)}</code> · <code>{String(instruction.ruleId)}</code>
                    {typeof instruction.irPath === 'string' && <> · <code>{instruction.irPath}</code></>}
                  </li>
                ))}
              </ol>
            </details>
          ))}
        </section>
      )}
      {inputError && <p role="alert">{inputError}</p>}
      {busy && <p role="status" data-testid="backtest-loading">{t('Backtest běží…', 'Backtest running…')}</p>}
      {view?.state === 'error' && <BacktestError failure={view.failure} status={view.status} message={view.message} t={t} />}
      {view?.state === 'identical' && (
        <div data-testid="backtest-identical" role="status">
          <p>{t('Žádné rozdíly: obě revize dávají nad tímto portfoliem stejné výsledky.', 'No differences: both revisions produce the same outcomes over this portfolio.')}</p>
          <DiffHeader diff={view.diff} t={t} />
        </div>
      )}
      {view?.state === 'changed' && <DiffResult diff={view.diff} t={t} />}
    </section>
  )
}

function failureText(failure: BacktestFailure, t: (cs: string, en: string) => string): string {
  switch (failure) {
    case 'unauthorized': return t('Nemáte oprávnění spustit backtest (vyžaduje catalog.author).', 'You are not authorised to run a backtest (requires catalog.author).')
    case 'bad_request': return t('Katalog odmítl vstup (portfolio, rozsah nebo práh).', 'The catalog refused the input (portfolio, range or threshold).')
    case 'not_found': return t('Nabídka nebo revize nebyla nalezena.', 'Offering or revision not found.')
    case 'conflict': return t('Backtest nelze spustit pro tyto revize (např. chybí chování nebo publikovaný základ).', 'The backtest cannot run for these revisions (for example no behaviour or no published baseline).')
    case 'busy': return t('Kapacita backtestu je vyčerpaná; zkuste to za chvíli.', 'Backtest capacity is exhausted; try again shortly.')
    case 'timeout': return t('Backtest nestihl doběhnout v časovém limitu; zmenšete portfolio nebo období.', 'The backtest timed out; shrink the portfolio or the range.')
    case 'unavailable': return t('Služba katalogu není dostupná.', 'The catalog service is unavailable.')
    case 'server_error': return t('Katalog vrátil chybu serveru.', 'The catalog returned a server error.')
    case 'invalid_diff': return t('Diff je neplatný (valid=false): chyba interpretu, nejde o výsledek.', 'The diff is invalid (valid=false): an interpreter defect, not a result.')
    case 'malformed': return t('Odpověď není dokument behaviour-diff.v1.', 'The response is not a behaviour-diff.v1 document.')
  }
}

function BacktestError({ failure, status, message, t }: {
  failure: BacktestFailure; status?: number; message: string; t: (cs: string, en: string) => string
}) {
  return (
    <div role="alert" data-testid="backtest-error" data-failure={failure}>
      <p>{failureText(failure, t)}{status ? ` (HTTP ${status})` : ''}</p>
      {message && <p><code>{message}</code></p>}
    </div>
  )
}

function DiffHeader({ diff, t }: { diff: BehaviourDiffDocument; t: (cs: string, en: string) => string }) {
  return (
    <dl>
      <dt>{t('Revize A', 'Revision A')}</dt><dd><code>{diff.revisionA.productCode} · {diff.revisionA.revisionHash.slice(0, 12)}</code></dd>
      <dt>{t('Revize B', 'Revision B')}</dt><dd><code>{diff.revisionB.productCode} · {diff.revisionB.revisionHash.slice(0, 12)}</code></dd>
      <dt>{t('Období', 'Range')}</dt><dd>{diff.range.from} – {diff.range.to} ({diff.range.days} {t('dní', 'days')}, {diff.range.zone})</dd>
      <dt>{t('Účty v portfoliu', 'Accounts in portfolio')}</dt><dd>{diff.portfolio.accounts}</dd>
    </dl>
  )
}

function DiffResult({ diff, t }: { diff: BehaviourDiffDocument; t: (cs: string, en: string) => string }) {
  return (
    <div data-testid="backtest-changed">
      <DiffHeader diff={diff} t={t} />
      <p data-testid="backtest-summary">
        {t('Změněné účty', 'Changed accounts')}: <b>{diff.changedAccounts}</b> / {diff.portfolio.accounts} ·{' '}
        {t('Změna znaménka', 'Sign changed')}: <b>{diff.signChanged.length}</b> ·{' '}
        {t('Nad prahem', 'Over threshold')} ({diff.materialityThreshold}): <b>{diff.thresholdCrossed.length}</b>
      </p>
      <table aria-label={t('Souhrnný výsledek', 'Aggregate outcome')}>
        <thead><tr><th>{t('Výsledek A', 'Outcome A')}</th><th>{t('Výsledek B', 'Outcome B')}</th><th>Δ</th></tr></thead>
        <tbody><tr><td>{diff.aggregate.outcome.a}</td><td>{diff.aggregate.outcome.b}</td><td>{diff.aggregate.outcome.delta}</td></tr></tbody>
      </table>
      {diff.aggregate.posted.length > 0 && (
        <table aria-label={t('Zaúčtování podle pravidla', 'Postings by rule')}>
          <thead><tr><th>ruleId</th><th>{t('Třída', 'Class')}</th><th>{t('Netto A', 'Net A')}</th><th>{t('Netto B', 'Net B')}</th><th>Δ</th></tr></thead>
          <tbody>{diff.aggregate.posted.map(row => (
            <tr key={`${row.ruleId}:${row.accountingClass}`}><td><code>{row.ruleId}</code></td><td>{row.accountingClass}</td><td>{row.a.net}</td><td>{row.b.net}</td><td>{row.deltaNet}</td></tr>
          ))}</tbody>
        </table>
      )}
      {diff.aggregate.instructionCounts.length > 0 && (
        <table aria-label={t('Počty instrukcí podle pravidla', 'Instruction counts by rule')}>
          <thead><tr><th>ruleId</th><th>{t('Druh', 'Kind')}</th><th>A</th><th>B</th><th>Δ</th></tr></thead>
          <tbody>{diff.aggregate.instructionCounts.map(row => (
            <tr key={`${row.ruleId}:${row.kind}`}><td><code>{row.ruleId}</code></td><td>{row.kind}</td><td>{row.a}</td><td>{row.b}</td><td>{row.delta}</td></tr>
          ))}</tbody>
        </table>
      )}
      {diff.accounts.length > 0 && (
        <table aria-label={t('Změněné účty', 'Changed accounts')}>
          <thead><tr><th>{t('Účet', 'Account')}</th><th>{t('Výsledek A', 'Outcome A')}</th><th>{t('Výsledek B', 'Outcome B')}</th><th>Δ</th><th>{t('Odmítnuté A/B', 'Rejected A/B')}</th><th>{t('Příznaky', 'Flags')}</th></tr></thead>
          <tbody>{diff.accounts.map(row => (
            <tr key={row.account}>
              <td><code>{row.account}</code></td><td>{row.outcome.a}</td><td>{row.outcome.b}</td><td>{row.outcome.delta}</td>
              <td>{row.rejectedPostings.a}/{row.rejectedPostings.b}</td>
              <td>{[row.signChanged && t('změna znaménka', 'sign changed'), row.thresholdCrossed && t('nad prahem', 'over threshold')].filter(Boolean).join(', ')}</td>
            </tr>
          ))}</tbody>
        </table>
      )}
    </div>
  )
}
