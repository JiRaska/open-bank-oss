// SPDX-License-Identifier: Apache-2.0
'use client'

import Link from 'next/link'
import { signIn } from 'next-auth/react'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useOperatorScope } from '@/lib/agent/useOperatorScope'
import { STEP_UP_ACR, DEFAULT_STEP_UP_MAX_AGE_SECONDS } from '@/lib/auth/authContext'
import type { ActionField, OperatorAction } from '@/lib/agent/actions/contract'

type Operation = Pick<OperatorAction, 'name' | 'description' | 'effect' | 'fields' | 'path' | 'retype' | 'retypeEvidence' | 'previewOnly'>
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
    if (rpc?.error?.message === 'reconcile_first') throw new Error('expired')
    throw new Error(rpc?.error?.message === 'step_up_required' ? 'stepup' : 'denied')
  }
  return rpc.result
}

function schemaToAction(tool: { name: string, description: string, inputSchema: { properties: Record<string, ActionField>, required: string[] },
  _meta: Pick<Operation, 'path' | 'effect' | 'retype' | 'retypeEvidence' | 'previewOnly'> }): Operation {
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
  const [prefill, setPrefill] = useState<Record<string, string>>({})

  function choose(name: string, preset: Record<string, string> = {}) {
    select(name)
    setPrefill(preset)
  }
  const [state, setState] = useState<'idle' | 'busy' | 'failed' | 'loaded'>('idle')
  const loading = useRef<AbortController | null>(null)
  useEffect(() => () => loading.current?.abort(), [])
  const action = tools.find(item => item.name === selection)

  async function load() {
    if (loading.current) return
    const controller = new AbortController()
    loading.current = controller
    setState('busy')
    choose('')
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
      <select value={selection} onChange={event => choose(event.target.value)} className="input">
        <option value="">{t('Vyberte operaci', 'Choose operation')}</option>
        {tools.filter(tool => !tool.name.startsWith('admin.form.retry.')).map(tool =>
          <option key={tool.name} value={tool.name}>{tool.name}</option>)}
        {tools.some(tool => tool.name.startsWith('admin.form.retry.')) &&
          <optgroup label={t('Znovu předložit po schválení', 'Resubmit after approval')}>
            {tools.filter(tool => tool.name.startsWith('admin.form.retry.')).map(tool =>
              <option key={tool.name} value={tool.name}>{tool.name.slice('admin.form.retry.'.length)}</option>)}
          </optgroup>}
      </select>
    </label>}
    {action && <ReviewedAction key={selection} action={action} tools={tools} choose={choose} prefill={prefill} />}
  </section>
}

function Field({ name, spec, initial }: { name: string, spec: ActionField, initial?: string }) {
  const { t } = useLanguage()
  const attrs = { name, required: spec.required, className: 'input', defaultValue: initial ?? '' }
  const options = spec.type === 'boolean' ? ['true', 'false'] : spec.enum
  return <label style={{ display: 'block', marginBlock: 10 }}>
    {spec.description} {spec.required && '*'}
    {options ? <select {...attrs}>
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
    const raw = String(data.get(name) ?? '')
    const value = action.name.startsWith('admin.form.retry.') ? raw : raw.trim()
    if (!value) continue
    if (field.type === 'array') args[name] = value.split(/\r?\n/).map(entry => entry.trim())
    else if (field.type === 'integer') args[name] = Number(value)
    else if (field.type === 'boolean') args[name] = value === 'true'
    else args[name] = value
  }
  return args
}

type Suggestion = { name: string, fields: Record<string, string>, binding: string }

function isObject(input: unknown): input is Record<string, unknown> {
  return typeof input === 'object' && input !== null && !Array.isArray(input)
}

// A discovery result is never trusted to add more tools or preselect a
// disposition. Derive the target solely from the inspected queue row.
function suggestions(action: Operation, output: unknown, tools: Operation[]): Suggestion[] {
  if (action.effect !== 'read' || !isObject(output) || output.state !== 'read' || !isObject(output.result)) return []
  if (action.name === 'admin.form.payment.review') {
    const { rail, amount, withinConsoleLimit } = output.result
    if (withinConsoleLimit !== true || typeof rail !== 'string' || typeof amount !== 'string'
      || !/^(?:0|[1-9]\d{0,11})(?:\.\d{1,2})?$/.test(amount) || !(Number(amount) > 0)) return []
    const name = rail.startsWith('domestic-') ? 'admin.form.payment.domestic' : 'admin.form.payment.sepa'
    const tool = tools.find(candidate => candidate.name === name)
    if (!tool || tool.effect !== 'propose' || !tool.fields.rail?.enum?.includes(rail) || tool.fields.amount?.type !== 'string') return []
    return [{ name, fields: { rail, amount }, binding: '' }]
  }
  if (action.name === 'admin.form.card.pending') {
    const selected: Suggestion[] = []
    if (!Array.isArray(output.result.pending)) return []
    for (const row of output.result.pending.slice(0, 100)) {
      if (!isObject(row) || typeof row.action !== 'string' || !['operator.card.block', 'operator.card.cancel'].includes(row.action)) continue
      const { resourceId, approvalId } = row
      if (typeof resourceId !== 'string' || typeof approvalId !== 'string'
        || ![resourceId, approvalId].every(value => /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(value))) continue
      const name = 'admin.form.card.' + row.action.split('.')[2] + '.decide'
      const tool = tools.find(candidate => candidate.name === name)
      if (tool?.effect !== 'decide' || tool.fields.approvalId?.format !== 'uuid' || tool.fields.cardId?.format !== 'uuid') continue
      selected.push({ name, fields: { cardId: resourceId, approvalId }, binding: approvalId })
    }
    return selected
  }
  if (action.name !== 'admin.approvals.nativeReview') return []
  const { id, domain, status, decisions, resourceId } = output.result
  if (status !== 'PENDING' || typeof id !== 'string' || typeof domain !== 'string'
    || !Array.isArray(decisions)) return []
  const audience = domain === 'audience' && /^[a-z0-9][a-z0-9-]{0,127}@[1-9][0-9]{0,9}$/.test(id)
    && Number(id.split('@')[1]) <= 2147483647
  if (!audience && !/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)) return []
  const selected: Suggestion[] = []
  for (const decision of decisions) {
    if (!isObject(decision) || !isObject(decision.fields) || typeof decision.name !== 'string'
      || typeof decision.binding !== 'string' || !decision.binding.trim() || decision.binding.length > 256) continue
    const tool = tools.find(candidate => candidate.name === decision.name)
    if (!tool || tool.effect !== 'decide' || (!tool.name.startsWith('admin.approvals.')
      && !/^admin\.form\.account\.(?:freeze|unfreeze|close)\.decide$/.test(tool.name))) continue
    const fields: Record<string, string> = {}
    for (const [key, val] of Object.entries(decision.fields)) {
      const field = tool.fields[key]
      if (!field || field.type !== 'string') continue
      if (!audience && field.format === 'uuid' && val === id) fields[key] = id
      if (domain === 'account' && key === 'accountId' && field.format === 'uuid' && val === resourceId
        && typeof val === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(val)) fields[key] = val
      if (audience && tool.name === 'admin.approvals.audienceDecision' && key === 'id' && val === id) fields.id = id
      if (key === 'domain' && val === domain && field.enum?.includes(domain)) fields.domain = domain
    }
    if (Object.keys(fields).length !== Object.keys(decision.fields).length || !Object.values(fields).includes(id)
      || selected.some(entry => entry.name === tool.name)) continue
    selected.push({ name: tool.name, fields, binding: decision.binding })
  }
  return selected
}

// A queue row is a read reference only. Re-discover the operator catalogue and
// ask the server which decision, if any, is available for that exact reference.
type QueueTarget = { domain: string; id: string }

export function QueueReview({ domain, id }: QueueTarget) {
  const scope = useOperatorScope()
  if (!scope) return null
  return <QueueCase key={JSON.stringify([scope.key, domain, id])} domain={domain} id={id} />
}

function QueueCase({ domain, id }: QueueTarget) {
  const { t } = useLanguage()
  const [state, setState] = useState<'idle' | 'busy' | 'blocked' | 'ready'>('idle')
  const [selection, select] = useState<{ action: Operation; fields: Record<string, string> } | null>(null)
  const pending = useRef<AbortController | null>(null)
  useEffect(() => () => pending.current?.abort(), [])

  async function inspect() {
    if (pending.current) return
    const request = new AbortController()
    pending.current = request
    const signal = AbortSignal.any([request.signal, AbortSignal.timeout(30000)])
    setState('busy')
    try {
      const catalog = await invoke(null, {}, signal)
      const tools: Operation[] = catalog.tools.map(schemaToAction)
      const review = tools.find(tool => tool.name === 'admin.approvals.nativeReview')
      if (review?.effect !== 'read' || !review.fields.domain?.enum?.includes(domain)) throw new Error()
      const rpc = await invoke(review.name, { domain, id }, signal)
      const evidence = rpc.structuredContent
      if (rpc.isError || evidence?.result?.id !== id || evidence.result.domain !== domain) throw new Error()
      const options = suggestions(review, evidence, tools)
      const action = tools.find(tool => tool.name === options[0]?.name)
      if (options.length !== 1 || !action || signal.aborted) throw new Error()
      select({ action, fields: options[0].fields })
      setState('ready')
    } catch {
      setState('blocked')
    } finally {
      pending.current = null
    }
  }

  if (!selection) return <>
    <button type="button" className="btn btn-secondary" disabled={state === 'busy'}
      aria-busy={state === 'busy'} onClick={inspect}>
      {t('Ověřit možnost nezávislé kontroly', 'Check eligibility for independent review')}
    </button>
    {state === 'blocked' && <p role="status">{t(
      'Rozhodnutí není dostupné. Ověřte oprávnění, aktuální stav a dostupnost služby.',
      'Decision unavailable. Check your permissions, the current status and service availability.',
    )}</p>}
  </>
  return <div style={{ flexBasis: '100%' }}>
    <button type="button" className="btn btn-secondary" onClick={() => { select(null); setState('idle') }}>
      {t('Zavřít kontrolu', 'Close review')}
    </button>
    <ReviewedAction action={selection.action} tools={[]} prefill={selection.fields} locked />
  </div>
}

function ReviewedAction({ action, tools, choose, prefill, locked }: {
  locked?: boolean
  action: Operation
  tools: Operation[]
  choose?: (name: string, preset: Record<string, string>) => void
  prefill: Record<string, string>
}) {
  const payment = action.previewOnly
  const order = /^admin\.form\.payment\.(?:domestic|sepa)$/.test(action.name)
  const retry = action.name.startsWith('admin.form.retry.')
  const vote = action.name.endsWith('Disposition') && action.effect === 'decide'
  const { t } = useLanguage()
  const [phase, setPhase] = useState<Phase>('idle')
  const [draft, setDraft] = useState<Preview | null>(null)
  const [checked, setChecked] = useState(false)
  const original = useRef<Args | null>(null)
  const [confirmation, setConfirmation] = useState('')
  const shown = draft?.snapshot as { fields?: Record<string, unknown>, evidence?: Record<string, unknown> } | undefined
  const retype = action.retypeEvidence ?? action.retype
  const expected = action.retypeEvidence ? shown?.evidence?.[action.retypeEvidence] : action.retype && shown?.fields?.[action.retype]
  const hasTarget = !retype || (typeof expected === 'string' && !!expected.trim()
    && confirmation.trim() === expected)
  const [reference, setReference] = useState<string | null>(null)
  const [output, setOutput] = useState<unknown>(null)
  const pending = useRef<AbortController | null>(null)
  const form = useRef<HTMLFormElement>(null)
  useEffect(() => () => pending.current?.abort(), [])
  useEffect(() => {
    if (!draft) return
    const timeout = setTimeout(() => { setDraft(null); setChecked(false); setConfirmation(''); setPhase('expired') }, Math.max(0, draft.expiresAt - Date.now()))
    return () => clearTimeout(timeout)
  }, [draft])

  function clear() {
    setConfirmation('')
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
    if (locked) Object.assign(args, prefill)
    if (commit && (!draft || !checked || !hasTarget || Date.now() >= draft.expiresAt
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
          body: JSON.stringify({ name: action.name, arguments: args, ticket: draft.ticket, challenge: draft.challenge,
            ...(retype ? { confirmation } : {}), confirmed: true }),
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
          if (!review.ok) throw new Error(review.status === 409 ? 'expired' : 'denied')
          const proof = await review.json()
          if (!proof.snapshot || proof.snapshot.tool !== action.name || typeof proof.challenge !== 'string'
            || proof.requestId !== prepared.requestId || !(prepared.expiresAt > Date.now())) throw new Error()
          original.current = args
          setDraft({ ...prepared, snapshot: proof.snapshot, challenge: proof.challenge })
        } else setOutput(prepared)
      }
      setPhase('idle')
    } catch (error) {
      const issue = error instanceof Error ? error.message : ''
      setPhase(commit ? 'unknown' : issue === 'stepup' || issue === 'expired' ? issue : 'denied')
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
        {Object.entries(action.fields).map(([name, field]) => locked && prefill[name]
          ? <p key={name}>{field.description} <code>{prefill[name]}</code></p>
          : <Field key={name} name={name} spec={field} initial={prefill[name]} />)}
        <button type="submit" className="btn btn-secondary" disabled={!!draft}>
          {action.effect === 'read' ? t('Načíst', 'Read') : t('Připravit ke kontrole', 'Prepare for review')}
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
    {retry && phase === 'expired' && <p role="alert">{t(
      'Zkontrolujte schválení a původní údaje. Žádost může čekat na rozhodnutí, být zamítnutá, použitá nebo po lhůtě. Další pokus se neodešle automaticky.',
      'Check the approval and original inputs. The request may still be pending, declined, consumed or expired. No automatic retry will run.',
    )}</p>}
    {!retry && phase === 'expired' && <p role="alert">{t('Kontrola již neplatí. Obnovte podklady.', 'Review expired or changed. Reload the evidence.')}</p>}
    {phase === 'unknown' && <p role="alert">{t('Výsledek není znám. Před dalším pokusem ověřte stav ve službě.', 'Outcome unknown. Reconcile with the service before another attempt.')}</p>}
    {retry && <p role="note">{t(
      'Pouze původní zadavatel. Počkejte na souhlas druhé osoby. Zadejte původní ID schválení a přesně stejný příkaz. Při nejasném výsledku nejprve ověřte stav ve zdrojové službě.',
      'Original maker only. Wait for a different person to approve. Enter the approval ID and the exact original command. If the result is uncertain, reconcile with the service first.',
    )}</p>}
    {action.name === 'admin.approvals.nativeReview' && <p role="note">{t(
      'Vyberte zdroj a zadejte ID návrhu. Každé rozhodnutí vyžaduje novou kontrolu podkladů jinou osobou.',
      'Choose a source and enter its proposal ID. Each decision requires a fresh evidence check by a different person.',
    )}</p>}
    {/Disposition$/.test(action.name) && <p role="note">{t(
      'Hlasujete o pozastaveném požadavku. Po schválení musí původní zadavatel znovu předložit stejný příkaz ve zdrojové službě.',
      'You are voting on a paused request. After approval, the original maker must resubmit the same command to the service.',
    )}</p>}
    {action.name === 'admin.approvals.delegationDecision' && <p role="note">{t(
      'Schválení ihned pozastaví, obnoví nebo odvolá delegaci. Ověřte ID, revizi a důvod návrhu. Vlastní návrh nemůžete schválit ani zamítnout.',
      'Approval immediately suspends, reinstates or revokes the delegation. Check the ID, revision and proposal reason. You cannot approve or reject your own proposal.',
    )}</p>}
    {action.name.endsWith('treasuryDecision') && <p role="note">{t(
      'Schválení může obchod okamžitě zaúčtovat. Před potvrzením ověřte částku, měnu, kurz a protistranu.',
      'Approval can book the deal immediately. Verify the amount, currency, rate and counterparty before confirming.',
    )}</p>}
    {order && <p role="note">{t(
      'Potvrzením uložíte nepodepsaný návrh. Po kontrole jinou osobou je potřeba podpis konkrétní platby. Ani jeden krok nepřevede peníze.',
      'Confirmation parks an unsigned order. A different person must check it before transaction signing. Neither step transfers funds.',
    )}</p>}
    {vote && <p role="note">{t(
      'Rozhodnutí se týká pouze této žádosti. Původní zadavatel musí příkaz znovu předložit službě včetně požadovaných podpisů.',
      'This vote covers one pending command only. The original maker must resubmit it to the service with all required signatures.',
    )}</p>}
    {payment && <p role="note">{t(
      'Kontrola návrhu. Odeslání platby vyžaduje samostatné schválení a podpis transakce.',
      'Draft review only. Sending funds requires independent approval and transaction signing.',
    )}</p>}
    {draft && <section>
      {payment && <h3>{t('Kontrola návrhu platby', 'Payment draft review')}</h3>}
      <h3>{t('Zkontrolujte přesný požadavek', 'Review the exact request')}</h3>
      <pre dir="ltr" style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere', maxHeight: 420, overflow: 'auto' }}>
        {JSON.stringify(draft.snapshot, null, 2)}
      </pre>
      {payment ? (
        <button type="button" className="btn btn-secondary" onClick={clear}>{t('Zavřít návrh', 'Close draft')}</button>
      ) : <>
        {retype && <label style={{ display: 'block', marginBlock: 12 }}>
          {retry ? t('Pro opětovné odeslání přepište ID schválení', 'Retype the approval ID to resubmit')
            : action.retypeEvidence ? t('Znovu zadejte přesný odkaz na dokument', 'Retype the exact document reference')
            : action.retype === 'packageHash' ? t('Znovu zadejte kontrolní součet balíčku', 'Retype the reviewed package hash')
            : action.retype === 'amount' ? t('Znovu zadejte přesnou částku včetně desetinných míst', 'Retype the exact amount, including decimal places')
            : t('Pro potvrzení znovu zadejte identifikátor cíle', 'Retype the target identifier to confirm')} ({retype})
          <input className="input" type="text" autoComplete="off" maxLength={128}
            value={confirmation} onChange={event => { setConfirmation(event.target.value); setChecked(false) }} />
        </label>}
        <label><input type="checkbox" checked={checked} onChange={event => setChecked(event.target.checked)} />
          {t('Ověřil jsem podklady, rozsah a dopad této operace.', 'I reviewed the evidence, scope and impact of this operation.')}</label>
        <div style={{ display: 'flex', gap: 12 }}>
          <button type="button" className="btn btn-primary" disabled={!checked || !hasTarget} onClick={() => run(true)}>
            {retry ? t('Jednou odeslat schválený příkaz', 'Submit approved command once')
                : order ? t('Uložit návrh ke schválení', 'Park order for approval')
                : action.effect === 'decide' ? t('Zaznamenat moje rozhodnutí', 'Record my decision') : t('Potvrdit odeslání', 'Confirm submission')}
          </button>
          <button type="button" className="btn btn-secondary" onClick={clear}>{t('Zrušit', 'Cancel')}</button>
        </div>
      </>}
    </section>}
    {retry && isObject(output) && output.state === 'accepted' && <p role="status">{t(
      'Služba příkaz přijala ke zpracování (202). Ověřte výsledek ve zdrojové službě. Příkaz znovu neposílejte.',
      'The service accepted the request for processing (202). Reconcile there before any further action.',
    )}</p>}
    {output !== null && <pre dir="ltr" style={{ whiteSpace: 'pre-wrap', maxHeight: 360, overflow: 'auto' }}>{JSON.stringify(output, null, 2)}</pre>}
    {choose && suggestions(action, output, tools).map(item =>
      <p key={item.name + item.binding}>
        <button type="button" className="btn btn-secondary" onClick={() => choose(item.name, item.fields)}>
          {item.fields.rail ? t('Vyplnit platební příkaz', 'Fill payment order') : t('Připravit rozhodnutí', 'Prepare decision')} · {item.name}
        </button> {item.binding}
      </p>)}
    <Link href={action.path} prefetch={false}>{t('Otevřít původní postup', 'Open native workflow')}</Link>
  </div>
}
