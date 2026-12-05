// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Market passport grant forms (#16327 U4): PROPOSE and REVOKE only. There is deliberately no approve
// control anywhere — approval in the console waits for step-up (ADR-0399) and the grant lifecycle (#17931).

'use client'

import { useState } from 'react'
import Link from 'next/link'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import {
  asGrantFailure, EU_HOSTS, grantFailureText, MAX_REASON, MODES, validateProposal, validateRevoke,
  type GrantProposalInput, type ProposalErrorCode, type ProposalField, type RevokeErrorCode,
} from '@/lib/markets/grants'

type T = (cs: string, en: string) => string
type Notice = { tone: 'success' | 'danger'; text: string }

const fieldStyle = { display: 'flex', flexDirection: 'column' as const, gap: 4, fontSize: 12 }
const hintStyle = { fontSize: 11, color: 'var(--text-muted, #6b7280)' }
const errStyle = { fontSize: 11, color: 'var(--danger, #b42318)' }

export function ApprovalNote() {
  const { t } = useLanguage()
  return (
    <div className="card" role="note" style={{ marginBottom: 16, fontSize: 12 }}>
      {t(
        'Schválení a aktivace grantu v konzoli zatím nejsou: čekají na step-up ověření (ADR-0399, PR #17953) a životní cyklus grantu (#17931). Návrh schvaluje JINÁ osoba přes API katalogu.',
        'Approving and activating a grant is not in the console yet: it waits for step-up authentication (ADR-0399, PR #17953) and the grant lifecycle (#17931). A DIFFERENT person approves a proposal through the catalogue API.',
      )}{' '}
      <Link href="/docs/markets">{t('Průvodce trhy a distribucí', 'Markets and distribution guide')}</Link>
    </div>
  )
}

function proposalErrorText(code: ProposalErrorCode, t: T): string {
  switch (code) {
    case 'required': return t('Povinné pole.', 'Required.')
    case 'uuid': return t('Musí být UUID.', 'Must be a UUID.')
    case 'host': return t('Hostitelská země musí být jiný stát EU než domovský.', 'The host must be an EU state other than the home state.')
    case 'mode': return t('Režim musí být FOS nebo BRANCH.', 'Mode must be FOS or BRANCH.')
    case 'too_long': return t('Nejvýše 240 znaků.', 'At most 240 characters.')
    case 'digest': return t('Přesně 64 malých hexadecimálních znaků (SHA-256).', 'Exactly 64 lowercase hex characters (SHA-256).')
    case 'datetime': return t('Neplatné datum a čas.', 'Invalid date and time.')
    case 'interval': return t('Konec platnosti musí být po začátku.', 'Effective until must be after effective from.')
  }
}

const EMPTY: GrantProposalInput = {
  bankId: '', establishmentId: '', hostCountry: '', mode: 'FOS', offeringId: '', channel: '',
  customerSegment: '', packSetDigest: '', evidenceRef: '', effectiveFrom: '', effectiveUntil: '',
}

export function ProposeGrantForm() {
  const { t } = useLanguage()
  const [values, setValues] = useState<GrantProposalInput>(EMPTY)
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const [created, setCreated] = useState<string | null>(null)
  const errors = validateProposal(values)
  const valid = Object.keys(errors).length === 0

  const set = (k: ProposalField) => (e: { target: { value: string } }) => setValues(v => ({ ...v, [k]: e.target.value }))

  const fields: { key: ProposalField; label: string; help: string; type?: string; placeholder?: string }[] = [
    { key: 'bankId', label: t('ID banky', 'Bank ID'), help: t('UUID licencované banky, která služby poskytuje.', 'UUID of the licensed bank providing the service.'), placeholder: 'UUID' },
    { key: 'establishmentId', label: t('ID provozovny', 'Establishment ID'), help: t('UUID provozovny banky (domovské sídlo pro FOS, pobočka pro BRANCH).', 'UUID of the bank establishment (head office for FOS, the branch for BRANCH).'), placeholder: 'UUID' },
    { key: 'offeringId', label: t('ID nabídky', 'Offering ID'), help: t('UUID nabídky produktu, pro kterou grant platí.', 'UUID of the product offering the grant covers.'), placeholder: 'UUID' },
    { key: 'channel', label: t('Kanál', 'Channel'), help: t('Distribuční kanál, kterým lze obchod uzavřít (max. 240 znaků).', 'Distribution channel the business may be concluded through (max 240 chars).') },
    { key: 'customerSegment', label: t('Segment klientů', 'Customer segment'), help: t('Segment klientů, pro který grant platí (max. 240 znaků).', 'Customer segment the grant applies to (max 240 chars).') },
    { key: 'packSetDigest', label: t('Digest sady packů', 'Pack-set digest'), help: t('SHA-256 (64 hex znaků) podepsané sady produktových a právních packů, které grant váže. Grant platí jen pro přesně tuto sadu; jiná verze packů jej nepoužije.', 'SHA-256 (64 hex chars) of the signed set of product and legal packs the grant binds. The grant applies to exactly this set; a different pack version will not use it.'), placeholder: '0123…abcd' },
    { key: 'evidenceRef', label: t('Odkaz na doklad', 'Evidence reference'), help: t('Odkaz na doklad o oprávnění (např. notifikace pasportu regulátorovi) — číslo spisu nebo identifikátor dokumentu, ne samotný dokument.', 'Reference to the evidence of authority (e.g. the passport notification to the regulator) — a file number or document identifier, not the document itself.') },
    { key: 'effectiveFrom', label: t('Platnost od', 'Effective from'), help: t('Od kdy může grant připouštět nové obchody (po schválení).', 'From when the grant may admit new business (once approved).'), type: 'datetime-local' },
    { key: 'effectiveUntil', label: t('Platnost do', 'Effective until'), help: t('Musí být po začátku platnosti.', 'Must be after effective from.'), type: 'datetime-local' },
  ]

  const submit = async () => {
    setTouched(true)
    if (!valid) return
    setBusy(true)
    setNotice(null)
    try {
      const res = await fetch('/api/markets/grants/propose', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(values),
      })
      const body = await res.json().catch(() => ({})) as { grantId?: string; error?: unknown }
      if (res.ok && typeof body.grantId === 'string') {
        setCreated(body.grantId)
        setNotice({ tone: 'success', text: t('Návrh grantu zaznamenán. Dokud jej neschválí JINÁ osoba přes API katalogu, nic nepřipouští.', 'Grant proposal recorded. It admits nothing until a DIFFERENT person approves it through the catalogue API.') })
      } else {
        setNotice({ tone: 'danger', text: grantFailureText(asGrantFailure(body.error), t) })
      }
    } catch {
      setNotice({ tone: 'danger', text: grantFailureText('unreachable', t) })
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="card" onSubmit={e => { e.preventDefault(); void submit() }} noValidate aria-label={t('Návrh grantu trhu', 'Market grant proposal')}>
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: 12 }}>
        <label style={fieldStyle}>
          {t('Hostitelská země', 'Host country')}
          <select className="input" value={values.hostCountry} onChange={set('hostCountry')} disabled={created !== null} aria-label={t('Hostitelská země', 'Host country')}>
            <option value="">{t('— vyberte —', '— select —')}</option>
            {EU_HOSTS.map(c => <option key={c} value={c}>{c}</option>)}
          </select>
          <span style={hintStyle}>{t('Stát EU, kam banka službu pasportuje. Domovský stát (CZ) zde není — tam pasport netřeba.', 'The EU state the bank passports into. The home state (CZ) is not offered — no passport is needed there.')}</span>
          {touched && errors.hostCountry && <span style={errStyle} role="alert">{proposalErrorText(errors.hostCountry, t)}</span>}
        </label>
        <label style={fieldStyle}>
          {t('Režim', 'Mode')}
          <select className="input" value={values.mode} onChange={set('mode')} disabled={created !== null} aria-label={t('Režim', 'Mode')}>
            {MODES.map(m => <option key={m} value={m}>{m}</option>)}
          </select>
          <span style={hintStyle}>{t('FOS = volné poskytování služeb bez provozovny; BRANCH = pobočka banky v hostitelské zemi.', 'FOS = freedom to provide services without an establishment; BRANCH = a branch of the bank in the host state.')}</span>
          {touched && errors.mode && <span style={errStyle} role="alert">{proposalErrorText(errors.mode, t)}</span>}
        </label>
        {fields.map(f => (
          <label key={f.key} style={fieldStyle}>
            {f.label}
            <input
              className="input" type={f.type ?? 'text'} value={values[f.key]} onChange={set(f.key)}
              placeholder={f.placeholder} aria-label={f.label} aria-invalid={touched && Boolean(errors[f.key])}
              disabled={created !== null} spellCheck={false}
            />
            <span style={hintStyle}>{f.help}</span>
            {touched && errors[f.key] && <span style={errStyle} role="alert">{proposalErrorText(errors[f.key]!, t)}</span>}
          </label>
        ))}
      </div>
      <div style={{ marginTop: 16, display: 'flex', gap: 12, alignItems: 'center' }}>
        <button type="submit" className="btn btn-primary" disabled={busy || created !== null}>
          {busy ? t('Odesílám…', 'Submitting…') : t('Navrhnout grant', 'Propose grant')}
        </button>
      </div>
      {notice && <p role="status" style={{ marginTop: 12, fontSize: 13, color: notice.tone === 'danger' ? 'var(--danger, #b42318)' : undefined }}>{notice.text}</p>}
      {created && (
        <p style={{ fontSize: 13 }} data-testid="created-grant">
          {t('ID grantu', 'Grant ID')}: <code>{created}</code>
        </p>
      )}
    </form>
  )
}

function revokeErrorText(code: RevokeErrorCode, t: T): string {
  switch (code) {
    case 'required': return t('Důvod je povinný.', 'A reason is required.')
    case 'too_long': return t(`Nejvýše ${MAX_REASON} znaků.`, `At most ${MAX_REASON} characters.`)
    case 'confirm': return t('Opište přesně ID grantu.', 'Type the grant ID exactly.')
    case 'uuid': return t('ID grantu musí být UUID.', 'The grant ID must be a UUID.')
  }
}

export function RevokeGrantForm({ grantId }: { grantId: string }) {
  const { t } = useLanguage()
  const [reason, setReason] = useState('')
  const [confirmation, setConfirmation] = useState('')
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [done, setDone] = useState(false)
  const [notice, setNotice] = useState<Notice | null>(null)
  const errors = validateRevoke(grantId, reason, confirmation)
  const valid = Object.keys(errors).length === 0

  const submit = async () => {
    setTouched(true)
    if (!valid) return
    setBusy(true)
    setNotice(null)
    try {
      const res = await fetch(`/api/markets/grants/revoke/${encodeURIComponent(grantId)}`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ reason: reason.trim() }),
      })
      const body = await res.json().catch(() => ({})) as { error?: unknown }
      if (res.ok) {
        setDone(true)
        setNotice({ tone: 'success', text: t('Grant odvolán. Nové obchody pod ním už nebudou připuštěny.', 'Grant revoked. No new business will be admitted under it.') })
      } else {
        setNotice({ tone: 'danger', text: grantFailureText(asGrantFailure(body.error), t) })
      }
    } catch {
      setNotice({ tone: 'danger', text: grantFailureText('unreachable', t) })
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="card" onSubmit={e => { e.preventDefault(); void submit() }} noValidate aria-label={t('Odvolání grantu', 'Grant revocation')}>
      <p style={{ fontSize: 13, marginTop: 0 }}>
        {t(
          'Odvolání okamžitě zastaví NOVÉ obchody pod tímto grantem (nové účty a operace v hostitelské zemi). Existující smlouvy samo neukončuje. Odvolání nelze v konzoli vrátit — nový grant je nový návrh a nové schválení.',
          'Revoking immediately stops NEW business under this grant (new accounts and operations in the host state). It does not terminate existing contracts by itself. It cannot be undone in the console — a new grant is a new proposal and a new approval.',
        )}
      </p>
      {errors.grantId && <p style={errStyle} role="alert">{revokeErrorText(errors.grantId, t)}</p>}
      <label style={fieldStyle}>
        {t('Důvod odvolání', 'Revocation reason')}
        <textarea className="input" value={reason} onChange={e => setReason(e.target.value)} rows={3} maxLength={MAX_REASON + 20}
          aria-label={t('Důvod odvolání', 'Revocation reason')} disabled={done} />
        <span style={hintStyle}>{t('Zaznamená se k rozhodnutí pro audit (max. 240 znaků).', 'Recorded with the decision for audit (max 240 chars).')}</span>
        {touched && errors.reason && <span style={errStyle} role="alert">{revokeErrorText(errors.reason, t)}</span>}
      </label>
      <label style={{ ...fieldStyle, marginTop: 12 }}>
        {t('Pro potvrzení opište ID grantu', 'Type the grant ID to confirm')}
        <input className="input" value={confirmation} onChange={e => setConfirmation(e.target.value)} spellCheck={false}
          aria-label={t('Potvrzení ID grantu', 'Grant ID confirmation')} disabled={done} autoComplete="off" />
        {touched && errors.confirmation && <span style={errStyle} role="alert">{revokeErrorText(errors.confirmation, t)}</span>}
      </label>
      <button type="submit" className="btn btn-danger" style={{ marginTop: 16 }} disabled={busy || done || Boolean(errors.grantId)}>
        {busy ? t('Odvolávám…', 'Revoking…') : t('Odvolat grant', 'Revoke grant')}
      </button>
      {notice && <p role="status" style={{ marginTop: 12, fontSize: 13, color: notice.tone === 'danger' ? 'var(--danger, #b42318)' : undefined }}>{notice.text}</p>}
    </form>
  )
}
