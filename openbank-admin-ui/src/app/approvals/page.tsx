// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Agent approval queue (ADR-0031 D4: agents propose, governance disposes). The
// ui-assistant can only RECORD proposals (draft_ticket, write_proposal tier) — they
// sit PROPOSED here until a human approves or rejects. Approval is the operator's
// recorded sign-off; the agent never executes. Segregation of duties (approver ≠
// author) is enforced by the agent.

import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import * as Dialog from '@radix-ui/react-dialog'
import Link from 'next/link'
import { useSingleFlight, wasSkipped } from '@/lib/mutations/singleFlight'
import { useSession } from 'next-auth/react'
import { CheckCircle2, XCircle, Clock, ClipboardCheck, RefreshCw, ShieldCheck, ShieldQuestion, AlertTriangle, Bot, ExternalLink, Search } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { PageHeader } from '@/components/ui/PageHeader'
import { QueueReview } from '@/components/agent/OperatorActions'
import { AgentIdentityBadge } from '@/components/approvals/AgentIdentityBadge'
import { resolveAgentIdentity, type AgentIdentityRegistry } from '@/lib/governance/agentIdentity'
import { AuthGuard, Can } from '@/components/auth/AuthGuard'
import {
  approvalWorkbenchHref,
  filterAndSortDomainApprovals,
  type ApprovalAgeBand,
  type ApprovalAmountBand,
  type ApprovalDomain,
  type ApprovalSortOrder,
  type DomainApprovalItem,
} from '@/lib/approvals/triage'
import type { ApprovalRiskClass } from '@/lib/approvals/risk'
import { parseAgentProposalList, parseApprovalInbox, type AgentProposal as Proposal, type ApprovalInboxItem as InboxItem } from '@/lib/approvals/evidence'
import { classifyBffFailure } from '@/lib/services/bff'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'

type DecisionIntent = { proposal: Proposal; approve: boolean }

const STATE_META: Record<string, { color: string; bg: string; border: string; Icon: React.ElementType; cs: string; en: string }> = {
  PROPOSED: { color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)', Icon: Clock, cs: 'Čeká na rozhodnutí', en: 'Pending' },
  APPROVED: { color: 'var(--success-text)', bg: 'var(--success-bg)', border: 'var(--success-border)', Icon: CheckCircle2, cs: 'Schváleno', en: 'Approved' },
  REJECTED: { color: 'var(--danger-text)', bg: 'var(--danger-bg)', border: 'var(--danger-border)', Icon: XCircle, cs: 'Zamítnuto', en: 'Rejected' },
}

const MAKER_KIND_LABELS: Record<NonNullable<DomainApprovalItem['makerActorKind']>, { cs: string; en: string }> = {
  HUMAN: { cs: 'Člověk', en: 'Human' },
  AI_AGENT: { cs: 'AI agent', en: 'AI agent' },
  SERVICE_ACCOUNT: { cs: 'Servisní účet', en: 'Service account' },
  CUSTOMER_PARTY: { cs: 'Zákaznická strana', en: 'Customer party' },
  UNKNOWN: { cs: 'Původ neověřen', en: 'Origin unverified' },
}

// ADR-0227 D3: risk-class facet, derived by the BFF from rules.yaml action-class metadata.
const RISK_LABELS: Record<ApprovalRiskClass, { cs: string; en: string; color: string; bg: string; border: string }> = {
  MONEY_PATH: { cs: 'Peněžní tok', en: 'Money path', color: 'var(--danger-text)', bg: 'var(--danger-bg)', border: 'var(--danger-border)' },
  DESTRUCTIVE: { cs: 'Destruktivní', en: 'Destructive', color: 'var(--warning-text)', bg: 'var(--warning-bg)', border: 'var(--warning-border)' },
  OPERATIONAL: { cs: 'Operační', en: 'Operational', color: 'var(--info-text)', bg: 'var(--info-bg)', border: 'var(--info-border)' },
}

export default function ApprovalsPage() {
  const { t, language } = useLanguage()
  const dateLocale = language === 'cs' ? 'cs-CZ' : 'en-GB'
  const { data: session } = useSession()
  const decidedBy = session?.user?.email || session?.user?.name || 'operator'

  const [rows, setRows] = useState<Proposal[]>([])
  const [domainItems, setDomainItems] = useState<InboxItem[]>([])
  const [domainSources, setDomainSources] = useState<Record<string, string>>({})
  const [domainLoadFailed, setDomainLoadFailed] = useState(false)
  const [agentLoadFailure, setAgentLoadFailure] = useState<UnavailableKind | null>(null)
  const [loading, setLoading] = useState(true)
  const flight = useSingleFlight()
  const [decisionIntent, setDecisionIntent] = useState<DecisionIntent | null>(null)
  const decisionTriggerRef = useRef<HTMLButtonElement | null>(null)
  const [error, setError] = useState<string | null>(null)
  // The enforced charter registry (agents.yaml). `null` while it is still being fetched or
  // after the fetch failed — resolveAgentIdentity turns both into `unverifiable`, and
  // `registryLoading` keeps the two apart in the UI (#5904).
  const [registry, setRegistry] = useState<AgentIdentityRegistry | null>(null)
  const [registryLoading, setRegistryLoading] = useState(true)
  const [domainFilter, setDomainFilter] = useState<ApprovalDomain | 'all'>('all')
  const [domainQuery, setDomainQuery] = useState('')
  const [domainSort, setDomainSort] = useState<ApprovalSortOrder>('oldest')
  // ADR-0227 D3 facets. Amount/risk/age default to 'all': the amount band in particular matches
  // nothing until a source actually persists amounts (see triage.ts — no amount is never zero).
  const [amountBand, setAmountBand] = useState<ApprovalAmountBand | 'all'>('all')
  const [riskFilter, setRiskFilter] = useState<ApprovalRiskClass | 'all'>('all')
  const [ageBand, setAgeBand] = useState<ApprovalAgeBand | 'all'>('all')

  const load = useCallback(async () => {
    setLoading(true)
    const [proposalsResult, inboxResult] = await Promise.all([
      fetch('/api/agent/proposals?state=all', { cache: 'no-store' }).then(async response => {
        if (!response.ok) {
          const failure = response.status === 502
            ? 'unreachable' as const
            : response.status === 401 || response.status === 403 ? 'unauthorized' as const : await classifyBffFailure(response)
          return { ok: false as const, failure }
        }
        const proposals = parseAgentProposalList(await response.json().catch(() => null))
        return proposals ? { ok: true as const, proposals } : { ok: false as const, failure: 'error' as const }
      }).catch(() => ({ ok: false as const, failure: 'unreachable' as const })),
      fetch('/api/approvals/pending', { cache: 'no-store' }).then(async response => {
        if (!response.ok) return { ok: false as const }
        const inbox = parseApprovalInbox(await response.json().catch(() => null))
        return inbox ? { ok: true as const, inbox } : { ok: false as const }
      }).catch(() => ({ ok: false as const })),
    ])

    if (proposalsResult.ok) {
      setRows(proposalsResult.proposals)
      setAgentLoadFailure(null)
    } else {
      setAgentLoadFailure(proposalsResult.failure)
    }

    if (inboxResult.ok) {
      setDomainItems(inboxResult.inbox.items)
      setDomainSources(inboxResult.inbox.sources)
      setDomainLoadFailed(false)
    } else {
      // Retain any last successful snapshot, but never let it look current or empty.
      setDomainLoadFailed(true)
    }
    setLoading(false)
  }, [])

  useEffect(() => {
    const initialLoad = window.setTimeout(() => { void load() }, 0)
    return () => window.clearTimeout(initialLoad)
  }, [load])

  // Charter lookup is deliberately a separate read from the queue: a registry that cannot be
  // read must degrade the IDENTITY column only, never blank the queue itself.
  useEffect(() => {
    let cancelled = false
    void (async () => {
      try {
        const res = await fetch('/api/governance/agent-identities', { cache: 'no-store' })
        if (!res.ok) throw new Error('registry')
        const body = (await res.json()) as AgentIdentityRegistry
        if (!cancelled) setRegistry(body)
      } catch {
        if (!cancelled) setRegistry(null)
      } finally {
        if (!cancelled) setRegistryLoading(false)
      }
    })()
    return () => { cancelled = true }
  }, [])

  // Keyed per proposal so approve and reject of the SAME proposal contend, while
  // two different proposals stay independent (#7104). Segregation of duties is
  // enforced server-side and is untouched by this lock.
  const decide = async (p: Proposal, approve: boolean, reason: string): Promise<boolean> => {
    let succeeded = false
    const outcome = await flight.run(`proposal:${p.id}`, async () => {
    try {
      const res = await fetch('/api/agent/proposals', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        // Legacy BFF versions still require decidedBy. New BFF/provider versions bind
        // audit identity to the authenticated session/token and ignore this client value.
        body: JSON.stringify({ proposalId: p.id, approve, decidedBy, reason }),
      })
      if (!res.ok) {
        const e = await res.json().catch(() => ({}))
        setError(e.error || t('Chyba při rozhodování', 'Decision failed'))
      } else {
        setError(null)
        await load()
        succeeded = true
      }
    } catch {
      setError('unreachable')
    }
    })
    if (wasSkipped(outcome)) return false
    return succeeded
  }

  const requestDecision = (proposal: Proposal, approve: boolean, trigger: HTMLButtonElement) => {
    decisionTriggerRef.current = trigger
    setError(null)
    setDecisionIntent({ proposal, approve })
  }

  const closeDecision = () => {
    const trigger = decisionTriggerRef.current
    setDecisionIntent(null)
    setError(null)
    requestAnimationFrame(() => { if (trigger?.isConnected) trigger.focus() })
  }

  const pending = useMemo(() => rows.filter(r => r.state === 'PROPOSED'), [rows])
  const decided = useMemo(() => rows.filter(r => r.state !== 'PROPOSED'), [rows])
  // Sources that answered anything other than 200 — a 403 here is ordinary (lending's list is
  // desk-role gated while this page is not), and it must never look like an empty queue.
  const unavailableSources = useMemo(
    () => Object.entries(domainSources).filter(([, v]) => v === 'unavailable' || v === 'forbidden'),
    [domainSources],
  )
  const notConfiguredSources = useMemo(
    () => Object.entries(domainSources).filter(([, v]) => v === 'not-configured').map(([k]) => k),
    [domainSources],
  )
  const domainApprovalItems = useMemo(
    () => domainItems.filter((item): item is DomainApprovalItem => item.domain !== 'agent'),
    [domainItems],
  )
  const domainOptions = useMemo(
    () => [...new Set(domainApprovalItems.map(item => item.domain))].sort(),
    [domainApprovalItems],
  )
  const visibleDomainItems = useMemo(
    () => filterAndSortDomainApprovals(domainApprovalItems, domainFilter, domainSort, domainQuery, {
      amountBand, riskClass: riskFilter, ageBand,
    }),
    [domainApprovalItems, domainFilter, domainQuery, domainSort, amountBand, riskFilter, ageBand],
  )

  return (
    <AuthGuard permission="approvals:view">
    <div>
      <PageHeader
        breadcrumb={<div className="breadcrumb"><span>OpenBank</span><span className="breadcrumb-sep">/</span><span className="breadcrumb-current">{t('Schvalování', 'Approvals')}</span></div>}
        icon={<ClipboardCheck size={18} aria-hidden="true" />}
        title={t('Fronta schvalování', 'Approval inbox')}
        subtitle={t('Žádosti ze schvalovacích front kontrolujte zde a rozhodněte v příslušné službě. Návrhy AI agentů vyžadují schválení člověkem odlišným od autora.', 'Review approval requests here and decide them in their governed service. AI agent proposals require approval by a human other than the author.')}
        actions={<button type="button" onClick={load} disabled={loading} aria-busy={loading}
          aria-label={t('Obnovit schvalovací frontu', 'Refresh approval queue')} className="btn btn-secondary" style={{ display: 'flex', alignItems: 'center', gap: 6, fontSize: 12 }}>
          <RefreshCw aria-hidden="true" size={14} className={loading ? 'animate-spin' : ''} /> {t('Obnovit', 'Refresh')}
        </button>}
      />

      {error && (
        <div role="alert" className="card" style={{ padding: 12, marginBottom: 16, borderLeft: '3px solid var(--danger)', display: 'flex', gap: 8, alignItems: 'center', color: 'var(--danger-text)', background: 'var(--danger-bg)', fontSize: 13 }}>
          <AlertTriangle aria-hidden="true" size={15} /> {error === 'unreachable' ? t('Agent je nedostupný.', 'Agent unreachable.') : error}
        </div>
      )}

      {/* ADR-0227 D2/D4: domain maker-checker queues, federated. Read-only here — disposal
          belongs to the governed per-domain flows (money-path adds SCA). */}
      <div style={{ fontSize: 12, fontWeight: 700, textTransform: 'uppercase', letterSpacing: '0.05em', color: 'var(--text-secondary)', margin: '4px 0 10px' }}>
        {t('Schvalovací fronty', 'Approval queues')} ({domainApprovalItems.length})
      </div>
      {domainLoadFailed && (
        <div className="card" role="alert" style={{
          padding: 14, marginBottom: 16, fontSize: 13,
          color: 'var(--warning-text)', background: 'var(--warning-bg)', border: '1px solid var(--warning-border)',
        }}>
          {t(
            'Doménovou schvalovací frontu se nepodařilo načíst. Případná zobrazená data jsou z posledního úspěšného načtení; prázdný seznam neznamená, že nic nečeká.',
            'Domain approval inbox could not be loaded. Any displayed data is from the last successful read; an empty list does not mean nothing is pending.',
          )}
        </div>
      )}
      {unavailableSources.length > 0 && (
        <div className="card" style={{
          padding: 14, marginBottom: 16, fontSize: 13,
          color: 'var(--warning-text)', background: 'var(--warning-bg)', border: '1px solid var(--warning-border)',
        }}>
          {t(
            `Fronta není úplná — nepodařilo se ověřit úplnost zdrojů: ${unavailableSources.map(([name, state]) => `${name} (${state === 'forbidden' ? 'přístup odepřen' : 'požadavek selhal'})`).join(', ')}. Prázdný seznam neznamená, že nic nečeká.`,
            `This queue is incomplete — could not verify completeness of: ${unavailableSources.map(([name, state]) => `${name} (${state === 'forbidden' ? 'access denied' : 'request failed'})`).join(', ')}. An empty list does not mean nothing is pending.`,
          )}
        </div>
      )}
      {notConfiguredSources.length > 0 && (
        <div className="card" style={{
          padding: 14, marginBottom: 16, fontSize: 13,
          color: 'var(--text-secondary)', background: 'var(--surface-2)', border: '1px solid var(--border)',
        }}>
          {t(
            `Část fronty zatím není napojená: ${notConfiguredSources.join(', ')}. Rozhodnutí z těchto domén se zde nezobrazí, dokud jejich read endpoint nebude dostupný.`,
            `Some queues are not connected yet: ${notConfiguredSources.join(', ')}. Decisions from these domains will not appear here until their read endpoint is available.`,
          )}
        </div>
      )}
      {!loading && !domainLoadFailed && unavailableSources.length === 0 && notConfiguredSources.length === 0 && domainApprovalItems.length === 0 && (
        <div className="card" style={{ padding: 16, marginBottom: 16, color: 'var(--text-secondary)', fontSize: 13 }}>
          {t('Žádná doménová schvalování nečekají.', 'No domain approvals pending.')}
        </div>
      )}
      {domainApprovalItems.length > 0 && (
        <div className="card" role="group" aria-label={t('Filtry doménové fronty', 'Domain queue filters')} style={{ padding: 14, marginBottom: 12, display: 'flex', gap: 12, alignItems: 'end', flexWrap: 'wrap' }}>
          <div style={{ flex: '2 1 240px' }}>
            <label htmlFor="approval-domain-search" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Hledat ve frontě', 'Search queue')}</label>
            <div style={{ position: 'relative' }}>
              <Search aria-hidden="true" size={14} style={{ position: 'absolute', left: 10, top: '50%', transform: 'translateY(-50%)', color: 'var(--text-tertiary)' }} />
              <input id="approval-domain-search" className="input" type="search" value={domainQuery} onChange={event => setDomainQuery(event.target.value)} placeholder={t('Akce, zdroj nebo žadatel', 'Action, resource or requester')} style={{ width: '100%', paddingLeft: 32 }} />
            </div>
          </div>
          <div style={{ flex: '1 1 180px' }}>
            <label htmlFor="approval-domain-filter" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Oblast schvalování', 'Approval area')}</label>
            <select id="approval-domain-filter" className="input" value={domainFilter} onChange={event => setDomainFilter(event.target.value as ApprovalDomain | 'all')} style={{ width: '100%' }}>
              <option value="all">{t('Všechny oblasti', 'All areas')}</option>
              {domainOptions.map(domain => <option key={domain} value={domain}>{domain}</option>)}
            </select>
          </div>
          <div style={{ flex: '1 1 180px' }}>
            <label htmlFor="approval-domain-sort" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Pořadí', 'Order')}</label>
            <select id="approval-domain-sort" className="input" value={domainSort} onChange={event => setDomainSort(event.target.value as ApprovalSortOrder)} style={{ width: '100%' }}>
              <option value="oldest">{t('Nejstarší první', 'Oldest first')}</option>
              <option value="newest">{t('Nejnovější první', 'Newest first')}</option>
            </select>
          </div>
          <div style={{ flex: '1 1 160px' }}>
            <label htmlFor="approval-risk-filter" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Třída rizika', 'Risk class')}</label>
            <select id="approval-risk-filter" className="input" value={riskFilter} onChange={event => setRiskFilter(event.target.value as ApprovalRiskClass | 'all')} style={{ width: '100%' }}>
              <option value="all">{t('Všechny třídy', 'All classes')}</option>
              {(Object.keys(RISK_LABELS) as ApprovalRiskClass[]).map(risk => (
                <option key={risk} value={risk}>{t(RISK_LABELS[risk].cs, RISK_LABELS[risk].en)}</option>
              ))}
            </select>
          </div>
          <div style={{ flex: '1 1 160px' }}>
            <label htmlFor="approval-age-band" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Stáří žádosti', 'Request age')}</label>
            <select id="approval-age-band" className="input" value={ageBand} onChange={event => setAgeBand(event.target.value as ApprovalAgeBand | 'all')} style={{ width: '100%' }}>
              <option value="all">{t('Všechna stáří', 'All ages')}</option>
              <option value="lt4h">{t('Méně než 4 hodiny', 'Under 4 hours')}</option>
              <option value="4h-1d">4h–24h</option>
              <option value="1d-7d">1–7 {t('dní', 'days')}</option>
              <option value="gt7d">{t('Starší než 7 dní', 'Older than 7 days')}</option>
            </select>
          </div>
          <div style={{ flex: '1 1 160px' }}>
            <label htmlFor="approval-amount-band" style={{ display: 'block', marginBottom: 5, fontSize: 11, fontWeight: 700, color: 'var(--text-secondary)' }}>{t('Částka', 'Amount')}</label>
            <select id="approval-amount-band" className="input" value={amountBand} onChange={event => setAmountBand(event.target.value as ApprovalAmountBand | 'all')} style={{ width: '100%' }}>
              <option value="all">{t('Všechny částky', 'All amounts')}</option>
              <option value="lt1k">&lt;1k</option>
              <option value="1k-10k">1k–10k</option>
              <option value="10k-100k">10k–100k</option>
              <option value="gt100k">&gt;100k</option>
            </select>
          </div>
          <span role="status" aria-live="polite" style={{ flex: '0 0 auto', paddingBottom: 9, fontSize: 11, color: 'var(--text-tertiary)' }}>
            {t(`Zobrazeno ${visibleDomainItems.length} z ${domainApprovalItems.length}`, `Showing ${visibleDomainItems.length} of ${domainApprovalItems.length}`)}
          </span>
        </div>
      )}
      {!loading && domainApprovalItems.length > 0 && visibleDomainItems.length === 0 && (
        <div className="card" style={{ padding: 16, marginBottom: 12, color: 'var(--text-secondary)', fontSize: 13 }}>
          {t('Žádné čekající žádosti neodpovídají vybraným filtrům.', 'No pending approvals match the selected filters.')}
        </div>
      )}
      <div style={{ display: 'grid', gap: 10, marginBottom: 24 }}>
        {visibleDomainItems.map(item => {
          const workbenchHref = approvalWorkbenchHref(item)
          return <div key={`${item.domain}:${item.id}`} data-testid={`domain-approval-${item.domain}:${item.id}`} className="card" style={{ padding: 14, display: 'flex', alignItems: 'center', gap: 12, flexWrap: 'wrap' }}>
            <span style={{
              fontSize: 10, fontWeight: 800, padding: '2px 8px', borderRadius: 10, textTransform: 'uppercase',
              color: 'var(--info-text)', background: 'var(--info-bg)', border: '1px solid var(--info-border)', flexShrink: 0,
            }}>
              {item.domain}
            </span>
            <div style={{ flex: 1, minWidth: 0 }}>
              <div style={{ fontSize: 13, fontWeight: 700, color: 'var(--text-primary)', fontFamily: 'var(--font-mono)' }}>{item.action}</div>
              {item.summary && (
                <div data-testid="approval-summary" style={{ fontSize: 12, color: 'var(--text-secondary)', marginTop: 3, overflowWrap: 'anywhere' }}>
                  {item.summary}
                </div>
              )}
              <div style={{ fontSize: 11, color: 'var(--text-tertiary)', marginTop: 2 }}>
                {item.resourceId && <span data-testid="approval-resource" style={{ fontFamily: 'var(--font-mono)' }}>{item.resourceId} · </span>}
                {item.maker && <span data-testid="approval-maker">{t('navrhl', 'by')} {item.maker}</span>}
                <span data-testid="approval-maker-kind" style={{ marginLeft: 6 }}>
                  · {t(MAKER_KIND_LABELS[item.makerActorKind ?? 'UNKNOWN'].cs, MAKER_KIND_LABELS[item.makerActorKind ?? 'UNKNOWN'].en)}
                </span>
                {item.proposedAt && <time dateTime={item.proposedAt}> · {new Date(item.proposedAt).toLocaleString(dateLocale)}</time>}
              </div>
            </div>
            {item.riskClass && (() => {
              const risk = RISK_LABELS[item.riskClass]
              return (
                <span data-testid="approval-risk" style={{
                  fontSize: 10, fontWeight: 800, padding: '2px 8px', borderRadius: 10, textTransform: 'uppercase',
                  color: risk.color, background: risk.bg, border: `1px solid ${risk.border}`, flexShrink: 0,
                }}>
                  {t(risk.cs, risk.en)}
                </span>
              )
            })()}
            {item.amount != null && (
              <span data-testid="approval-amount" style={{ fontSize: 12, fontWeight: 700, color: 'var(--text-primary)', flexShrink: 0 }}>
                {item.amount}{item.currency ? ` ${item.currency}` : ''}
              </span>
            )}
            <span style={{ fontSize: 10, fontWeight: 700, color: 'var(--warning-text)', background: 'var(--warning-bg)', border: '1px solid var(--warning-border)', padding: '2px 7px', borderRadius: 20, textTransform: 'uppercase', flexShrink: 0 }}>
              {t('Čeká', 'Pending')}
            </span>
            {workbenchHref && <Link href={workbenchHref} className="btn btn-secondary" aria-label={t('Otevřít řízenou kontrolu žádosti', 'Open governed review for this approval')} style={{ fontSize: 11, textDecoration: 'none' }}>
              {t('Otevřít řízenou kontrolu', 'Open governed review')} <ExternalLink aria-hidden="true" size={12} />
            </Link>}
            {!loading && !domainLoadFailed && domainSources[item.domain] === 'ok' && (
              <QueueReview key={item.action + ':' + item.proposedAt} domain={item.domain} id={item.id} />
            )}
          </div>
        })}
      </div>

      <div style={{ fontSize: 12, fontWeight: 700, textTransform: 'uppercase', letterSpacing: '0.05em', color: 'var(--text-secondary)', margin: '4px 0 10px' }}>
        {t('Čeká na rozhodnutí (AI agent)', 'Pending (AI agent)')} ({pending.length})
      </div>
      {!loading && agentLoadFailure && (
        <div className="card" style={{ padding: 0, marginBottom: 12 }}>
          <DataUnavailable
            kind={agentLoadFailure}
            service={t('Agent-service', 'Agent-service')}
            feature={t('Fronta AI návrhů', 'AI proposal queue')}
            lang={language}
            dense
            title={rows.length > 0 ? t('Zobrazuji poslední ověřené návrhy', 'Showing the last verified proposals') : undefined}
            detail={rows.length > 0
              ? t('Nové načtení selhalo. Návrhy níže pocházejí z poslední úspěšné obnovy a nemusí být aktuální.', 'The refresh failed. Proposals below come from the last successful read and may be stale.')
              : undefined}
          >
            <button type="button" className="btn btn-secondary" onClick={load} disabled={loading} aria-busy={loading}>
              <RefreshCw aria-hidden="true" size={13} /> {t('Zkusit znovu', 'Retry')}
            </button>
          </DataUnavailable>
        </div>
      )}
      {!loading && !agentLoadFailure && pending.length === 0 && (
        <div className="card" style={{ padding: 20, color: 'var(--text-secondary)', fontSize: 13 }}>
          {t('Žádné návrhy nečekají na schválení. Agent může návrh vytvořit nástrojem draft_ticket.', 'No proposals awaiting approval. The agent can create one via the draft_ticket tool.')}
        </div>
      )}
      <div style={{ display: 'grid', gap: 12 }}>
        {pending.map(p => {
          const m = STATE_META[p.state]
          // Provenance comes from the enforced charter registry, never from the shape of the
          // proposedBy string. `unresolved` means agents.yaml has no such actor; `unverifiable`
          // means we could not read agents.yaml and must not claim either way (#5904).
          const identity = resolveAgentIdentity(p.proposedBy, registry)
          const chartered = identity.status === 'chartered'
          // The provider exposes proposedBy but no authenticated human-provenance field.
          // A legacy `agent.icon=user` decoration does not establish a human author.
          const proposerKind = chartered ? 'agent' : 'unverified'
          // Caution is still required when AI authorship cannot be ruled out, but the copy
          // must not assert that an unverified actor definitely was an AI agent.
          const ProposerIcon = proposerKind === 'agent' ? Bot : ShieldQuestion
          return (
            <div key={p.id} className="card" style={{ padding: 18, borderLeft: `3px solid ${chartered ? 'var(--warning-text)' : m.color}` }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 10, marginBottom: 8 }}>
                <div style={{ fontSize: 15, fontWeight: 700, color: 'var(--text-primary)', display: 'flex', alignItems: 'center', gap: 8 }}>
                  <span aria-hidden="true" data-proposer-kind={proposerKind} style={{ width: 28, height: 28, borderRadius: 8, background: proposerKind === 'agent' ? 'var(--warning-bg)' : 'var(--surface-2)', color: proposerKind === 'agent' ? 'var(--warning-text)' : 'var(--text-secondary)', display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}><ProposerIcon size={15} /></span>
                  {p.title}
                  <AgentIdentityBadge identity={identity} loading={registryLoading} lang={language} />
                </div>
                <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, flexShrink: 0, fontSize: 11, fontWeight: 700, color: m.color, background: m.bg, border: `1px solid ${m.border}`, padding: '2px 8px', borderRadius: 20 }}>
                  <m.Icon size={11} /> {t(m.cs, m.en)}
                </span>
              </div>
              {!registryLoading && (
                <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12, color: 'var(--warning-text)', background: 'var(--warning-bg)', border: '1px solid var(--warning-border)', borderRadius: 6, padding: '8px 10px', marginBottom: 8 }}>
                  <AlertTriangle size={14} style={{ flexShrink: 0 }} />
                  {proposerKind === 'agent'
                    ? t(
                      'Tento návrh vytvořila AI. Nezakládá žádnou autoritu — než schválíš, nezávisle ověř, že je legitimní a žádaný (ADR-0080).',
                      'This proposal was generated by AI. It carries no authority on its own — independently verify it is legitimate and intended before approving (ADR-0080).',
                    )
                    : t(
                      'Původ tohoto návrhu nelze ověřit. Než schválíš, nezávisle ověř jeho legitimitu a záměr (ADR-0080).',
                      'This proposal’s authorship cannot be verified. Independently check its legitimacy and intent before approving (ADR-0080).',
                    )}
                </div>
              )}
              <div style={{ fontSize: 13, color: 'var(--text-secondary)', lineHeight: 1.5, marginBottom: 8 }}>{p.rationale}</div>
              <div style={{ fontSize: 12, color: 'var(--text-primary)', background: 'var(--surface-2)', borderRadius: 6, padding: '8px 10px', marginBottom: 10 }}>
                <span style={{ fontWeight: 700 }}>{t('Navrhovaná akce: ', 'Suggested action: ')}</span>{p.suggestedAction}
              </div>
              <div style={{ fontSize: 11, color: 'var(--text-tertiary)', marginBottom: 10 }}>
                {t('Navrhl', 'Proposed by')} <b>{chartered ? p.agent?.displayName ?? p.proposedBy : p.proposedBy}</b>
                <span className="mono"> · {p.proposedBy}</span>
                {p.modelId ? <span className="mono"> · {p.modelId}</span> : null} · {new Date(p.proposedAt).toLocaleString(dateLocale)}
              </div>
              <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
                <Can permission="agent:decide" fallback={<span style={{ color: 'var(--text-tertiary)', fontSize: 12 }}>{t('Rozhodování vyžaduje oprávnění agenta.', 'Decision access requires agent authorization.')}</span>}>
                  <button type="button" aria-label={t(`Zkontrolovat a schválit návrh ${p.title}`, `Review and approve proposal ${p.title}`)} aria-busy={flight.isRunning(`proposal:${p.id}`)} onClick={event => requestDecision(p, true, event.currentTarget)} disabled={flight.isRunning(`proposal:${p.id}`)}
                    style={{ display: 'flex', alignItems: 'center', gap: 5, fontSize: 12, fontWeight: 600, padding: '6px 14px', borderRadius: 6, border: '1px solid var(--success-border)', background: 'var(--success-bg)', color: 'var(--success-text)', cursor: 'pointer' }}>
                    <CheckCircle2 aria-hidden="true" size={14} /> {t('Schválit', 'Approve')}
                  </button>
                  <button type="button" aria-label={t(`Zkontrolovat a zamítnout návrh ${p.title}`, `Review and reject proposal ${p.title}`)} aria-busy={flight.isRunning(`proposal:${p.id}`)} onClick={event => requestDecision(p, false, event.currentTarget)} disabled={flight.isRunning(`proposal:${p.id}`)}
                    style={{ display: 'flex', alignItems: 'center', gap: 5, fontSize: 12, fontWeight: 600, padding: '6px 14px', borderRadius: 6, border: '1px solid var(--danger-border)', background: 'var(--danger-bg)', color: 'var(--danger-text)', cursor: 'pointer' }}>
                    <XCircle aria-hidden="true" size={14} /> {t('Zamítnout', 'Reject')}
                  </button>
                </Can>
              </div>
            </div>
          )
        })}
      </div>

      {decided.length > 0 && (
        <>
          <div style={{ fontSize: 12, fontWeight: 700, textTransform: 'uppercase', letterSpacing: '0.05em', color: 'var(--text-secondary)', margin: '24px 0 10px', display: 'flex', alignItems: 'center', gap: 6 }}>
            <ShieldCheck size={13} /> {t('Rozhodnuté', 'Decided')} ({decided.length})
          </div>
          <div className="card" style={{ padding: 0, overflow: 'hidden' }}>
            <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 13 }}>
              <thead>
                <tr style={{ textAlign: 'left', color: 'var(--text-secondary)', background: 'var(--surface-2)' }}>
                  <th style={{ padding: '8px 14px' }}>{t('Návrh', 'Proposal')}</th>
                  <th style={{ padding: '8px 14px' }}>{t('Stav', 'State')}</th>
                  <th style={{ padding: '8px 14px' }}>{t('Rozhodl', 'Decided by')}</th>
                  <th style={{ padding: '8px 14px' }}>{t('Důvod', 'Reason')}</th>
                </tr>
              </thead>
              <tbody>
                {decided.map(p => {
                  const m = STATE_META[p.state]
                  return (
                    <tr key={p.id} style={{ borderTop: '1px solid var(--border)' }}>
                      <td style={{ padding: '8px 14px', color: 'var(--text-primary)', fontWeight: 600 }}>{p.title}</td>
                      <td style={{ padding: '8px 14px' }}>
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 4, color: m.color, fontWeight: 700 }}><m.Icon size={12} /> {t(m.cs, m.en)}</span>
                      </td>
                      <td style={{ padding: '8px 14px', color: 'var(--text-secondary)' }}>{p.decidedBy || '—'}</td>
                      <td style={{ padding: '8px 14px', color: 'var(--text-tertiary)' }}>{p.decisionReason || '—'}</td>
                    </tr>
                  )
                })}
              </tbody>
            </table>
          </div>
        </>
      )}
      {decisionIntent && <ApprovalDecisionDialog
        intent={decisionIntent}
        busy={flight.isRunning(`proposal:${decisionIntent.proposal.id}`)}
        failed={error !== null}
        onCancel={closeDecision}
        onConfirm={async reason => {
          const succeeded = await decide(decisionIntent.proposal, decisionIntent.approve, reason)
          if (succeeded) setDecisionIntent(null)
        }}
      />}
    </div>
    </AuthGuard>
  )
}

function ApprovalDecisionDialog({ intent, busy, failed, onCancel, onConfirm }: {
  intent: DecisionIntent
  busy: boolean
  failed: boolean
  onCancel: () => void
  onConfirm: (reason: string) => Promise<void>
}) {
  const { t } = useLanguage()
  const [reason, setReason] = useState('')
  const action = intent.approve ? t('Schválit návrh', 'Approve proposal') : t('Zamítnout návrh', 'Reject proposal')

  return <Dialog.Root open onOpenChange={open => { if (!open && !busy) onCancel() }}>
    <Dialog.Portal>
      <Dialog.Overlay style={{ position: 'fixed', inset: 0, zIndex: 1200, background: 'rgba(15,23,42,.68)' }} />
      <Dialog.Content
        className="card"
        role="alertdialog"
        aria-busy={busy}
        onEscapeKeyDown={event => { if (busy) event.preventDefault() }}
        onPointerDownOutside={event => { if (busy) event.preventDefault() }}
        onCloseAutoFocus={event => event.preventDefault()}
        style={{ position: 'fixed', zIndex: 1201, top: '50%', left: '50%', transform: 'translate(-50%, -50%)', width: 'min(560px, calc(100% - 40px))', maxHeight: 'calc(100dvh - 40px)', overflowY: 'auto', padding: 22 }}
      >
    <div style={{ display: 'flex', gap: 10, alignItems: 'flex-start' }}>
      <AlertTriangle aria-hidden="true" size={19} style={{ color: intent.approve ? 'var(--warning)' : 'var(--danger)', flexShrink: 0, marginTop: 2 }} />
      <div>
        <Dialog.Title style={{ margin: 0, fontSize: 17, fontWeight: 750 }}>{action}: {intent.proposal.title}</Dialog.Title>
        <Dialog.Description style={{ margin: '6px 0 0', fontSize: 12.5, lineHeight: 1.5, color: 'var(--text-secondary)' }}>
          {intent.approve
            ? t('Tímto zaznamenáte lidské schválení. Návrh smí pokračovat jen podle svého řízeného následného procesu; AI tím nezískává oprávnění jednat sama.', 'This records human approval. The proposal may proceed only through its governed follow-up process; this does not authorize the AI to act on its own.')
            : t('Tímto zaznamenáte lidské zamítnutí. Návrh se neprovede a důvod zůstane v auditní stopě.', 'This records human rejection. The proposal will not be executed and the reason remains in the audit trail.')}
        </Dialog.Description>
      </div>
    </div>
    <div style={{ marginTop: 14, padding: '11px 12px', borderRadius: 8, background: 'var(--surface-2)', border: '1px solid var(--border)', fontSize: 12.5 }}>
      <div><strong>{t('Navrhl', 'Proposed by')}:</strong> {intent.proposal.agent?.displayName ?? intent.proposal.proposedBy}</div>
      <div style={{ marginTop: 5 }}><strong>{t('Navrhovaná akce', 'Suggested action')}:</strong> {intent.proposal.suggestedAction}</div>
    </div>
    <label htmlFor="approval-decision-reason" style={{ display: 'block', marginTop: 14, fontSize: 12.5, fontWeight: 700 }}>
      {t('Důvod rozhodnutí (povinný, součást auditní stopy)', 'Decision reason (required, recorded in the audit trail)')}
    </label>
    <textarea
      id="approval-decision-reason"
      aria-label={t('Důvod rozhodnutí návrhu', 'Decision reason for proposal')}
      autoFocus
      rows={4}
      maxLength={1000}
      value={reason}
      onChange={event => setReason(event.target.value)}
      disabled={busy}
      style={{ width: '100%', marginTop: 6, padding: '9px 10px', borderRadius: 7, border: '1px solid var(--border)', background: 'var(--surface)', color: 'var(--text-primary)', resize: 'vertical', font: 'inherit' }}
    />
    {failed && <p role="alert" style={{ margin: '12px 0 0', padding: '10px 12px', borderRadius: 8, color: 'var(--danger-text)', background: 'var(--danger-bg)', border: '1px solid var(--danger-border)', fontSize: 12 }}>
      {t('Rozhodnutí se nepodařilo uložit. Nic se nezměnilo; zkontrolujte připojení a zkuste to znovu.', 'The decision could not be recorded. Nothing changed; check the connection and try again.')}
    </p>}
    <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, marginTop: 18 }}>
      <button type="button" className="btn btn-secondary" disabled={busy} onClick={onCancel}>{t('Zpět ke kontrole', 'Back to review')}</button>
      <button type="button" className={intent.approve ? 'btn btn-primary' : 'btn btn-danger'} disabled={busy || !reason.trim()} aria-busy={busy} onClick={() => void onConfirm(reason.trim())}>
        {busy ? t('Ukládám rozhodnutí…', 'Recording decision…') : intent.approve ? t('Potvrdit schválení', 'Confirm approval') : t('Potvrdit zamítnutí', 'Confirm rejection')}
      </button>
    </div>
      </Dialog.Content>
    </Dialog.Portal>
  </Dialog.Root>
}
