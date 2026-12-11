// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { Drawer, LoadMoreControl, ShortId, StatusBadge } from '@/components/ui'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { CatalogV2Error } from '@/lib/product-catalog-v2'
import {
  DECISION_EVIDENCE_FIELDS, PASSPORT_MODES, PASSPORT_STATES, filterProblems, getPassportGrant, isCountryCode,
  isPackSetDigest, isUuid, listPassportGrants, trimValues, proposePassportGrant, revokePassportGrant,
  type PassportGrant, type PassportGrantFilters, type PassportGrantMode, type PassportGrantState,
} from '@/lib/passport-grants'

const STATE_TONE: Record<PassportGrantState, 'success' | 'warning' | 'danger' | 'neutral'> = {
  APPROVED: 'success', PROPOSED: 'warning', REVOKED: 'danger', EXPIRED: 'neutral',
}

const failureKind = (error: unknown): UnavailableKind =>
  error instanceof CatalogV2Error ? error.kind : 'unreachable'

/** A 400 carries the backend's validation reason; show it rather than the generic retry message. */
const validationMessage = (error: unknown, prefix: string) => {
  const reason = error instanceof Error ? error.message.trim() : ''
  return reason ? `${prefix}: ${reason}` : `${prefix}.`
}

type Props = { canPropose: boolean; canRevoke: boolean }

export function PassportGrantList({ canPropose, canRevoke }: Props) {
  const { t, language } = useLanguage()
  const [draft, setDraft] = useState<PassportGrantFilters>({})
  const [filters, setFilters] = useState<PassportGrantFilters>({})
  const [items, setItems] = useState<PassportGrant[]>([])
  const [cursor, setCursor] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [loadMoreFailed, setLoadMoreFailed] = useState(false)
  const [selected, setSelected] = useState<string | null>(null)
  const [proposing, setProposing] = useState(false)
  const problems = filterProblems(draft)

  // Only the most recent request may write state: after a filter change an older response can still
  // land last, and appending it (or taking its cursor) would mix rows from the previous filter.
  // Same idea as PassportReadinessMatrix's `live` flag, as a counter because `load` is re-entrant.
  const latestRequest = useRef(0)

  const load = useCallback(async (after: string | null) => {
    const request = ++latestRequest.current
    const current = () => request === latestRequest.current
    setLoading(true)
    setLoadMoreFailed(false)
    // A first-page load starts a new result set: drop the previous filter's rows (and their Detail
    // buttons) now rather than leaving them actionable until the new response arrives.
    if (!after) { setItems([]); setCursor(null) }
    try {
      const page = await listPassportGrants(filters, after)
      if (!current()) return
      setUnavailable(null)
      setItems(previous => after ? [...previous, ...page.items] : page.items)
      setCursor(page.nextCursor ?? null)
    } catch (error) {
      if (!current()) return
      // A failed Load more keeps the rows already shown and offers a retry of the same cursor; only a
      // first-page failure replaces the table with the error card.
      if (after) setLoadMoreFailed(true)
      else setUnavailable({ kind: failureKind(error) })
    } finally {
      if (current()) setLoading(false)
    }
  }, [filters])

  useEffect(() => () => { latestRequest.current += 1 }, [])

  useEffect(() => { void load(null) }, [load])

  return (
    <section aria-label={t('Pasportní granty', 'Passport grants')}>
      <form
        className="card"
        style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'flex-end', padding: 12 }}
        onSubmit={event => { event.preventDefault(); if (!problems.length) setFilters({ ...draft }) }}
      >
        <label>
          {t('Hostitelská země', 'Host country')}
          <input
            className="input" value={draft.hostCountry ?? ''} maxLength={2} placeholder={t('např. SK', 'e.g. SK')}
            aria-invalid={problems.includes('hostCountry')}
            onChange={event => setDraft({ ...draft, hostCountry: event.target.value.toUpperCase() || undefined })}
          />
        </label>
        <label>
          {t('Režim', 'Mode')}
          <select className="input" value={draft.mode ?? ''} onChange={event => setDraft({ ...draft, mode: (event.target.value || undefined) as PassportGrantMode | undefined })}>
            <option value="">{t('Vše', 'All')}</option>
            {PASSPORT_MODES.map(mode => <option key={mode} value={mode}>{mode}</option>)}
          </select>
        </label>
        <label>
          {t('Nabídka (UUID)', 'Offering (UUID)')}
          <input
            className="input" value={draft.offeringId ?? ''} aria-invalid={problems.includes('offeringId')}
            onChange={event => setDraft({ ...draft, offeringId: event.target.value.trim() || undefined })}
          />
        </label>
        <label>
          {t('Stav', 'State')}
          <select className="input" value={draft.state ?? ''} onChange={event => setDraft({ ...draft, state: (event.target.value || undefined) as PassportGrantState | undefined })}>
            <option value="">{t('Vše', 'All')}</option>
            {PASSPORT_STATES.map(state => <option key={state} value={state}>{state}</option>)}
          </select>
        </label>
        <button type="submit" className="btn btn-secondary" disabled={problems.length > 0}>{t('Filtrovat', 'Filter')}</button>
        {canPropose && (
          <button type="button" className="btn btn-primary" onClick={() => setProposing(true)}>{t('Navrhnout grant', 'Propose grant')}</button>
        )}
        {problems.length > 0 && (
          <p role="status" style={{ width: '100%', margin: 0, color: 'var(--warning)' }}>
            {problems.includes('hostCountry') && t('Země musí být dvoupísmenný kód ISO. ', 'Country must be a two-letter ISO code. ')}
            {problems.includes('offeringId') && t('Nabídka musí být UUID.', 'Offering must be a UUID.')}
          </p>
        )}
      </form>

      {unavailable ? (
        <DataUnavailable kind={unavailable.kind} service="product-catalog" feature={t('pasportní granty', 'passport grants')} lang={language} dense />
      ) : !loading && items.length === 0 ? (
        <DataUnavailable kind="no_data" service="product-catalog" feature={t('pasportní granty', 'passport grants')} lang={language} dense />
      ) : (
        <table className="table" id="passport-grant-rows">
          <thead>
            <tr>
              <th>{t('Grant', 'Grant')}</th><th>{t('Země', 'Country')}</th><th>{t('Režim', 'Mode')}</th>
              <th>{t('Nabídka', 'Offering')}</th><th>{t('Kanál / segment', 'Channel / segment')}</th>
              <th>{t('Platnost', 'Effective')}</th><th>{t('Stav', 'State')}</th>
            </tr>
          </thead>
          <tbody>
            {items.map(grant => (
              <tr key={grant.grantId}>
                <td>
                  <button type="button" className="btn-link" onClick={() => setSelected(grant.grantId)}>{t('Detail', 'Detail')}</button>{' '}
                  <ShortId value={grant.grantId} copyLabel={t('Kopírovat ID grantu', 'Copy grant ID')} />
                </td>
                <td>{grant.hostCountry}</td>
                <td>{grant.mode}</td>
                <td><ShortId value={grant.offeringId} copyLabel={t('Kopírovat ID nabídky', 'Copy offering ID')} /></td>
                <td>{grant.channel} / {grant.customerSegment}</td>
                <td>{grant.effectiveFrom.slice(0, 10)} – {grant.effectiveUntil.slice(0, 10)}</td>
                <td><StatusBadge status={grant.state} tone={STATE_TONE[grant.state]} label={grant.state} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {!unavailable && items.length > 0 && (
        <LoadMoreControl
          loaded={items.length} total={items.length} hasMore={cursor !== null} busy={loading}
          progressLabel={t(`Načteno ${items.length}`, `Loaded ${items.length}`)}
          buttonLabel={t('Načíst další', 'Load more')} buttonAriaLabel={t('Načíst další granty', 'Load more grants')}
          controls="passport-grant-rows" onLoadMore={() => void load(cursor)}
        />
      )}
      {!unavailable && loadMoreFailed && (
        <p role="alert" style={{ display: 'flex', gap: 8, alignItems: 'center', color: 'var(--warning)' }}>
          {t('Další granty se nepodařilo načíst.', 'Could not load more grants.')}
          <button type="button" className="btn btn-secondary" disabled={loading} onClick={() => void load(cursor)}>
            {t('Zkusit znovu', 'Retry')}
          </button>
        </p>
      )}
      {selected && (
        <PassportGrantDetail
          grantId={selected} canRevoke={canRevoke}
          onClose={() => setSelected(null)} onChanged={() => void load(null)}
        />
      )}
      {proposing && <ProposeGrantDrawer onClose={() => setProposing(false)} onProposed={() => { setProposing(false); void load(null) }} />}
    </section>
  )
}

export function PassportGrantDetail({ grantId, canRevoke, onClose, onChanged }: {
  grantId: string; canRevoke: boolean; onClose: () => void; onChanged: () => void
}) {
  const { t, language } = useLanguage()
  const [loadedGrant, setGrant] = useState<PassportGrant | null>(null)
  // Never show the previous grant's data under the newly selected grant id while it loads.
  const grant = loadedGrant?.grantId === grantId ? loadedGrant : null
  const [unavailable, setUnavailable] = useState<{ kind: UnavailableKind } | null>(null)
  const [reason, setReason] = useState('')
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  // Same latest-request guard as the list: switching grants quickly must not let an older
  // getPassportGrant response overwrite the grant now selected.
  const latestRequest = useRef(0)
  const load = useCallback(async () => {
    const request = ++latestRequest.current
    const current = () => request === latestRequest.current
    try {
      const loaded = await getPassportGrant(grantId)
      if (!current()) return
      setGrant(loaded)
      setUnavailable(null)
    } catch (error) {
      if (!current()) return
      setUnavailable({ kind: failureKind(error) })
    }
  }, [grantId])
  useEffect(() => { void load() }, [load])
  useEffect(() => () => { latestRequest.current += 1 }, [])

  const revoke = async () => {
    setBusy(true)
    try {
      await revokePassportGrant(grantId, reason)
      setMessage(t('Grant byl odvolán.', 'Grant revoked.'))
      setReason('')
      await load()
      onChanged()
    } catch (error) {
      const status = error instanceof CatalogV2Error ? error.status : 0
      setMessage(status === 400
        ? validationMessage(error, t('Odvolání bylo odmítnuto jako neplatné', 'The revocation was rejected as invalid'))
        : status === 409
        ? t('Grant už nelze odvolat.', 'This grant can no longer be revoked.')
        : status === 403 || status === 401
          ? t('Odvolání vyžaduje roli vydavatele katalogu.', 'Revoking needs the catalogue publisher role.')
          : t('Odvolání se nepodařilo, zkuste to znovu.', 'Revocation failed, please try again.'))
    } finally {
      setBusy(false)
    }
  }

  // Whether decision evidence is shown is the backend's decision (`decisionEvidenceIncluded`), not a
  // client-side permission check: the server withholds it unless the caller is entitled, and the UI
  // must not reveal a value the server marked as not included even if one arrives.
  const evidence = (value: string | null | undefined) => grant?.decisionEvidenceIncluded
    ? (value ?? t('—', '—'))
    : <em>{t('skryto', 'redacted')}</em>

  return (
    <Drawer title={t('Detail grantu', 'Grant detail')} description={grantId} onClose={onClose}>
      {unavailable ? (
        <DataUnavailable kind={unavailable.kind} service="product-catalog" feature={t('grant', 'grant')} lang={language} dense />
      ) : !grant ? null : (
        <div style={{ display: 'grid', gap: 12 }}>
          <StatusBadge status={grant.state} tone={STATE_TONE[grant.state]} label={grant.state} />
          <p style={{ margin: 0, fontSize: 12 }}>
            {t(`Stav odvozen k ${grant.stateEvaluatedAt}`, `State evaluated at ${grant.stateEvaluatedAt}`)}
          </p>
          <dl style={{ display: 'grid', gridTemplateColumns: 'max-content 1fr', gap: '4px 12px', margin: 0 }}>
            <dt>{t('Země / režim', 'Country / mode')}</dt><dd>{grant.hostCountry} · {grant.mode}</dd>
            <dt>{t('Nabídka', 'Offering')}</dt><dd><code>{grant.offeringId}</code></dd>
            <dt>{t('Banka', 'Bank')}</dt><dd><code>{grant.bankId}</code></dd>
            <dt>{t('Provozovna', 'Establishment')}</dt><dd><code>{grant.establishmentId}</code></dd>
            <dt>{t('Kanál / segment', 'Channel / segment')}</dt><dd>{grant.channel} / {grant.customerSegment}</dd>
            <dt>{t('Digest balíčku', 'Pack-set digest')}</dt><dd><code>{grant.packSetDigest.slice(0, 16)}…</code></dd>
            <dt>{t('Platnost', 'Effective')}</dt><dd>{grant.effectiveFrom} – {grant.effectiveUntil}</dd>
            <dt>{t('Schváleno', 'Approved at')}</dt><dd>{grant.approvedAt ?? t('—', '—')}</dd>
            <dt>{t('Odvoláno', 'Revoked at')}</dt><dd>{grant.revokedAt ?? t('—', '—')}</dd>
          </dl>
          <section aria-label={t('Rozhodovací důkazy', 'Decision evidence')}>
            <h3 style={{ fontSize: 14 }}>{t('Rozhodovací důkazy', 'Decision evidence')}</h3>
            {!grant.decisionEvidenceIncluded && (
              <p role="note" data-testid="evidence-redacted" style={{ color: 'var(--warning)' }}>
                {t(
                  'Skryto: rozhodovací důkazy vidí jen zaměstnanec s rolí vydavatele katalogu po step-up autentizaci. Pole níže nejsou prázdná, jsou záměrně skrytá.',
                  'Redacted: decision evidence requires a staff publisher with step-up authentication. The fields below are not empty, they are deliberately withheld.',
                )}
              </p>
            )}
            <dl style={{ display: 'grid', gridTemplateColumns: 'max-content 1fr', gap: '4px 12px', margin: 0 }}>
              {DECISION_EVIDENCE_FIELDS.map(field => (
                <div key={field} style={{ display: 'contents' }}>
                  <dt><code>{field}</code></dt>
                  <dd data-field={field}>{evidence(grant[field])}</dd>
                </div>
              ))}
            </dl>
          </section>
          {canRevoke && (grant.state === 'PROPOSED' || grant.state === 'APPROVED') && (
            <form onSubmit={event => { event.preventDefault(); void revoke() }} style={{ display: 'grid', gap: 6 }}>
              <label>
                {t('Důvod odvolání', 'Revocation reason')}
                <input className="input" value={reason} maxLength={240} onChange={event => setReason(event.target.value)} />
              </label>
              <button type="submit" className="btn btn-danger" disabled={busy || reason.trim().length === 0}>
                {t('Odvolat grant', 'Revoke grant')}
              </button>
            </form>
          )}
          <p style={{ fontSize: 12, margin: 0 }}>
            {t(
              'Schválení není v konzoli dostupné, dokud nebude zavedena step-up autentizace (#17931).',
              'Approval is not available in the console until step-up authentication lands (#17931).',
            )}
          </p>
          {message && <p role="status">{message}</p>}
        </div>
      )}
    </Drawer>
  )
}

const EMPTY_PROPOSAL = {
  bankId: '', establishmentId: '', hostCountry: '', mode: 'FOS' as PassportGrantMode, offeringId: '',
  channel: '', customerSegment: '', packSetDigest: '', evidenceRef: '', effectiveFrom: '', effectiveUntil: '',
}

export function ProposeGrantDrawer({ onClose, onProposed }: { onClose: () => void; onProposed: (grantId: string) => void }) {
  const { t } = useLanguage()
  const [form, setForm] = useState(EMPTY_PROPOSAL)
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  // Validate and send the same trimmed values, so what was checked is what the backend receives.
  const trimmed = trimValues(form)
  const from = Date.parse(trimmed.effectiveFrom)
  const until = Date.parse(trimmed.effectiveUntil)
  const valid = isUuid(trimmed.bankId) && isUuid(trimmed.establishmentId) && isUuid(trimmed.offeringId)
    && isCountryCode(trimmed.hostCountry) && isPackSetDigest(trimmed.packSetDigest)
    && trimmed.channel !== '' && trimmed.customerSegment !== '' && trimmed.evidenceRef !== ''
    && Number.isFinite(from) && Number.isFinite(until) && until > from

  const submit = async () => {
    setBusy(true)
    try {
      const { grantId } = await proposePassportGrant({
        ...trimmed,
        effectiveFrom: new Date(from).toISOString(),
        effectiveUntil: new Date(until).toISOString(),
      })
      onProposed(grantId)
    } catch (error) {
      const status = error instanceof CatalogV2Error ? error.status : 0
      setMessage(status === 400
        ? validationMessage(error, t('Návrh byl odmítnut jako neplatný', 'The proposal was rejected as invalid'))
        : status === 403 || status === 401
        ? t('Návrh vyžaduje roli autora katalogu.', 'Proposing needs the catalogue author role.')
        : t('Návrh se nepodařilo uložit, zkontrolujte údaje.', 'The proposal was not recorded, check the values.'))
    } finally {
      setBusy(false)
    }
  }

  const field = (key: keyof typeof EMPTY_PROPOSAL, label: string, type = 'text') => (
    <label key={key}>
      {label}
      <input className="input" type={type} value={form[key]} onChange={event => setForm({ ...form, [key]: event.target.value })} />
    </label>
  )

  return (
    <Drawer title={t('Navrhnout pasportní grant', 'Propose passport grant')} onClose={onClose}>
      <form onSubmit={event => { event.preventDefault(); if (valid) void submit() }} style={{ display: 'grid', gap: 8 }}>
        <p style={{ margin: 0, fontSize: 12 }}>
          {t('Navržený grant nic nepovoluje, dokud ho nezávisle neschválí vydavatel.', 'A proposed grant admits nothing until an independent publisher approves it.')}
        </p>
        {field('bankId', t('Banka (UUID)', 'Bank (UUID)'))}
        {field('establishmentId', t('Provozovna (UUID)', 'Establishment (UUID)'))}
        {field('hostCountry', t('Hostitelská země', 'Host country'))}
        <label>
          {t('Režim', 'Mode')}
          <select className="input" value={form.mode} onChange={event => setForm({ ...form, mode: event.target.value as PassportGrantMode })}>
            {PASSPORT_MODES.map(mode => <option key={mode} value={mode}>{mode}</option>)}
          </select>
        </label>
        {field('offeringId', t('Nabídka (UUID)', 'Offering (UUID)'))}
        {field('channel', t('Kanál', 'Channel'))}
        {field('customerSegment', t('Segment', 'Customer segment'))}
        {field('packSetDigest', t('Digest balíčku (64 hex)', 'Pack-set digest (64 hex)'))}
        {field('evidenceRef', t('Reference důkazu', 'Evidence reference'))}
        {field('effectiveFrom', t('Platí od', 'Effective from'), 'datetime-local')}
        {field('effectiveUntil', t('Platí do', 'Effective until'), 'datetime-local')}
        <button type="submit" className="btn btn-primary" disabled={!valid || busy}>{t('Odeslat návrh', 'Submit proposal')}</button>
        {message && <p role="status">{message}</p>}
      </form>
    </Drawer>
  )
}
