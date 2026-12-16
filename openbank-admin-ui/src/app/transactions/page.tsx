// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useViewFilters } from '@/lib/navigation/viewFilters'
import { useEffect, useRef, useState } from 'react'
import { ArrowLeftRight, Search, SearchX, RefreshCw, Filter, X } from 'lucide-react'
import { PartySearch, partyDisplayName, type PartyHit } from '@/components/party/PartySearch'
import { isValidIban, normalizeIban } from '@/lib/validation/iban'
import { svcUrl, classifyBffFailure, type BffFailure } from '@/lib/services/bff'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { EmptyState, PageHeader, StatusBadge } from '@/components/ui'
import { ContextualInsights } from '@/components/insights/ContextualInsights'
import { PAYMENT_INSIGHTS } from '@/components/insights/catalog'
import { Can } from '@/components/auth/AuthGuard'
import {
  parseTransactionSearchResult,
  TRANSACTION_STATUSES,
  TRANSACTION_TYPES,
  type TransactionSearchResult,
  type TransactionStatus,
  type TransactionType,
} from '@/lib/transactions/transactionSearchContract'

// A transaction type describes the movement; it is not a success/failure verdict.
// Keep its taxonomy visually neutral and reserve semantic colour for lifecycle status.
const TYPE_LABELS: Record<TransactionType, { cs: string; en: string }> = {
  DEBIT: { cs: 'Debet', en: 'Debit' },
  CREDIT: { cs: 'Kredit', en: 'Credit' },
  TRANSFER: { cs: 'Převod', en: 'Transfer' },
  FEE: { cs: 'Poplatek', en: 'Fee' },
  INTEREST: { cs: 'Úrok', en: 'Interest' },
  REVERSAL: { cs: 'Storno', en: 'Reversal' },
  ADJUSTMENT: { cs: 'Úprava', en: 'Adjustment' },
}

const STATUS_LABELS: Record<TransactionStatus, { cs: string; en: string }> = {
  PENDING: { cs: 'Čeká', en: 'Pending' },
  PROCESSING: { cs: 'Zpracovává se', en: 'Processing' },
  COMPLETED: { cs: 'Dokončeno', en: 'Completed' },
  FAILED: { cs: 'Selhalo', en: 'Failed' },
  REVERSED: { cs: 'Stornováno', en: 'Reversed' },
}

const PAGE_SIZE = 50
const REQUEST_SIZE = PAGE_SIZE + 1

interface TransactionResultPage extends TransactionSearchResult {
  hasNextPage: boolean
}

interface ClientAccount { id: string; iban?: string | null; accountNumber?: string | null; currency?: string | null; status?: string | null }

export default function TransactionsPage() {
  const { t, language } = useLanguage()
  const [showFilters, setShowFilters] = useState(false)
  const [loading, setLoading] = useState(false)
  const [failure, setFailure] = useState<BffFailure | null>(null)
  const [result, setResult] = useState<TransactionResultPage | null>(null)
  const [resultQueryKey, setResultQueryKey] = useState<string | null>(null)
  const searchGeneration = useRef(0)
  const activeRequest = useRef<AbortController | null>(null)

  // Search fields
  const [accountId, setAccountId]         = useState('')
  const [accountLabel, setAccountLabel]   = useState('')
  const [client, setClient]               = useState<PartyHit | null>(null)
  const [clientAccounts, setClientAccounts] = useState<ClientAccount[] | null>(null)
  const [accountsLoading, setAccountsLoading] = useState(false)
  const [accountsFailed, setAccountsFailed] = useState(false)
  const [ibanHint, setIbanHint]           = useState<string | null>(null)
  const [iban, setIban]                   = useState('')
  const [bban, setBban]                   = useState('')
  const [referenceNumber, setReferenceNumber] = useState('')
  const [endToEndId, setEndToEndId]       = useState('')
  const [counterparty, setCounterparty]   = useState('')
  const [status, setStatus]               = useState('')
  const [type, setType]                   = useState('')
  const [dateFrom, setDateFrom]           = useState('')
  const [dateTo, setDateTo]               = useState('')
  const [amountMin, setAmountMin]         = useState('')
  const [amountMax, setAmountMax]         = useState('')

  useViewFilters({
    accountId: [accountId, setAccountId],
    iban: [iban, setIban],
    bban: [bban, setBban],
    referenceNumber: [referenceNumber, setReferenceNumber],
    endToEndId: [endToEndId, setEndToEndId],
    counterparty: [counterparty, setCounterparty],
    status: [status, setStatus],
    type: [type, setType],
    dateFrom: [dateFrom, setDateFrom],
    dateTo: [dateTo, setDateTo],
    amountMin: [amountMin, setAmountMin],
    amountMax: [amountMax, setAmountMax],
  })

  const hasFilters = [iban, bban, referenceNumber, endToEndId, counterparty, status, type, dateFrom, dateTo, amountMin, amountMax].some(Boolean)
  // Kept from this branch (the empty states read it), minus `channel`: #9410 removed that filter
  // deliberately — neither openbank-transaction-service's openapi.yaml nor transactionSearchContract
  // has a `channel`, so the control was sending a parameter the API does not know.
  const hasSearchCriteria = [accountId, iban, bban, referenceNumber, endToEndId, counterparty, status, type, dateFrom, dateTo, amountMin, amountMax].some(Boolean)
  const queryKey = [accountId, iban, bban, referenceNumber, endToEndId, counterparty, status, type, dateFrom, dateTo, amountMin, amountMax].join('\u0000')
  const queryChanged = result !== null && resultQueryKey !== queryKey
  const invalidDateRange = Boolean(dateFrom && dateTo && dateFrom > dateTo)
  const invalidAmountRange = Boolean(amountMin && amountMax && Number(amountMin) > Number(amountMax))
  const invalidSearchRange = invalidDateRange || invalidAmountRange
  const typeLabel = (value: TransactionType) => TYPE_LABELS[value][language]
  const statusLabel = (value: TransactionStatus) => STATUS_LABELS[value][language]

  useEffect(() => () => {
    searchGeneration.current += 1
    activeRequest.current?.abort()
  }, [])

  function invalidatePendingSearch() {
    searchGeneration.current += 1
    activeRequest.current?.abort()
    activeRequest.current = null
    setLoading(false)
  }

  function updateSearchField(setter: (value: string) => void, value: string) {
    invalidatePendingSearch()
    setter(value)
  }

  async function search(offset = 0) {
    if (invalidSearchRange) return
    if (iban.trim() && !isValidIban(iban)) {
      setIbanHint(t('Kontrolní číslice IBANu nesedí — zkontrolujte zadání.', 'IBAN check digits don’t match — please verify the value.'))
      return
    }
    setIbanHint(null)
    const generation = ++searchGeneration.current
    activeRequest.current?.abort()
    const controller = new AbortController()
    activeRequest.current = controller
    const requestedQueryKey = queryKey
    const canRetainSnapshot = result !== null && resultQueryKey === requestedQueryKey
    setLoading(true); setFailure(null)
    if (!canRetainSnapshot) {
      setResult(null)
      setResultQueryKey(null)
    }
    try {
      const params = new URLSearchParams()
      if (accountId)     params.set('accountId', accountId)
      if (iban)          params.set('iban', normalizeIban(iban))
      if (bban)          params.set('bban', bban)
      if (referenceNumber) params.set('referenceNumber', referenceNumber)
      if (endToEndId)    params.set('endToEndId', endToEndId)
      if (counterparty)  params.set('counterparty', counterparty)
      if (status)        params.set('status', status)
      if (type)          params.set('type', type)
      if (dateFrom)      params.set('dateFrom', dateFrom)
      if (dateTo)        params.set('dateTo', dateTo)
      if (amountMin)     params.set('amountMin', amountMin)
      if (amountMax)     params.set('amountMax', amountMax)
      // One-row lookahead removes the false "Next" affordance when a page has exactly 50 rows.
      params.set('limit', String(REQUEST_SIZE))
      params.set('offset', String(offset))

      const res = await fetch(
        svcUrl('transaction-service', '/api/v1/transactions/search', Object.fromEntries(params)),
        { cache: 'no-store', signal: AbortSignal.any([controller.signal, AbortSignal.timeout(8_000)]) },
      )
      if (generation !== searchGeneration.current) return
      if (!res.ok) {
        // Degrade gracefully: a 404 here almost always means transaction-service
        // is not deployed in this environment (most of the fleet isn't in the
        // sandbox), not that the search itself failed. Distinguish the cases so
        // the operator sees a meaningful state instead of a raw "HTTP 404".
        const nextFailure = await classifyBffFailure(res)
        if (generation === searchGeneration.current) {
          if (res.status === 401 || res.status === 403) {
            setResult(null)
            setResultQueryKey(null)
          }
          setFailure(res.status === 401 || res.status === 403 ? 'unauthorized' : nextFailure)
        }
        return
      }
      const raw = await res.json() as unknown
      if (generation !== searchGeneration.current) return
      let nextResult: TransactionSearchResult
      try {
        nextResult = parseTransactionSearchResult(raw)
      } catch {
        setFailure('error')
        return
      }
      if (nextResult.limit !== REQUEST_SIZE || nextResult.offset !== offset) {
        setFailure('error')
        return
      }
      setResult({
        ...nextResult,
        data: nextResult.data.slice(0, PAGE_SIZE),
        count: Math.min(nextResult.count, PAGE_SIZE),
        limit: PAGE_SIZE,
        hasNextPage: nextResult.data.length > PAGE_SIZE,
      })
      setResultQueryKey(requestedQueryKey)
    } catch {
      // Network-level failure (BFF unreachable from the browser).
      if (generation === searchGeneration.current) setFailure('unreachable')
    } finally {
      if (activeRequest.current === controller) activeRequest.current = null
      if (generation === searchGeneration.current) setLoading(false)
    }
  }

  function clearFilters() {
    invalidatePendingSearch()
    setIban(''); setBban(''); setReferenceNumber(''); setEndToEndId('')
    setCounterparty(''); setStatus(''); setType(''); setDateFrom('')
    setDateTo(''); setAmountMin(''); setAmountMax('')
  }

  async function pickClient(party: PartyHit) {
    invalidatePendingSearch()
    setClient(party); setAccountId(''); setAccountLabel(''); setClientAccounts(null); setAccountsFailed(false)
    setAccountsLoading(true)
    try {
      const res = await fetch(svcUrl('account-service', `/api/v1/accounts?partyId=${encodeURIComponent(party.id)}&limit=${PAGE_SIZE}`), { cache: 'no-store', signal: AbortSignal.timeout(8000) })
      if (!res.ok) { setAccountsFailed(true); return }
      const body = await res.json() as unknown
      const rows = Array.isArray(body) ? body : (body as { data?: unknown })?.data
      setClientAccounts(Array.isArray(rows) ? (rows as ClientAccount[]).slice(0, PAGE_SIZE) : [])
    } catch {
      setAccountsFailed(true)
    } finally {
      setAccountsLoading(false)
    }
  }

  function pickAccount(a: ClientAccount) {
    updateSearchField(setAccountId, a.id)
    setAccountLabel(a.iban || a.accountNumber || '')
  }

  function clearSearchCriteria() {
    clearFilters()
    // A filtered result cannot describe the ledger after its criteria have been cleared.
    setResult(null)
    setResultQueryKey(null)
    setFailure(null)
    setAccountId(''); setAccountLabel(''); setClient(null); setClientAccounts(null); setAccountsFailed(false); setIbanHint(null)
  }

  return (
    <div>
      <PageHeader
        title={t('Transakční deník', 'Transaction Ledger')}
        subtitle={t('BIAN vyhledávání — klient, účet, IBAN, BBAN, reference, protistrana, částka, datum', 'BIAN-aligned search — client, account, IBAN, BBAN, reference, counterparty, amount, date range')}
        icon={<ArrowLeftRight size={18} aria-hidden="true" />}
        breadcrumb={<div className="breadcrumb"><span>OpenBank</span><span className="breadcrumb-sep">/</span><span className="breadcrumb-current">{t('Transakce', 'Transactions')}</span></div>}
      />

      <Can permission="system:view">
        <ContextualInsights dashboardUid="openbank-sla" panels={PAYMENT_INSIGHTS}
          title={bi('Zdraví plateb', 'Payment health')}
          description={bi('Úspěšnost, rychlost a SLA napříč platebními cestami.', 'Success, speed and SLA across payment rails.')} />
      </Can>

      <div className="card" style={{ marginBottom: '16px' }}>
        <div style={{ padding: '14px 16px 0' }}>
          <PartySearch
            selectedId={client?.id}
            busy={accountsLoading}
            onSelect={p => void pickClient(p)}
            placeholder={t('Jméno nebo obchodní název klienta', 'Client name or trading name')}
          />
          {accountsLoading && <div role="status" style={{ fontSize: '12px', color: 'var(--text-muted)' }}>{t('Načítám účty klienta…', 'Loading the client’s accounts…')}</div>}
          {accountsFailed && <DataUnavailable kind="unreachable" service="account-service" feature={t('Účty klienta', 'Client accounts')} lang={language} dense />}
          {clientAccounts && clientAccounts.length === 0 && <DataUnavailable kind="no_data" feature={t('Účty klienta', 'Client accounts')} lang={language} dense />}
          {clientAccounts && clientAccounts.length > 0 && (
            <div role="listbox" aria-label={t('Účty klienta', 'Client accounts')} style={{ marginTop: '8px' }}>
              {clientAccounts.map(a => (
                <button key={a.id} type="button" role="option" aria-selected={a.id === accountId} className={a.id === accountId ? 'btn btn-primary' : 'btn btn-secondary'} style={{ display: 'flex', width: '100%', justifyContent: 'space-between', marginBottom: '4px' }} onClick={() => pickAccount(a)}>
                  <span style={{ fontFamily: 'var(--font-mono)' }}>{a.iban || a.accountNumber || t('Účet', 'Account')}</span>
                  <span style={{ fontSize: '11px' }}>{[a.currency, a.status].filter(Boolean).join(' · ')}</span>
                </button>
              ))}
            </div>
          )}
          {accountId && (
            <div style={{ marginTop: '8px', fontSize: '12px' }}>
              {t('Vybraný účet', 'Selected account')}: <strong>{accountLabel || (client ? partyDisplayName(client) : '')}</strong>
              <button type="button" className="btn btn-secondary btn-sm" style={{ marginLeft: '8px' }} onClick={() => { updateSearchField(setAccountId, ''); setAccountLabel('') }}>{t('Zrušit výběr', 'Clear selection')}</button>
            </div>
          )}
        </div>
        {/* Primary search bar */}
        <div style={{ padding: '14px 16px', borderBottom: '1px solid var(--border)', background: 'var(--surface-2)', borderRadius: '8px 8px 0 0', display: 'flex', gap: '8px', alignItems: 'center', flexWrap: 'wrap' }}>
          <div style={{ position: 'relative', flex: 1, minWidth: '180px' }}>
            <label className="sr-only" htmlFor="transaction-iban">{t('Filtrovat podle IBAN', 'Filter by IBAN')}</label>
            <input id="transaction-iban" className="input" style={{ width: '100%' }}
              placeholder={t('IBAN (CZ65 0800 …)', 'IBAN (CZ65 0800 …)')}
              value={iban} onChange={e => updateSearchField(setIban, e.target.value)}
              onKeyDown={e => e.key === 'Enter' && search()} />
          </div>
          <div style={{ position: 'relative', flex: 1, minWidth: '160px' }}>
            <label className="sr-only" htmlFor="transaction-bban">{t('Filtrovat podle BBAN', 'Filter by BBAN')}</label>
            <input id="transaction-bban" className="input" style={{ width: '100%' }}
              placeholder={t('BBAN (123456-1234567890/0800)', 'BBAN (123456-1234567890/0800)')}
              value={bban} onChange={e => updateSearchField(setBban, e.target.value)}
              onKeyDown={e => e.key === 'Enter' && search()} />
          </div>
          <button type="button" className="btn btn-secondary" onClick={() => setShowFilters(f => !f)} aria-expanded={showFilters} aria-controls="transaction-search-filters">
            <Filter size={13} />
            {hasFilters ? <span style={{ color: 'var(--accent)' }}>{t('Filtry', 'Filters')} ({[iban,bban,referenceNumber,endToEndId,counterparty,status,type,dateFrom,dateTo,amountMin,amountMax].filter(Boolean).length})</span> : t('Filtry', 'Filters')}
          </button>
          <button type="button" className="btn btn-primary" onClick={() => search()} disabled={loading || invalidSearchRange} aria-busy={loading} aria-label={loading ? t('Vyhledávání transakcí', 'Searching transactions') : t('Vyhledat transakce', 'Search transactions')}>
            {loading ? <RefreshCw size={13} aria-hidden="true" className="animate-spin" /> : <Search size={13} aria-hidden="true" />}
            {loading ? t('Hledám…', 'Searching…') : t('Hledat', 'Search')}
          </button>
        </div>

        {ibanHint && <div role="alert" style={{ padding: '8px 16px', fontSize: '12px', color: 'var(--danger-text)' }}>{ibanHint}</div>}
        {invalidDateRange && <div id="transaction-date-range-error" role="alert" style={{ padding: '10px 16px', color: 'var(--danger-text)', background: 'var(--danger-bg)', borderBottom: '1px solid var(--danger-border)', fontSize: '12px' }}>
          {t('Datum od musí být nejpozději datem do.', 'The start date must be on or before the end date.')}
        </div>}
        {invalidAmountRange && <div id="transaction-amount-range-error" role="alert" style={{ padding: '10px 16px', color: 'var(--danger-text)', background: 'var(--danger-bg)', borderBottom: '1px solid var(--danger-border)', fontSize: '12px' }}>
          {t('Částka od nesmí být vyšší než částka do.', 'The minimum amount cannot exceed the maximum amount.')}
        </div>}

        {/* Extended filters */}
        {showFilters && (
          <div id="transaction-search-filters" style={{ padding: '16px', borderBottom: '1px solid var(--border)', background: 'var(--surface-2)' }}>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(200px, 1fr))', gap: '10px' }}>
              <div>
                <label htmlFor="transaction-reference" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Referenční číslo', 'Reference number')}</label>
                <input id="transaction-reference" className="input" style={{ width: '100%' }} placeholder={t('TXN202506…', 'TXN202506…')} value={referenceNumber} onChange={e => updateSearchField(setReferenceNumber, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-e2e-id" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('End-to-End ID', 'End-to-End ID')}</label>
                <input id="transaction-e2e-id" className="input" style={{ width: '100%' }} placeholder={t('E2E-ID…', 'E2E-ID…')} value={endToEndId} onChange={e => updateSearchField(setEndToEndId, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-counterparty" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Protistrana (název)', 'Counterparty (name)')}</label>
                <input id="transaction-counterparty" className="input" style={{ width: '100%' }} placeholder={t('Jan Novák…', 'Jane Smith…')} value={counterparty} onChange={e => updateSearchField(setCounterparty, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-status" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Status', 'Status')}</label>
                <select id="transaction-status" className="input" style={{ width: '100%' }} value={status} onChange={e => updateSearchField(setStatus, e.target.value)}>
                  <option value="">{t('Vše', 'All')}</option>
                  {TRANSACTION_STATUSES.map(s => <option key={s} value={s}>{statusLabel(s)} ({s})</option>)}
                </select>
              </div>
              <div>
                <label htmlFor="transaction-type" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Typ transakce', 'Transaction type')}</label>
                <select id="transaction-type" className="input" style={{ width: '100%' }} value={type} onChange={e => updateSearchField(setType, e.target.value)}>
                  <option value="">{t('Vše', 'All')}</option>
                  {TRANSACTION_TYPES.map(ty => <option key={ty} value={ty}>{typeLabel(ty)} ({ty})</option>)}
                </select>
              </div>
              <div>
                <label htmlFor="transaction-date-from" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Datum od', 'Date from')}</label>
                <input id="transaction-date-from" className="input" type="date" style={{ width: '100%' }} aria-invalid={invalidDateRange} aria-describedby={invalidDateRange ? 'transaction-date-range-error' : undefined} value={dateFrom} onChange={e => updateSearchField(setDateFrom, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-date-to" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Datum do', 'Date to')}</label>
                <input id="transaction-date-to" className="input" type="date" style={{ width: '100%' }} aria-invalid={invalidDateRange} aria-describedby={invalidDateRange ? 'transaction-date-range-error' : undefined} value={dateTo} onChange={e => updateSearchField(setDateTo, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-amount-min" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Částka od (CZK)', 'Amount from (CZK)')}</label>
                <input id="transaction-amount-min" className="input" type="number" style={{ width: '100%' }} aria-invalid={invalidAmountRange} aria-describedby={invalidAmountRange ? 'transaction-amount-range-error' : undefined} placeholder="0.00" value={amountMin} onChange={e => updateSearchField(setAmountMin, e.target.value)} />
              </div>
              <div>
                <label htmlFor="transaction-amount-max" style={{ fontSize: '11px', color: 'var(--text-tertiary)', display: 'block', marginBottom: '4px' }}>{t('Částka do (CZK)', 'Amount to (CZK)')}</label>
                <input id="transaction-amount-max" className="input" type="number" style={{ width: '100%' }} aria-invalid={invalidAmountRange} aria-describedby={invalidAmountRange ? 'transaction-amount-range-error' : undefined} placeholder="999999.00" value={amountMax} onChange={e => updateSearchField(setAmountMax, e.target.value)} />
              </div>
            </div>
            {hasFilters && (
              <button type="button" className="btn btn-secondary" style={{ marginTop: '10px' }} onClick={clearFilters} aria-label={t('Vymazat filtry transakcí', 'Clear transaction filters')}>
                <X size={12} /> {t('Vymazat filtry', 'Clear filters')}
              </button>
            )}
          </div>
        )}

        {failure && <DataUnavailable kind={failure} service="Transaction-service" feature={t('Vyhledávání transakcí', 'Transaction search')} lang={language} dense={result !== null} />}

        {/* Results */}
        {result && (
          <div>
            <div aria-live="polite" style={{ padding: '10px 16px', borderBottom: '1px solid var(--border)', fontSize: '12px', color: 'var(--text-tertiary)', display: 'flex', justifyContent: 'space-between', gap: '12px', flexWrap: 'wrap' }}>
              <span>
                {result.data.length === 0
                  ? t('Na této stránce nejsou žádné transakce', 'No transactions on this page')
                  : t(
                    `Transakce ${result.offset + 1}–${result.offset + result.data.length}`,
                    `Transactions ${result.offset + 1}–${result.offset + result.data.length}`,
                  )}
              </span>
              <span>{t(`Stránka ${Math.floor(result.offset / PAGE_SIZE) + 1}`, `Page ${Math.floor(result.offset / PAGE_SIZE) + 1}`)}</span>
            </div>
            <div className="table-scroll-region" role="region" aria-label={t('Posuvná tabulka výsledků transakcí', 'Scrollable transaction results table')} tabIndex={0}>
              <table className="table" style={{ minWidth: 820 }}>
                <thead>
                  <tr>
                    <th>{t('Reference', 'Reference')}</th>
                    <th>{t('Typ', 'Type')}</th>
                    <th>{t('Částka', 'Amount')}</th>
                    <th>{t('Status', 'Status')}</th>
                    <th>{t('Zdrojový účet', 'Source account')}</th>
                    <th>{t('Cílový účet', 'Target account')}</th>
                    <th>{t('Popis', 'Description')}</th>
                    <th>{t('Datum', 'Date')}</th>
                  </tr>
                </thead>
                <tbody>
                  {result.data.length === 0 ? (
                    <tr><td colSpan={8} style={{ padding: '16px' }}>
                      <EmptyState
                        icon={<SearchX size={22} />}
                        title={hasSearchCriteria
                          ? t('Žádná transakce neodpovídá zadaným kritériím', 'No transactions match your search criteria')
                          : t('V deníku zatím nejsou žádné transakce', 'No transactions have been recorded yet')}
                        description={hasSearchCriteria
                          ? t('Rozšiřte hledání nebo vymažte kritéria. Prázdný výsledek znamená úspěšně dokončené hledání, ne nedostupnost služby.', 'Broaden the search or clear its criteria. An empty result means the search completed successfully, not that the service is unavailable.')
                          : t('Vyhledávání proběhlo správně, ale transakční služba nevrátila žádný záznam.', 'The search completed successfully, but the transaction service returned no records.')}
                        action={hasSearchCriteria ? (
                          <button type="button" className="btn btn-secondary" onClick={clearSearchCriteria}>
                            <X size={13} aria-hidden="true" /> {t('Vymazat kritéria', 'Clear search criteria')}
                          </button>
                        ) : undefined}
                      />
                    </td></tr>
                  ) : result.data.map(tx => (
                    <tr key={tx.id}>
                      <td style={{ fontFamily: 'JetBrains Mono, monospace', fontSize: '11px' }}>{tx.referenceNumber}</td>
                      <td><StatusBadge status={tx.type} tone="neutral" label={typeLabel(tx.type)} /></td>
                      <td style={{ fontWeight: 600, fontVariantNumeric: 'tabular-nums' }}>
                        {tx.amount.toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB', { minimumFractionDigits: 2 })} {tx.currencyCode}
                      </td>
                      <td><StatusBadge status={tx.status} label={statusLabel(tx.status)} /></td>
                      <td style={{ fontFamily: 'JetBrains Mono, monospace', fontSize: '10px', color: 'var(--text-tertiary)' }}>{tx.sourceAccountId ? `${tx.sourceAccountId.slice(0, 8)}…` : '—'}</td>
                      <td style={{ fontFamily: 'JetBrains Mono, monospace', fontSize: '10px', color: 'var(--text-tertiary)' }}>{tx.targetAccountId ? `${tx.targetAccountId.slice(0, 8)}…` : '—'}</td>
                      <td style={{ maxWidth: '200px', overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontSize: '12px' }}>{tx.description || '—'}</td>
                      <td style={{ fontSize: '11px', color: 'var(--text-tertiary)' }}>{tx.bookingDate}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <nav aria-label={t('Stránkování transakcí', 'Transaction pagination')} style={{ padding: '12px 16px', borderTop: '1px solid var(--border)', display: 'flex', justifyContent: 'flex-end', gap: '8px' }}>
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                aria-label={t('Předchozí stránka transakcí', 'Previous transaction page')}
                disabled={loading || queryChanged || result.offset === 0}
                onClick={() => search(Math.max(0, result.offset - PAGE_SIZE))}
              >
                {t('Předchozí', 'Previous')}
              </button>
              <button
                type="button"
                className="btn btn-secondary btn-sm"
                aria-label={t('Další stránka transakcí', 'Next transaction page')}
                disabled={loading || queryChanged || !result.hasNextPage}
                onClick={() => search(result.offset + PAGE_SIZE)}
              >
                {t('Další', 'Next')}
              </button>
            </nav>
          </div>
        )}

        {!result && !loading && !failure && (
          <EmptyState
            className="transaction-search-empty"
            icon={<Search size={22} />}
            title={t('Najděte transakci podle údajů, které máte po ruce', 'Find a transaction using the details you have')}
            description={t('Začněte vyhledáním klienta a výběrem účtu, nebo zadejte IBAN či BBAN. Rozšířené filtry podporují také referenci, protistranu, období, částku a stav.', 'Start by finding a client and picking an account, or type an IBAN or BBAN. Advanced filters also support reference, counterparty, date range, amount and status.')}
          />
        )}
      </div>
    </div>
  )
}
