// SPDX-License-Identifier: Apache-2.0

'use client'

// Request form for an admin just-in-time legal elevation. Reason and ticket are mandatory; the
// admin names the legal roles and READ or WRITE. TTL is fixed by the service. Tipping-off / AML
// restricted visibility is a SEPARATE explicit checkbox (ADR-0406 D7), off by default, never
// implied by WRITE or by a role; it always needs a second admin's approval and lasts at most 30 min.

import { useState, type FormEvent } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import {
  ELEVATABLE_ROLES, MIN_REASON, validateElevationRequest, type ElevationConfig, type ElevationRequest, type ElevationRequestError,
} from '@/lib/legal/elevation'

const ROLE_LABEL: Record<string, { cs: string; en: string }> = {
  ROLE_LEGAL_INTAKE: { cs: 'Příjem', en: 'Intake' },
  ROLE_LEGAL_OFFICER: { cs: 'Referent', en: 'Officer' },
  ROLE_LEGAL_APPROVER: { cs: 'Schvalovatel', en: 'Approver' },
  ROLE_LEGAL_COUNSEL: { cs: 'Právník', en: 'Counsel' },
  ROLE_LEGAL_SUPERVISOR: { cs: 'Supervizor', en: 'Supervisor' },
}

export function AdminElevationRequest({
  config, onSubmit,
}: { config: ElevationConfig; onSubmit: (request: ElevationRequest) => Promise<string | null> }) {
  const { t } = useLanguage()
  const [reason, setReason] = useState('')
  const [ticketRef, setTicketRef] = useState('')
  const [roles, setRoles] = useState<string[]>([])
  const [access, setAccess] = useState<'READ' | 'WRITE'>('READ')
  const [restricted, setRestricted] = useState(false)
  const [caseId, setCaseId] = useState('')
  const [errors, setErrors] = useState<ElevationRequestError[]>([])
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const offered = ELEVATABLE_ROLES.filter(r => config.elevatableRoles.includes(r))

  const submit = async (e: FormEvent) => {
    e.preventDefault()
    const request: ElevationRequest = {
      reason: reason.trim(), ticketRef: ticketRef.trim(), roles, access, restricted,
      ...(restricted ? { caseId: caseId.trim() } : {}),
    }
    const found = validateElevationRequest(request)
    setErrors(found)
    if (found.length) return
    setBusy(true)
    try { setMessage((await onSubmit(request)) ?? '') } finally { setBusy(false) }
  }

  return (
    <form className="card p-4 grid gap-3" aria-label={t('Žádost o převzetí právních oprávnění', 'Legal take-over request')} onSubmit={e => void submit(e)} noValidate>
      <p>
        {t(
          `Oprávnění platí ${config.ttlMinutes} minut, každý požadavek se audituje a spouští upozornění.`,
          `Rights last ${config.ttlMinutes} minutes; every request is audited and raises an alert.`,
        )}
        {config.requireApproval && ' ' + t('Vyžaduje schválení druhým administrátorem.', 'Requires approval by a second admin.')}
      </p>
      <label htmlFor="elev-reason">{t('Důvod (povinný)', 'Reason (required)')}</label>
      <textarea id="elev-reason" value={reason} maxLength={1000} onChange={e => setReason(e.target.value)} aria-invalid={errors.includes('reason')} />
      {errors.includes('reason') && <p role="alert">{t(`Důvod musí mít alespoň ${MIN_REASON} znaků.`, `The reason needs at least ${MIN_REASON} characters.`)}</p>}
      <label htmlFor="elev-ticket">{t('Tiket / issue (např. #1234 nebo OPS-12)', 'Ticket / issue (e.g. #1234 or OPS-12)')}</label>
      <input id="elev-ticket" value={ticketRef} maxLength={64} onChange={e => setTicketRef(e.target.value)} aria-invalid={errors.includes('ticket')} />
      {errors.includes('ticket') && <p role="alert">{t('Neplatný odkaz na tiket.', 'Invalid ticket reference.')}</p>}
      <fieldset>
        <legend>{t('Právní role', 'Legal roles')}</legend>
        {offered.map(r => (
          <label key={r} className="flex gap-2 items-center">
            <input
              type="checkbox"
              checked={roles.includes(r)}
              onChange={e => setRoles(e.target.checked ? [...roles, r] : roles.filter(x => x !== r))}
            />
            {t(ROLE_LABEL[r].cs, ROLE_LABEL[r].en)}
          </label>
        ))}
      </fieldset>
      {errors.includes('roles') && <p role="alert">{t('Vyberte alespoň jednu roli.', 'Pick at least one role.')}</p>}
      <fieldset>
        <legend>{t('Rozsah', 'Access')}</legend>
        <label className="flex gap-2 items-center"><input type="radio" name="elev-access" checked={access === 'READ'} onChange={() => setAccess('READ')} />{t('Jen čtení', 'Read only')}</label>
        <label className="flex gap-2 items-center"><input type="radio" name="elev-access" disabled={restricted} checked={access === 'WRITE'} onChange={() => setAccess('WRITE')} />{t('Čtení i zápis', 'Read and write')}</label>
      </fieldset>
      <label className="flex gap-2 items-center">
        <input
          type="checkbox"
          data-testid="elev-restricted"
          checked={restricted}
          onChange={e => {
            setRestricted(e.target.checked)
            if (e.target.checked) {
              setAccess('READ')
            } else {
              setCaseId('')
              setErrors(current => current.filter(error => error !== 'caseId'))
            }
          }}
        />
        {t('Omezený přístup k jednomu spisu', 'Restricted access to one case')}
      </label>
      {restricted && (
        <>
          <label htmlFor="elev-case">{t('ID spisu (UUID, povinné)', 'Case ID (UUID, required)')}</label>
          <input
            id="elev-case"
            autoComplete="off"
            required
            spellCheck={false}
            value={caseId}
            onChange={e => setCaseId(e.target.value)}
            aria-invalid={errors.includes('caseId')}
            aria-describedby="elev-case-note"
          />
          {errors.includes('caseId') && <p role="alert">{t('Zadejte platné UUID jednoho spisu.', 'Enter a valid UUID for one case.')}</p>}
          <p id="elev-case-note" role="note" data-testid="elev-restricted-note">
            {t(
              `Omezený přístup povoluje pouze čtení uvedeného spisu. Zápis není povolen. Druhý administrátor musí potvrdit jeho ID. Přístup platí nejvýše ${config.restrictedTtlMinutes ?? 30} minut a každé použití spouští kritické upozornění. Důvod a tiket vidí všichni administrátoři: neuvádějte případ, osobu ani úřad.`,
              `Restricted access is read only for this case. Writing is disabled. A second admin must confirm its ID. Access lasts at most ${config.restrictedTtlMinutes ?? 30} minutes and every use raises a critical alert. Every admin can see the reason and ticket: do not name a case, person or authority.`,
            )}
          </p>
        </>
      )}
      <button className="btn btn-primary" type="submit" disabled={busy}>{t('Převzít právní oprávnění', 'Take over legal rights')}</button>
      {message && <p role="status">{message}</p>}
    </form>
  )
}
