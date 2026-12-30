// SPDX-License-Identifier: Apache-2.0
'use client'

import Link from 'next/link'
import { signIn } from 'next-auth/react'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useOperatorScope } from '@/lib/agent/useOperatorScope'
import { STEP_UP_ACR, DEFAULT_STEP_UP_MAX_AGE_SECONDS } from '@/lib/auth/authContext'
import { approvalWorkbenchHref, type DomainApprovalItem } from '@/lib/approvals/triage'
import type { ActionField, OperatorAction } from '@/lib/agent/actions/contract'

type Operation = Pick<OperatorAction, 'name' | 'description' | 'effect' | 'fields' | 'path' | 'handoff'>
type Args = Record<string, unknown>
type Preview = { challenge: string; ticket: string; expiresAt: number; snapshot: unknown; requestId: string }
type Phase = 'idle' | 'busy' | 'invalid' | 'expired' | 'stepup' | 'denied' | 'unknown' | 'unavailable'

async function invoke(name: string | null, args: Args, signal: AbortSignal) {
  const response = await fetch('/api/agent/admin-mcp', {
    method: 'POST', cache: 'no-store', signal,
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: name ? 'tools/call' : 'tools/list',
      params: name ? { name, arguments: args } : {} }),
  })
  const rpc = await response.json()
  if (!response.ok || rpc?.jsonrpc !== '2.0' || rpc.id !== 1 || rpc.error || !rpc.result) {
    throw new Error(rpc?.error?.message === 'step_up_required' ? 'stepup' : 'denied')
  }
  return rpc.result
}

function schemaToAction(tool: { name: string, description: string, inputSchema: { properties: Record<string, ActionField>, required: string[] },
  _meta: Pick<Operation, 'path' | 'effect' | 'handoff'> }): Operation {
  const fields = Object.fromEntries(Object.entries(tool.inputSchema.properties).map(([key, spec]) =>
    [key, { ...spec, required: tool.inputSchema.required.includes(key) }]))
  return { name: tool.name, description: tool.description, fields, ...tool._meta }
}

export function OperatorActions() {
  const scope = useOperatorScope()
  if (!scope) return null
  return <ActionPanel key={scope.key} />
}

function ActionPanel() {
  const { t } = useLanguage()
  const [tools, setTools] = useState<Operation[]>([])
  const [selection, select] = useState('')
  const [state, setState] = useState<'idle' | 'busy' | 'failed' | 'loaded'>('idle')
  const loading = useRef<AbortController | null>(null)
  useEffect(() => () => loading.current?.abort(), [])
  const action = tools.find(item => item.name === selection)

  async function load() {
    if (loading.current) return
    const controller = new AbortController()
    loading.current = controller
    setState('busy')
    select('')
    setTools([])
    try {
      const result = await invoke(null, {}, AbortSignal.any([controller.signal, AbortSignal.timeout(15000)]))
      const catalog = result.tools.filter((entry: Operation) =>
        /^admin\.(form|approvals|bulk)\./.test(entry.name)).map(schemaToAction)
      setTools(catalog)
      setState('loaded')
    } catch {
      setState('failed')
    } finally {
      loading.current = null
    }
  }

  return <section className="card" style={{ padding: 18, marginBottom: 16 }}>
    <h2>{t('Operace pod mou identitou', 'Operations under my identity')}</h2>
    <p>{t('Zápisy vyžadují kontrolu návrhu a čerstvé ověření. Schvalování zůstává oddělené od zadání.',
      'Writes require a reviewed draft and fresh authentication. Approvals remain separate from initiation.')}</p>
    <button type="button" className="btn btn-secondary" aria-busy={state === 'busy'} disabled={state === 'busy'}
      onClick={load}>{t('Načíst dostupné operace', 'Load available operations')}</button>
    <div role="status">
      {state === 'busy' && t('Načítám…', 'Loading…')}
      {state === 'loaded' && !tools.length && t('Žádná dostupná operace.', 'No operations available.')}
      {state === 'failed' && t('Katalog není dostupný. Ověřte přihlášení a oprávnění.', 'Catalog unavailable. Check your identity and permissions.')}
    </div>
    {tools.length > 0 && <label style={{ display: 'block', marginBlock: 12 }}>{t('Postup', 'Workflow')}
      <select value={selection} onChange={event => select(event.target.value)} className="input">
        <option value="">{t('Vyberte operaci', 'Choose operation')}</option>
        {tools.map(tool => <option key={tool.name} value={tool.name}>{tool.name}</option>)}
      </select>
    </label>}
    {action && <ReviewedAction key={selection} action={action} />}
  </section>
}

function Field({ name, spec }: { name: string, spec: ActionField }) {
  const { t } = useLanguage()
  const attrs = { name, required: spec.required, className: 'input' }
  const options = spec.type === 'boolean' ? ['true', 'false'] : spec.enum
  return <label style={{ display: 'block', marginBlock: 10 }}>
    {spec.description} {spec.required && '*'}
    {options ? <select {...attrs} defaultValue="">
      <option value="">{t('Vyberte', 'Select')}</option>
      {options.map(value => <option key={value} value={value}>{value === 'true' ? t('Ano', 'Yes') : value === 'false' ? t('Ne', 'No') : value}</option>)}
    </select> : spec.type === 'array' || (spec.maxLength ?? 0) > 250
      ? <textarea {...attrs} rows={4} maxLength={spec.type === 'array' ? 20000 : spec.maxLength}
          placeholder={spec.type === 'array' ? t('Jeden záznam na řádek', 'One entry per line') : undefined} />
      : <input {...attrs} min={spec.minimum} max={spec.maximum} minLength={spec.minLength} maxLength={spec.maxLength}
          type={spec.format === 'date' ? 'date' : spec.type === 'integer' ? 'number' : 'text'} />}
  </label>
}

function readForm(form: HTMLFormElement, action: Operation) {
  const data = new FormData(form)
  const args: Args = {}
  for (const [name, field] of Object.entries(action.fields)) {
    const value = String(data.get(name) ?? '').trim()
    if (!value) continue
    if (field.type === 'array') args[name] = value.split(/\r?\n/).map(entry => entry.trim())
    else if (field.type === 'integer') args[name] = Number(value)
    else if (field.type === 'boolean') args[name] = value === 'true'
    else args[name] = value
  }
  return args
}

function nativePath(action: Operation, output: unknown) {
  if (!action.handoff || !output || typeof output !== 'object' || !('snapshot' in output)) return action.path
  const snapshot = output.snapshot as { evidence?: { href?: unknown }, fields?: Args }
  const link = snapshot?.evidence?.href
  const fields = snapshot?.fields
  if (typeof link !== 'string' || !fields) return action.path
  if (action.name === 'admin.approvals.nativeReview' || action.name === 'admin.approvals.sanctionsReview') {
    const domain = action.name === 'admin.approvals.sanctionsReview' ? 'sanctions' : fields.domain
    if (typeof domain !== 'string' || typeof fields.id !== 'string'
      || !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(fields.id)) return action.path
    const reviewed = approvalWorkbenchHref({ id: fields.id, domain: domain as DomainApprovalItem['domain'] })
    if (reviewed && reviewed === link) return reviewed
  }
  if (/^\/(accounts|cards)\/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(link)
    && link.startsWith(action.path + '/')) return link
  return action.path
}

function ReviewedAction({ action }: { action: Operation }) {
  const { t } = useLanguage()
  const [phase, setPhase] = useState<Phase>('idle')
  const [draft, setDraft] = useState<Preview | null>(null)
  const [checked, setChecked] = useState(false)
  const [reference, setReference] = useState<string | null>(null)
  const [output, setOutput] = useState<unknown>(null)
  const pending = useRef<AbortController | null>(null)
  const original = useRef<Args | null>(null)
  const form = useRef<HTMLFormElement>(null)
  useEffect(() => () => pending.current?.abort(), [])
  useEffect(() => {
    if (!draft) return
    const timeout = setTimeout(() => { setDraft(null); setChecked(false); setPhase('expired') }, Math.max(0, draft.expiresAt - Date.now()))
    return () => clearTimeout(timeout)
  }, [draft])

  function clear() {
    setChecked(false)
    original.current = null
    setDraft(null)
    setOutput(null)
    setReference(null)
    setPhase('idle')
  }

  async function run(commit: boolean) {
    if (pending.current || !form.current) return
    const args = readForm(form.current, action)
    if (commit && (!draft || !checked || Date.now() >= draft.expiresAt
      || JSON.stringify(args) !== JSON.stringify(original.current))) {
      clear()
      setPhase('expired')
      return
    }
    const controller = new AbortController()
    pending.current = controller
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(30000)])
    clear()
    setPhase('busy')
    try {
      if (commit && draft) {
        setReference(draft.requestId)
        const response = await fetch('/api/agent/operator-review', {
          method: 'POST', cache: 'no-store', signal,
          headers: { 'Content-Type': 'application/json', 'X-OpenBank-Review': 'human' },
          body: JSON.stringify({ name: action.name, arguments: args, ticket: draft.ticket, challenge: draft.challenge, confirmed: true }),
        })
        if (!response.ok) {
          setPhase(response.status >= 500 ? 'unknown' : response.status === 409 ? 'expired' : 'denied')
          return
        }
        setOutput(await response.json())
        form.current?.reset()
      } else {
        const rpc = await invoke(action.name, args, signal)
        const prepared = rpc.structuredContent
        if (!prepared || rpc.isError) throw new Error()
        if (prepared.state === 'awaiting_human') {
          if (typeof prepared.ticket !== 'string' || !(prepared.expiresAt > Date.now())) throw new Error()
          const review = await fetch('/api/agent/operator-review', {
            method: 'POST', cache: 'no-store', signal,
            headers: { 'Content-Type': 'application/json', 'X-OpenBank-Review': 'human' },
            body: JSON.stringify({ name: action.name, arguments: args, ticket: prepared.ticket, inspect: true }),
          })
          if (!review.ok) throw new Error()
          const proof = await review.json()
          if (!proof.snapshot || proof.snapshot.tool !== action.name || typeof proof.challenge !== 'string'
            || proof.requestId !== prepared.requestId || !(prepared.expiresAt > Date.now())) throw new Error()
          original.current = args
          setDraft({ ...prepared, snapshot: proof.snapshot, challenge: proof.challenge })
        } else setOutput(prepared)
      }
      setPhase('idle')
    } catch (error) {
      setPhase(commit ? 'unknown' : error instanceof Error && error.message === 'stepup' ? 'stepup' : 'denied')
    } finally {
      pending.current = null
    }
  }

  const busy = phase === 'busy'
  return <div>
    <p>{action.description}</p>
    <form ref={form} onSubmit={(event: FormEvent) => { event.preventDefault(); void run(false) }}
      onChange={clear} autoComplete="off">
      <fieldset disabled={busy} style={{ border: 0, padding: 0 }}>
        {Object.entries(action.fields).map(([name, field]) => <Field key={name} name={name} spec={field} />)}
        <button type="submit" className="btn btn-secondary" disabled={!!draft}>
          {action.handoff ? t('Ověřit a připravit odkaz', 'Check and prepare link')
            : action.effect === 'read' ? t('Načíst', 'Read') : t('Připravit ke kontrole', 'Prepare for review')}
        </button>
      </fieldset>
    </form>
    {reference && <p>{t('Identifikátor požadavku', 'Request reference')} <code>{reference}</code></p>}
    {phase === 'busy' && <p role="status">{t('Zpracovávám…', 'Processing…')}</p>}
    {phase === 'stepup' && <button type="button" className="btn btn-primary" onClick={() =>
      signIn('keycloak', { callbackUrl: '/system/agent' }, { acr_values: STEP_UP_ACR, max_age: String(DEFAULT_STEP_UP_MAX_AGE_SECONDS) })}>
      {t('Ověřit přístupovým klíčem a znovu připravit návrh', 'Verify with passkey and prepare again')}
    </button>}
    {phase === 'denied' && <p role="alert">{t('Operace není dostupná. Ověřte vstupy, stav a oprávnění.', 'Operation unavailable. Check inputs, state and permissions.')}</p>}
    {phase === 'expired' && <p role="alert">{t('Kontrola již neplatí. Obnovte podklady.', 'Review expired or changed. Reload the evidence.')}</p>}
    {phase === 'unknown' && <p role="alert">{t('Výsledek není znám. Před dalším pokusem ověřte stav ve službě.', 'Outcome unknown. Reconcile with the service before another attempt.')}</p>}
    {draft && <section>
      <h3>{t('Zkontrolujte přesný požadavek', 'Review the exact request')}</h3>
      <pre dir="ltr" style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 420, overflow: 'auto' }}>
        {JSON.stringify(draft.snapshot, null, 2)}
      </pre>
      <label><input type="checkbox" checked={checked} onChange={event => setChecked(event.target.checked)} />
        {t('Ověřil jsem podklady, rozsah a dopad této operace.', 'I reviewed the evidence, scope and impact of this operation.')}</label>
      <div style={{ display: 'flex', gap: 12 }}>
        <button type="button" className="btn btn-primary" disabled={!checked} onClick={() => run(true)}>
          {action.effect === 'decide' ? t('Zaznamenat moje rozhodnutí', 'Record my decision') : t('Potvrdit odeslání', 'Confirm submission')}
        </button>
        <button type="button" className="btn btn-secondary" onClick={clear}>{t('Zrušit', 'Cancel')}</button>
      </div>
    </section>}
    {output !== null && <pre dir="ltr" style={{ whiteSpace: 'pre-wrap', maxHeight: 360, overflow: 'auto' }}>{JSON.stringify(output, null, 2)}</pre>}
    <Link href={nativePath(action, output)} prefetch={false}>{t('Otevřít původní postup', 'Open native workflow')}</Link>
  </div>
}
