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
import { PageHeader } from '@/components/ui'
import { postJson, refusalText } from '@/lib/legal/ui'

export default function FundsReleasePage() {
  const { t } = useLanguage()
  const auth = useAuth()
  const canRequest = auth.hasPermission('legal:funds-request')
  const canApprove = auth.hasPermission('legal:approve')
  const [transactionId, setTransactionId] = useState('')
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const valid = z.uuid().safeParse(transactionId.trim()).success

  async function act(op: 'void-requests' | 'void-approvals') {
    if (!valid) { setMessage(t('Zadejte platné UUID transakce.', 'Enter a valid transaction UUID.')); return }
    setBusy(true)
    setMessage('')
    try {
      const res = await postJson(`/api/legal-funds/disbursements/${transactionId.trim()}/${op}`)
      const relay = await res.json().catch(() => ({})) as { outcome?: string }
      if (res.ok) setMessage(relay.outcome === 'VOIDED' ? t('Prostředky uvolněny.', 'Funds released.') : t('Žádost o uvolnění zaznamenána; schválit ji musí jiná osoba.', 'Release requested; a different person must approve it.'))
      else setMessage(refusalText(t, relay.outcome))
    } catch {
      setMessage(refusalText(t))
    } finally {
      setBusy(false)
    }
  }

  return <>
    <PageHeader title={t('Uvolnění právně blokovaných prostředků', 'Legal funds release')} icon={<Unlock aria-hidden="true" size={23} />} />
    <section className="card p-4 grid gap-2">
      <p>{t('Uvolnit lze jen povolený odpis, který nebyl zaúčtován a jehož okno vypršelo. Žádost a schválení musí provést dvě různé osoby.',
        'Only a permitted debit that never booked and whose window has ended can be released. Request and approval need two different people.')}</p>
      {message && <p role="status">{message}</p>}
      {(canRequest || canApprove) ? <>
        <label htmlFor="funds-tx">{t('UUID transakce', 'Transaction UUID')}</label>
        <input id="funds-tx" value={transactionId} onChange={e => setTransactionId(e.target.value)} />
        <div className="flex flex-wrap gap-2">
          {canRequest && <button className="btn btn-secondary" disabled={busy || !valid} onClick={() => void act('void-requests')}>{t('Požádat o uvolnění', 'Request release')}</button>}
          {canApprove && <button className="btn btn-primary" disabled={busy || !valid} onClick={() => void act('void-approvals')}>{t('Schválit uvolnění', 'Approve release')}</button>}
        </div>
        {canApprove && <p role="note">{t('Žádost, kterou jste podali sami, schválit nemůžete.', 'You cannot approve a release you requested yourself.')}</p>}
      </> : <p>{t('Uvolnění prostředků vyžaduje roli vedoucího nebo schvalovatele.', 'Releasing funds needs the supervisor or approver role.')}</p>}
    </section>
  </>
}
