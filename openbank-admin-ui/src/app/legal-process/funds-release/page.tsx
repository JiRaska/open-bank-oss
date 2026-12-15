// SPDX-License-Identifier: Apache-2.0

'use client'

// Release of a permitted legal debit that never booked (balance-service void-requests /
// void-approvals). A supervisor requests, a different approver approves; balance-service refuses
// the same operator (SAME_OPERATOR) and anything the ledger has booked or still holds open.

import { useState } from 'react'
import { Unlock } from 'lucide-react'
import { z } from 'zod'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useAuth } from '@/lib/auth/useAuth'
import { DataUnavailable } from '@/components/feedback/DataUnavailable'
import { PageHeader } from '@/components/ui'
import { postJson, refusalText } from '@/lib/legal/ui'

export default function FundsReleasePage() {
  const { t, language } = useLanguage()
  const auth = useAuth()
  const canRequest = auth.hasPermission('legal:funds-request')
  const canApprove = auth.hasPermission('legal:approve')
  const [transactionId, setTransactionId] = useState('')
  const [feedback, setFeedback] = useState<{ message: string; success: boolean } | null>(null)
  const [busy, setBusy] = useState(false)
  const valid = z.uuid().safeParse(transactionId.trim()).success

  async function act(op: 'void-requests' | 'void-approvals') {
    if (!valid || busy) return
    setBusy(true)
    setFeedback(null)
    try {
      const res = await postJson(`/api/legal-funds/disbursements/${transactionId.trim()}/${op}`)
      const relay = await res.json().catch(() => ({})) as { outcome?: string }
      if (res.ok && relay.outcome === 'VOIDED') {
        setFeedback({ success: true, message: t('Prostředky uvolněny.', 'Funds released.') })
      } else if (res.ok && relay.outcome === 'REQUESTED') {
        setFeedback({ success: true, message: t('Žádost o uvolnění zaznamenána. Schválit ji musí jiná osoba.', 'Release requested. A different person must approve it.') })
      } else {
        setFeedback({ success: false, message: refusalText(t, relay.outcome) })
      }
    } catch {
      setFeedback({ success: false, message: refusalText(t) })
    } finally {
      setBusy(false)
    }
  }

  return <>
    <PageHeader title={t('Uvolnění právně blokovaných prostředků', 'Legal funds release')}
      subtitle={t('Zadejte transakci, u které chcete požádat o uvolnění nebo schválit existující žádost.', 'Enter a transaction to request release or approve an existing request.')}
      icon={<Unlock aria-hidden="true" size={23} />} />
    {(canRequest || canApprove) ? <section className="card grid gap-5 p-5 sm:p-6" aria-labelledby="funds-release-controls">
      <div className="max-w-2xl">
        <h2 id="funds-release-controls" className="mb-1 text-base font-semibold">{t('Uvolnění transakce', 'Transaction release')}</h2>
        <p className="text-sm tone-text-neutral">{t('Uvolnit lze povolený odpis, který nebyl zaúčtován a jehož okno vypršelo. Žádost a schválení musí provést dvě různé osoby.',
          'A permitted debit is eligible for release after its window ends if it has never booked. Two different people must request and approve its release.')}</p>
      </div>
      {feedback && <p className="rounded-lg border border-[var(--border)] p-3 text-sm" role={feedback.success ? 'status' : 'alert'}>{feedback.message}</p>}
      <div className="grid max-w-lg gap-2">
        <label htmlFor="funds-tx" className="font-medium">{t('UUID transakce', 'Transaction UUID')}</label>
        <input id="funds-tx" value={transactionId} onChange={event => {
          setTransactionId(event.target.value)
          setFeedback(null)
        }} disabled={busy} spellCheck={false} autoComplete="off" maxLength={36}
          aria-invalid={!!transactionId.trim() && !valid}
          aria-describedby={transactionId.trim() && !valid ? 'funds-tx-error' : undefined} />
        {transactionId.trim() && !valid && <p id="funds-tx-error" className="text-sm tone-text-danger">{t('Zadejte platné UUID transakce.', 'Enter a valid transaction UUID.')}</p>}
      </div>
      <div className="flex flex-wrap gap-2">
        {canRequest && <button className="btn btn-secondary" disabled={busy || !valid} onClick={() => void act('void-requests')}>{t('Požádat o uvolnění', 'Request release')}</button>}
        {canApprove && <button className="btn btn-primary" disabled={busy || !valid} onClick={() => void act('void-approvals')}>{t('Schválit uvolnění', 'Approve release')}</button>}
      </div>
    </section> : <section className="card"><DataUnavailable kind="unauthorized" lang={language} dense
      title={t('Chybí oprávnění k uvolnění prostředků', 'Funds release permission required')}
      detail={t('Uvolnění prostředků vyžaduje roli vedoucího nebo schvalovatele.', 'Releasing funds needs the supervisor or approver role.')} /></section>}
  </>
}
