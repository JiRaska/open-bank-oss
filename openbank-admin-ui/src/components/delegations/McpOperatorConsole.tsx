// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: the customer MCP channel operator console — Clients, Connections, the four-eyes
// queue with break-glass reviews, warehouse History and the fraud/abuse panel. Every call goes
// through the BFF operator route (ADR-0056). Tightening (revoke one connection, suspend a client)
// is one operator's act; loosening (unsuspend) and the permanent bulk revoke are proposals another
// operator decides. delegation-service enforces that; this screen only makes it legible.

'use client'

import { useCallback, useEffect, useState, type FormEvent } from 'react'
import { useAuth } from '@/lib/auth/useAuth'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { classifyBffFailure } from '@/lib/services/bff'
import { Tabs } from '@/components/ui/Tabs'
import { StatusBadge } from '@/components/ui/StatusBadge'
import { HumanReference } from '@/components/ui/HumanReference'
import {
  MCP_HISTORY_MARTS,
  REASON_CODES,
  isUuid,
  type BreakGlassReview,
  type McpActionApproval,
  type McpClientRow,
  type McpConnection,
  type ReasonCode,
} from '@/lib/delegations/mcpOperator'

const BASE = '/api/delegations/mcp-channel/operator'

type View = 'clients' | 'connections' | 'approvals' | 'history' | 'fraud'
type Load<T> = { state: 'loading' } | { state: 'ok'; data: T } | { state: 'unavailable'; kind: UnavailableKind }

async function load<T>(url: string): Promise<Load<T>> {
  try {
    const res = await fetch(url, { cache: 'no-store' })
    if (!res.ok) return { state: 'unavailable', kind: await classifyBffFailure(res) }
    return { state: 'ok', data: (await res.json()) as T }
  } catch {
    return { state: 'unavailable', kind: 'unreachable' }
  }
}

/** One write. Returns null on success, or a calm message key (never a raw HTTP status). */
async function act(url: string, body: unknown, requestKey?: string): Promise<'ok' | 'self' | 'stale' | 'denied' | 'failed'> {
  try {
    const headers: Record<string, string> = { 'content-type': 'application/json' }
    if (requestKey) headers['x-request-id'] = requestKey
    const res = await fetch(url, { method: 'POST', headers, body: JSON.stringify(body) })
    if (res.ok) return 'ok'
    if (res.status === 403) {
      const b = await res.json().catch(() => null) as { message?: string; error?: string } | null
      return /own|segregation|maker|review their own/i.test(`${b?.message ?? ''} ${b?.error ?? ''}`) ? 'self' : 'denied'
    }
    if (res.status === 409) return 'stale'
    return 'failed'
  } catch {
    return 'failed'
  }
}

function useOutcomeText() {
  const { t } = useLanguage()
  return (o: Awaited<ReturnType<typeof act>>) => ({
    ok: t('Hotovo.', 'Done.'),
    self: t('Tento krok musí provést jiný operátor (čtyři oči).', 'A different operator must take this step (four eyes).'),
    stale: t('Stav se mezitím změnil. Obnovte a zkuste znovu.', 'The state changed in the meantime. Refresh and try again.'),
    denied: t('K této akci nemáte oprávnění.', 'You are not allowed to take this action.'),
    failed: t('Akci se nepodařilo provést. Zkuste to znovu.', 'The action did not complete. Try again.'),
  })[o]
}

/**
 * An MCP client's id is its registered, human-chosen name on the allowlist (for example an
 * assistant vendor's short name), not an opaque key, so it is the primary label.
 */
function ClientName({ name }: { name: string }) {
  return <span className="font-mono">{name}</span>
}

function ReasonSelect({ value, onChange, id }: { value: ReasonCode | ''; onChange: (v: ReasonCode | '') => void; id: string }) {
  const { t } = useLanguage()
  const labels: Record<ReasonCode, string> = {
    SUSPECTED_ABUSE: t('Podezření na zneužití', 'Suspected abuse'),
    CLIENT_COMPROMISED: t('Kompromitovaný klient', 'Client compromised'),
    CUSTOMER_REQUEST: t('Žádost zákazníka', 'Customer request'),
    REGULATORY_ORDER: t('Regulatorní příkaz', 'Regulatory order'),
    CLIENT_OFFBOARDED: t('Klient ukončen', 'Client offboarded'),
    INCIDENT_RESOLVED: t('Incident vyřešen', 'Incident resolved'),
    FALSE_POSITIVE: t('Planý poplach', 'False positive'),
  }
  return (
    <select id={id} className="input" value={value} onChange={e => onChange(e.target.value as ReasonCode | '')}
      aria-label={t('Důvod', 'Reason')}>
      <option value="">{t('Vyberte důvod…', 'Choose a reason…')}</option>
      {REASON_CODES.map(code => <option key={code} value={code}>{labels[code]}</option>)}
    </select>
  )
}

function ClientsView({ canOperate, onChanged }: { canOperate: boolean; onChanged: () => void }) {
  const { t, language } = useLanguage()
  const outcomeText = useOutcomeText()
  const [rows, setRows] = useState<Load<{ clients: McpClientRow[] }>>({ state: 'loading' })
  const [pending, setPending] = useState<{ clientId: string; action: 'suspend' | 'unsuspend' | 'bulk' } | null>(null)
  const [reason, setReason] = useState<ReasonCode | ''>('')
  const [message, setMessage] = useState<string | null>(null)

  const refresh = useCallback(() => {
    void load<{ clients: McpClientRow[] }>(`${BASE}/clients`).then(setRows)
  }, [])
  useEffect(refresh, [refresh])

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (!pending || !reason) return
    const id = encodeURIComponent(pending.clientId)
    const outcome = pending.action === 'suspend'
      ? await act(`${BASE}/clients/${id}/suspend`, { reasonCode: reason })
      : await act(
        `${BASE}/clients/${id}/${pending.action === 'unsuspend' ? 'unsuspend-requests' : 'bulk-revoke-requests'}`,
        { reasonCode: reason },
        crypto.randomUUID(),
      )
    setMessage(outcome === 'ok' && pending.action !== 'suspend'
      ? t('Návrh čeká na rozhodnutí jiného operátora.', 'The proposal now waits for another operator to decide.')
      : outcomeText(outcome))
    setPending(null)
    setReason('')
    refresh()
    onChanged()
  }

  if (rows.state === 'loading') return <p className="text-sm text-muted-foreground">{t('Načítám…', 'Loading…')}</p>
  if (rows.state === 'unavailable') {
    return <DataUnavailable kind={rows.kind} service="delegation-service" feature={t('MCP klienti', 'MCP clients')} lang={language} dense />
  }
  if (rows.data.clients.length === 0) {
    return <DataUnavailable kind="no_data" service="delegation-service" feature={t('MCP klienti', 'MCP clients')} lang={language} dense />
  }
  return (
    <div className="space-y-3">
      {message && <p role="status" className="text-sm">{message}</p>}
      <table className="table w-full text-sm" data-testid="mcp-clients">
        <thead>
          <tr>
            <th>{t('Klient', 'Client')}</th>
            <th>{t('Aktivní připojení', 'Active connections')}</th>
            <th>{t('Aktivní oprávnění', 'Active grants')}</th>
            <th>{t('Zákazníci', 'Customers')}</th>
            <th>{t('Odvoláno za 30 dní', 'Revoked in 30 days')}</th>
            <th>{t('Stav', 'State')}</th>
            {canOperate && <th>{t('Akce', 'Actions')}</th>}
          </tr>
        </thead>
        <tbody>
          {rows.data.clients.map(row => (
            <tr key={row.clientId}>
              <td><ClientName name={row.clientId} /></td>
              <td>{row.activeConnections}</td>
              <td>{row.activeGrants}</td>
              <td>{row.connectedParties}</td>
              <td>{row.revokedLast30Days}</td>
              <td>
                <StatusBadge
                  status={row.suspensionState}
                  tone={row.suspensionState === 'SUSPENDED' ? 'danger' : 'success'}
                  label={row.suspensionState === 'SUSPENDED' ? t('Pozastaven', 'Suspended') : t('Aktivní', 'Active')}
                />
              </td>
              {canOperate && (
                <td className="space-x-2">
                  {row.suspensionState === 'SUSPENDED' ? (
                    <button type="button" className="btn btn-secondary btn-sm"
                      onClick={() => setPending({ clientId: row.clientId, action: 'unsuspend' })}>
                      {t('Navrhnout obnovení', 'Propose lifting')}
                    </button>
                  ) : (
                    <button type="button" className="btn btn-danger btn-sm"
                      onClick={() => setPending({ clientId: row.clientId, action: 'suspend' })}>
                      {t('Nouzově pozastavit', 'Kill switch')}
                    </button>
                  )}
                  <button type="button" className="btn btn-secondary btn-sm"
                    onClick={() => setPending({ clientId: row.clientId, action: 'bulk' })}>
                    {t('Navrhnout hromadné odvolání', 'Propose bulk revoke')}
                  </button>
                </td>
              )}
            </tr>
          ))}
        </tbody>
      </table>
      {pending && (
        <form onSubmit={submit} className="card p-4 space-y-2" aria-label={t('Potvrzení akce', 'Confirm action')}>
          <p className="text-sm">
            {pending.action === 'suspend'
              ? t(
                'Pozastavení platí okamžitě pro všechna připojení klienta. Do 24 hodin ho musí zkontrolovat jiný operátor.',
                'The suspension applies immediately to every connection of this client. Another operator must review it within 24 hours.',
              )
              : t(
                'Tento krok jen vytvoří návrh. Provede se až po schválení jiným operátorem.',
                'This only creates a proposal. It takes effect once another operator approves it.',
              )}
          </p>
          <ReasonSelect id="mcp-client-reason" value={reason} onChange={setReason} />
          <div className="space-x-2">
            <button type="submit" className="btn btn-primary btn-sm" disabled={!reason}>{t('Potvrdit', 'Confirm')}</button>
            <button type="button" className="btn btn-secondary btn-sm" onClick={() => setPending(null)}>{t('Zrušit', 'Cancel')}</button>
          </div>
        </form>
      )}
    </div>
  )
}

type EntityRef = { type: string; id: string; label: string; sublabel?: string }

function ConnectionsView({ canOperate }: { canOperate: boolean }) {
  const { t, language } = useLanguage()
  const outcomeText = useOutcomeText()
  const [term, setTerm] = useState('')
  const [hint, setHint] = useState<string | null>(null)
  const [parties, setParties] = useState<EntityRef[] | null>(null)
  const [party, setParty] = useState<EntityRef | null>(null)
  const [result, setResult] = useState<Load<{ connections: McpConnection[] }> | null>(null)
  const [revoking, setRevoking] = useState<string | null>(null)
  const [reason, setReason] = useState<ReasonCode | ''>('')
  const [message, setMessage] = useState<string | null>(null)

  // ADR-0228: a person is found through the governed entity-resolution facade; only the party id
  // it returns is ever sent to delegation-service (admin-ui rule #2).
  async function find(e: FormEvent) {
    e.preventDefault()
    const q = term.trim()
    if (q.length < 2) {
      setHint(t('Zadejte alespoň 2 znaky.', 'Enter at least 2 characters.'))
      return
    }
    setHint(null)
    setParty(null)
    setResult(null)
    try {
      const res = await fetch(`/api/entities/resolve?q=${encodeURIComponent(q)}`, { cache: 'no-store' })
      const body = res.ok ? (await res.json()) as { results?: EntityRef[] } : null
      setParties((body?.results ?? []).filter(r => r.type === 'party' && isUuid(r.id)))
      if (!res.ok) setHint(t('Vyhledání zákazníka je nyní nedostupné.', 'Customer search is unavailable right now.'))
    } catch {
      setParties([])
      setHint(t('Vyhledání zákazníka je nyní nedostupné.', 'Customer search is unavailable right now.'))
    }
  }

  async function open(target: EntityRef) {
    setParty(target)
    setResult({ state: 'loading' })
    setResult(await load(`${BASE}/connections?partyId=${encodeURIComponent(target.id)}`))
  }

  async function search() {
    if (party) await open(party)
  }

  async function revoke(e: FormEvent) {
    e.preventDefault()
    if (!revoking || !reason) return
    setMessage(outcomeText(await act(`${BASE}/connections/${revoking}/revoke`, { reasonCode: reason })))
    setRevoking(null)
    setReason('')
    await search()
  }

  return (
    <div className="space-y-3">
      <form onSubmit={find} className="flex gap-2" role="search" aria-label={t('Hledat připojení zákazníka', 'Find customer connections')}>
        <input className="input" value={term} onChange={e => setTerm(e.target.value)}
          placeholder={t('Jméno, číslo klienta nebo e-mail', 'Name, customer number or e-mail')} aria-label={t('Hledat zákazníka', 'Find customer')} />
        <button type="submit" className="btn btn-primary btn-sm">{t('Hledat', 'Search')}</button>
      </form>
      {hint && <p className="text-sm text-muted-foreground">{hint}</p>}
      {parties && !party && (
        parties.length === 0
          ? <p className="text-sm text-muted-foreground">{t('Žádný zákazník neodpovídá.', 'No customer matches.')}</p>
          : (
            <ul className="space-y-1" data-testid="mcp-party-results">
              {parties.map(p => (
                <li key={p.id}>
                  <button type="button" className="btn btn-secondary btn-sm" onClick={() => void open(p)}>
                    {p.label}{p.sublabel ? ` — ${p.sublabel}` : ''}
                  </button>
                </li>
              ))}
            </ul>
          )
      )}
      {message && <p role="status" className="text-sm">{message}</p>}
      {result?.state === 'loading' && <p className="text-sm text-muted-foreground">{t('Načítám…', 'Loading…')}</p>}
      {result?.state === 'unavailable' && (
        <DataUnavailable kind={result.kind} service="delegation-service" feature={t('MCP připojení', 'MCP connections')} lang={language} dense />
      )}
      {result?.state === 'ok' && result.data.connections.length === 0 && (
        <DataUnavailable kind="no_data" service="delegation-service" feature={t('MCP připojení', 'MCP connections')} lang={language} dense />
      )}
      {result?.state === 'ok' && result.data.connections.map(conn => (
        <div key={conn.connectionId} className="card p-4 space-y-2" data-testid="mcp-connection">
          <div className="flex flex-wrap items-center gap-2">
            <ClientName name={conn.clientId} />
            <StatusBadge status={conn.status} tone={conn.status === 'ACTIVE' ? 'success' : 'neutral'} label={conn.status} />
            <span className="text-xs text-muted-foreground">
              {conn.hosted ? t('hostované připojení', 'hosted connection') : t('připojení s klíčem DPoP', 'DPoP key-bound connection')}
            </span>
          </div>
          <dl className="grid gap-2 text-xs md:grid-cols-4">
            <div><dt className="font-medium">{t('Připojeno', 'Connected')}</dt><dd>{conn.activatedAt ?? '—'}</dd></div>
            <div><dt className="font-medium">{t('Platí do', 'Expires')}</dt><dd>{conn.expiresAt ?? '—'}</dd></div>
            <div>
              <dt className="font-medium">{t('Odvoláno', 'Revoked')}</dt>
              <dd>{conn.revokedAt ? `${conn.revokedAt} (${conn.revokedByKind ?? '—'}, ${conn.revokedReasonCode ?? '—'})` : '—'}</dd>
            </div>
            <div><dt className="font-medium">{t('Otisk klíče (HMAC)', 'Key ref (HMAC)')}</dt><dd className="font-mono break-all">{conn.jktRef?.slice(0, 16) ?? '—'}</dd></div>
          </dl>
          <ul className="text-xs">
            {conn.grants.map(grant => (
              <li key={grant.grantId}>
                <HumanReference label={grant.resourceType === 'ACCOUNT' ? t('Účet', 'Account') : grant.resourceType} reference={grant.resourceId} copyLabel={t('Kopírovat ID', 'Copy id')} /> — {grant.status} — {grant.capabilities.join(', ')}
              </li>
            ))}
          </ul>
          {canOperate && conn.status === 'ACTIVE' && (
            revoking === conn.connectionId ? (
              <form onSubmit={revoke} className="space-x-2" aria-label={t('Odvolat připojení', 'Revoke connection')}>
                <ReasonSelect id={`revoke-${conn.connectionId}`} value={reason} onChange={setReason} />
                <button type="submit" className="btn btn-danger btn-sm" disabled={!reason}>{t('Odvolat nyní', 'Revoke now')}</button>
                <button type="button" className="btn btn-secondary btn-sm" onClick={() => setRevoking(null)}>{t('Zrušit', 'Cancel')}</button>
              </form>
            ) : (
              <button type="button" className="btn btn-danger btn-sm" onClick={() => setRevoking(conn.connectionId)}>
                {t('Odvolat připojení', 'Revoke connection')}
              </button>
            )
          )}
        </div>
      ))}
    </div>
  )
}

function ApprovalsView({ canOperate, version }: { canOperate: boolean; version: number }) {
  const { t, language } = useLanguage()
  const outcomeText = useOutcomeText()
  const [approvals, setApprovals] = useState<Load<McpActionApproval[]>>({ state: 'loading' })
  const [reviews, setReviews] = useState<Load<BreakGlassReview[]>>({ state: 'loading' })
  const [decisionReason, setDecisionReason] = useState('')
  const [message, setMessage] = useState<string | null>(null)

  const refresh = useCallback(() => {
    void load<McpActionApproval[]>(`${BASE}/action-approvals?state=PROPOSED`).then(setApprovals)
    void load<BreakGlassReview[]>(`${BASE}/breakglass-reviews?state=OPEN`).then(setReviews)
  }, [])
  useEffect(refresh, [refresh, version])

  async function decide(id: string, approve: boolean) {
    if (!decisionReason.trim()) {
      setMessage(t('Uveďte zdůvodnění rozhodnutí.', 'Give a reason for the decision.'))
      return
    }
    setMessage(outcomeText(await act(`${BASE}/action-approvals/${id}/decision`, { approve, reason: decisionReason.trim() })))
    setDecisionReason('')
    refresh()
  }

  async function closeReview(id: string, outcome: 'CONFIRMED' | 'DISPUTED') {
    setMessage(outcomeText(await act(`${BASE}/breakglass-reviews/${id}/close`, { outcome })))
    refresh()
  }

  const opLabel = (op: McpActionApproval['operation']) =>
    op === 'UNSUSPEND' ? t('Obnovení klienta', 'Lift suspension') : t('Hromadné odvolání', 'Bulk revoke')

  return (
    <div className="space-y-4">
      {message && <p role="status" className="text-sm">{message}</p>}
      <section aria-labelledby="mcp-four-eyes" className="space-y-2">
        <h3 id="mcp-four-eyes" className="text-sm font-semibold">{t('Čeká na druhého operátora', 'Waiting for a second operator')}</h3>
        {approvals.state === 'unavailable' && (
          <DataUnavailable kind={approvals.kind} service="delegation-service" feature={t('Fronta čtyř očí', 'Four-eyes queue')} lang={language} dense />
        )}
        {approvals.state === 'ok' && approvals.data.length === 0 && (
          <p className="text-sm text-muted-foreground">{t('Žádné návrhy nečekají.', 'No proposals are waiting.')}</p>
        )}
        {approvals.state === 'ok' && approvals.data.length > 0 && (
          <>
            {canOperate && (
              <input className="input w-full" value={decisionReason} onChange={e => setDecisionReason(e.target.value)} maxLength={500}
                placeholder={t('Zdůvodnění rozhodnutí', 'Reason for the decision')} aria-label={t('Zdůvodnění rozhodnutí', 'Reason for the decision')} />
            )}
            <ul className="space-y-2">
              {approvals.data.map(a => (
                <li key={a.id} className="card p-3 text-sm" data-testid="mcp-approval">
                  <div><strong>{opLabel(a.operation)}</strong> — <ClientName name={a.clientId} /> — {a.reasonCode}</div>
                  <div className="text-xs text-muted-foreground">{t('Navrhl', 'Proposed by')} {a.proposedBy}, {a.proposedAt}</div>
                  {canOperate && (
                    <div className="mt-2 space-x-2">
                      <button type="button" className="btn btn-primary btn-sm" onClick={() => void decide(a.id, true)}>{t('Schválit a provést', 'Approve and execute')}</button>
                      <button type="button" className="btn btn-secondary btn-sm" onClick={() => void decide(a.id, false)}>{t('Zamítnout', 'Reject')}</button>
                    </div>
                  )}
                </li>
              ))}
            </ul>
          </>
        )}
      </section>
      <section aria-labelledby="mcp-breakglass" className="space-y-2">
        <h3 id="mcp-breakglass" className="text-sm font-semibold">{t('Kontrola nouzových pozastavení', 'Break-glass reviews')}</h3>
        {reviews.state === 'unavailable' && (
          <DataUnavailable kind={reviews.kind} service="delegation-service" feature={t('Kontroly pozastavení', 'Suspension reviews')} lang={language} dense />
        )}
        {reviews.state === 'ok' && reviews.data.length === 0 && (
          <p className="text-sm text-muted-foreground">{t('Žádné otevřené kontroly.', 'No open reviews.')}</p>
        )}
        {reviews.state === 'ok' && reviews.data.map(r => (
          <div key={r.id} className="card p-3 text-sm" data-testid="mcp-review">
            <div><ClientName name={r.clientId} /> — {t('pozastavil', 'suspended by')} {r.openedBy}</div>
            <div className="text-xs text-muted-foreground">{t('Termín kontroly', 'Review due')} {r.dueAt}</div>
            {canOperate && (
              <div className="mt-2 space-x-2">
                <button type="button" className="btn btn-primary btn-sm" onClick={() => void closeReview(r.id, 'CONFIRMED')}>{t('Potvrdit oprávněnost', 'Confirm justified')}</button>
                <button type="button" className="btn btn-secondary btn-sm" onClick={() => void closeReview(r.id, 'DISPUTED')}>{t('Zpochybnit', 'Dispute')}</button>
              </div>
            )}
          </div>
        ))}
      </section>
    </div>
  )
}

function HistoryView() {
  const { t } = useLanguage()
  // ADR-0384 D3: the gold marts arrive with the warehouse slice. Until they are registered in the
  // governed query registry this is an explicit, visible state — never an empty chart.
  if (MCP_HISTORY_MARTS.length === 0) {
    return (
      <div className="card p-4 text-sm" data-testid="mcp-history-unavailable">
        <p className="font-medium">{t('Historie ze skladu dat zatím není k dispozici.', 'Warehouse history is not available yet.')}</p>
        <p className="text-muted-foreground mt-1">{t(
          'Denní ukazatele kanálu, výsledky klientů a kohorty připojení se zobrazí, jakmile budou zaregistrovány příslušné datové marty.',
          'Daily channel KPIs, per-client scorecards and connection cohorts appear once their data marts are registered.',
        )}</p>
      </div>
    )
  }
  return null
}

function FraudView() {
  const { t } = useLanguage()
  return (
    <div className="card p-4 text-sm" data-testid="mcp-fraud-placeholder">
      <p className="font-medium">{t('Signály podvodů a zneužití zatím nejsou napojeny.', 'Fraud and abuse signals are not connected yet.')}</p>
      <p className="text-muted-foreground mt-1">{t(
        'Ukazatele zneužití kanálu a vazba na případy podvodů se zde objeví po napojení služby pro podvody (ADR-0384 D5), nejprve ve stínovém režimu.',
        'Channel abuse indicators and links to fraud cases appear here once fraud-service is connected (ADR-0384 D5), in shadow mode first.',
      )}</p>
    </div>
  )
}

export function McpOperatorConsole() {
  const { t } = useLanguage()
  const { hasPermission } = useAuth()
  const canOperate = hasPermission('delegations:mcp-operate')
  const [view, setView] = useState<View>('clients')
  const [version, setVersion] = useState(0)

  const items = [
    { id: 'clients' as const, label: t('Klienti', 'Clients') },
    { id: 'connections' as const, label: t('Připojení', 'Connections') },
    { id: 'approvals' as const, label: t('Čtyři oči a kontroly', 'Four eyes and reviews') },
    { id: 'history' as const, label: t('Historie', 'History') },
    { id: 'fraud' as const, label: t('Podvody a zneužití', 'Fraud and abuse') },
  ]

  return (
    <section aria-labelledby="mcp-operator-title" className="card p-4 space-y-3">
      <h2 id="mcp-operator-title" className="text-sm font-semibold">{t('Správa kanálu', 'Channel operations')}</h2>
      <Tabs items={items} value={view} onChange={setView} label={t('Sekce správy kanálu', 'Channel operations sections')} idPrefix="mcp-operator" />
      <div role="tabpanel" id={`mcp-operator-panel-${view}`} aria-labelledby={`mcp-operator-tab-${view}`}>
        {view === 'clients' && <ClientsView canOperate={canOperate} onChanged={() => setVersion(v => v + 1)} />}
        {view === 'connections' && <ConnectionsView canOperate={canOperate} />}
        {view === 'approvals' && <ApprovalsView canOperate={canOperate} version={version} />}
        {view === 'history' && <HistoryView />}
        {view === 'fraud' && <FraudView />}
      </div>
    </section>
  )
}
