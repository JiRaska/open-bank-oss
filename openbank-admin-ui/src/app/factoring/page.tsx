// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// Factoring workbench: what needs a person, where every invoice is, then the lists to work with.
import { Suspense, useCallback, useEffect, useRef, useState } from 'react'
import Link from 'next/link'
import { useRouter, useSearchParams } from 'next/navigation'
import { HandCoins, Plus, RefreshCw } from 'lucide-react'
import { AuthGuard } from '@/components/auth/AuthGuard'
import { factoringUrl } from '@/components/factoring/api'
import { agingSchema, overviewSchema, type Aging, type Overview } from '@/components/factoring/contracts'
import css from '@/components/factoring/factoring.module.css'
import { invoiceScope, scopedQuery } from '@/components/factoring/invoiceScope'
import { InvoiceList } from '@/components/factoring/InvoiceList'
import { Limits } from '@/components/factoring/Limits'
import { isView, type View } from '@/components/factoring/model'
import { NewInvoice } from '@/components/factoring/NewInvoice'
import { Payments } from '@/components/factoring/Payments'
import { AgingBars, Attention, InvoiceFlow } from '@/components/factoring/PortfolioOverview'
import { FactoringUnavailable, useFactoringFormat } from '@/components/factoring/shared'
import type { UnavailableKind } from '@/components/feedback/DataUnavailable'
import { EmptyState, LoadingState, PageHeader, ShortId, Tabs } from '@/components/ui'
import { useAuth } from '@/lib/auth/useAuth'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { getJson } from '@/lib/services/resourceClient'

type Tab = 'invoices' | 'payments' | 'limits'
const TABS: readonly Tab[] = ['invoices', 'payments', 'limits']

export default function FactoringPage() {
  return (
    <AuthGuard permission="factoring:view">
      <Suspense fallback={null}><Workbench /></Suspense>
    </AuthGuard>
  )
}

function Workbench() {
  const { t } = useLanguage()
  const params = useSearchParams()
  const router = useRouter()
  const scope = invoiceScope(params)
  if (!scope) return <Portfolio />

  const remove = (
    <Link href="/factoring" prefetch={false} className="btn btn-secondary btn-sm">
      {t('Zobrazit celé portfolio', 'Show entire portfolio')}
    </Link>
  )
  if (scope === 'invalid') {
    return (
      <EmptyState title={t('Neplatný výběr faktur', 'Invalid invoice selection')}
        description={t('Otevřete faktury znovu z detailu firmy.', 'Reopen the invoices from the company detail.')} action={remove} />
    )
  }

  const requested = params.get('view')
  const view = isView(requested) ? requested : 'all'
  const search = params.get('search') ?? ''
  const go = (nextView: View, text: string) => {
    router.replace(`/factoring${scopedQuery(scope, nextView, text)}`, { scroll: false })
  }
  return (
    <div className={css.stack}>
      <PageHeader
        title={'facilityId' in scope ? t('Vystavené faktury', 'Sales invoices') : t('Přijaté faktury', 'Purchase invoices')}
        icon={<HandCoins size={20} aria-hidden="true" />}
        subtitle={'facilityId' in scope
          ? <>{t('Rámec dodavatele', 'Supplier facility')} <ShortId value={scope.facilityId} copyLabel={t('Kopírovat ID rámce', 'Copy facility ID')} /></>
          : t(`IČO odběratele: ${scope.debtorIco}`, `Buyer ICO: ${scope.debtorIco}`)}
        actions={remove}
      />
      <InvoiceList key={scopedQuery(scope, view, search)} scope={scope} view={view} search={search}
        onView={next => go(next, search)} onSearch={text => go(view, text)} onClear={() => go('all', '')} canOperate={false} />
    </div>
  )
}

function Portfolio() {
  const { t } = useLanguage()
  const { day } = useFactoringFormat()
  const canOperate = useAuth().hasPermission('factoring:operate')
  const router = useRouter()
  const params = useSearchParams()
  // The address keeps the filter, so Back from an invoice returns to the same list.
  const requestedView = params.get('view')
  const view: View = isView(requestedView) ? requestedView : 'all'
  const tab = TABS.find(item => item === params.get('tab')) ?? 'invoices'
  const search = params.get('search') ?? ''

  const [overview, setOverview] = useState<Overview | null>(null)
  const [aging, setAging] = useState<Aging | 'failed' | null>(null)
  const [unavailable, setUnavailable] = useState<UnavailableKind | null>(null)
  const [creating, setCreating] = useState(false)
  const [version, setVersion] = useState(0)

  const load = useCallback(async () => {
    const [totals, buckets] = await Promise.all([
      getJson(factoringUrl('/overview'), overviewSchema), getJson(factoringUrl('/reports/aging'), agingSchema),
    ])
    if (!totals.ok) { setUnavailable(totals.kind); return }
    setUnavailable(null)
    setOverview(totals.data)
    setAging(buckets.ok ? buckets.data : 'failed')
  }, [])
  useEffect(() => { void load() }, [load])

  const go = (next: { tab?: Tab; view?: View; search?: string }) => {
    const target = { tab, view, search, ...next }
    const query = new URLSearchParams()
    if (target.tab !== 'invoices') query.set('tab', target.tab)
    if (target.view !== 'all') query.set('view', target.view)
    if (target.search) query.set('search', target.search)
    router.replace(query.size ? `/factoring?${query}` : '/factoring', { scroll: false })
  }
  // The lists sit below the fold, so a click on a number has to bring its invoices into sight.
  const lists = useRef<HTMLDivElement>(null)
  const reveal = () => lists.current?.scrollIntoView?.({ block: 'start' })
  const showView = (next: View) => { go({ tab: 'invoices', view: next, search: '' }); reveal() }

  return (
    <div className={css.stack}>
      <PageHeader
        title={t('Faktoring', 'Factoring')} icon={<HandCoins size={20} aria-hidden="true" />}
        subtitle={overview ? t(`Banka dá dodavateli zálohu na fakturu a peníze pak vybere od odběratele. Stav ke dni ${day(overview.businessDate)}.`, `The bank advances money on a supplier's invoice and then collects it from the buyer. As of ${day(overview.businessDate)}.`) : t('Banka dá dodavateli zálohu na fakturu a peníze pak vybere od odběratele.', 'The bank advances money on a supplier\'s invoice and then collects it from the buyer.')}
        actions={overview && (
          <div className={css.actions} style={{ flexWrap: 'nowrap' }}>
            <button type="button" className="btn btn-secondary btn-sm" onClick={() => { void load(); setVersion(previous => previous + 1) }}><RefreshCw size={14} aria-hidden="true" /> {t('Obnovit', 'Refresh')}</button>
            {canOperate && <button type="button" className="btn btn-primary btn-sm" onClick={() => setCreating(true)}><Plus size={14} aria-hidden="true" /> {t('Nová faktura', 'New invoice')}</button>}
          </div>
        )}
      />
      {unavailable ? (
        <div className="card"><FactoringUnavailable kind={unavailable} feature={t('faktoring', 'factoring')} onRetry={() => void load()} /></div>
      ) : !overview ? <LoadingState label={t('Načítám přehled faktoringu', 'Loading the factoring overview')} /> : (
        <>
          <p role="note" className={css.help}>{t('Zkušební provoz s ukázkovými daty: faktoring účtuje do hlavní knihy, ale neposílá skutečné peníze.', 'Trial with sample data: factoring books to the ledger but sends no real money.')}</p>
          <Attention overview={overview} view={tab === 'invoices' ? view : null} onView={showView} onPayments={() => { go({ tab: 'payments' }); reveal() }} />
          <InvoiceFlow overview={overview} view={tab === 'invoices' ? view : null} onView={showView} />
          <div ref={lists} className={css.lists}>
          <Tabs
            label={t('Seznamy faktoringu', 'Factoring lists')} idPrefix="factoring" value={tab} onChange={next => go({ tab: next })}
            items={[{ id: 'invoices', label: t('Faktury', 'Invoices') }, { id: 'payments', label: t('Platby', 'Payments') }, { id: 'limits', label: t('Limity', 'Limits') }]}
          />
          <div role="tabpanel" id={`factoring-panel-${tab}`} aria-labelledby={`factoring-tab-${tab}`} key={version}>
            {tab === 'invoices' && <InvoiceList key={search} view={view} search={search} businessDate={overview.businessDate} onView={next => go({ view: next })} onSearch={text => go({ search: text })} onClear={() => go({ view: 'all', search: '' })} canOperate={canOperate} />}
            {tab === 'payments' && <Payments canOperate={canOperate} onChanged={() => void load()} />}
            {tab === 'limits' && <Limits />}
          </div>
          </div>
          {aging === 'failed'
            ? <p role="status" className={`card ${css.panel} ${css.help}`}>{t('Rozpis podle splatnosti se nepodařilo načíst. Zkuste Obnovit nahoře.', 'The split by due date could not be loaded. Try Refresh above.')}</p>
            : aging && <AgingBars aging={aging} />}
        </>
      )}
      {creating && <NewInvoice onClose={() => setCreating(false)} onCreated={id => router.push(`/factoring/invoices/${encodeURIComponent(id)}`)} />}
    </div>
  )
}
