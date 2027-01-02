// SPDX-License-Identifier: Apache-2.0
'use client'

import Link from 'next/link'
import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useOperatorScope } from '@/lib/agent/useOperatorScope'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { recordTools } from '@/lib/navigation/operatorMcp'
import { workflowTools } from '@/lib/agent/operatorWorkflows'

type Destination = { nameCs: string; nameEn: string; destination: string }
type Field = { type: string; enum?: readonly string[] }
type Tool = { name: string; inputSchema: { properties: Record<string, Field>; required?: readonly string[] } }

export function OperatorNavigation() {
  const scope = useOperatorScope()
  if (!scope) return null
  const { key, roles } = scope
  return <NavigationForm key={key} tools={[...recordTools(roles), ...workflowTools(roles)]} />
}

function NavigationForm({ tools }: { tools: Tool[] }) {
  const { t } = useLanguage()
  const [name, setName] = useState('admin.ui.search')
  const labels: Record<string, string> = {
    'admin.aml.queue': t('Fronta AML', 'AML queue'),
    'admin.aml.case': t('Případ AML', 'AML case'),
    'admin.disputes.queue': t('Fronta sporů', 'Disputes queue'),
    'admin.ui.record': t('Detail záznamu', 'Record detail'),
    'admin.accounts.queue': t('Seznam účtů', 'Account queue'),
    'admin.transactions.queue': t('Seznam transakcí', 'Transaction queue'),
    type: t('Typ', 'Type'),
    'admin.reference.open': t('Dokument nebo pracovní prostor', 'Document or workspace'),
    'admin.review.open': t('Otevřít k přezkoumání', 'Open for review'),
    area: t('Oblast přezkoumání', 'Review area'),
    entity: t('Typ záznamu', 'Record type'),
    id: name === 'admin.ui.record' ? t('ID záznamu', 'Record ID') : t('ID případu', 'Case ID'),
    status: t('Stav', 'Status'),
    riskLevel: t('Úroveň rizika', 'Risk level'),
    unassigned: t('Bez řešitele', 'Unassigned'),
    oldestFirst: t('Od nejstaršího', 'Oldest first'),
    breached: t('Po lhůtě SLA', 'SLA breached'),
  }
  const [nextOffset, setNextOffset] = useState<number | null>(null)
  const [choices, setChoices] = useState<Destination[]>([])
  const [link, setLink] = useState<{ href: string; title: string } | null>(null)
  const [status, setStatus] = useState<'idle' | 'pending' | 'empty' | 'failed'>('idle')
  const pending = useRef<AbortController | null>(null)
  useEffect(() => () => pending.current?.abort(), [])
  const schema = tools.find(tool => tool.name === name)?.inputSchema

  function clear() {
    setLink(null)
    setChoices([])
    setNextOffset(null)
    setStatus('idle')
  }

  async function call(tool: string, args: Record<string, unknown>) {
    if (pending.current) return
    const controller = new AbortController()
    pending.current = controller
    clear()
    setStatus('pending')
    const timeout = setTimeout(() => controller.abort(), 15000)
    try {
      const response = await fetch('/api/agent/admin-mcp', {
        method: 'POST', cache: 'no-store', signal: controller.signal,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: tool, arguments: args } }),
      })
      if (!response.ok) throw new Error()
      const rpc = await response.json()
      const data = rpc?.result?.structuredContent
      if (rpc?.id !== 1 || rpc.jsonrpc !== '2.0' || rpc.error || !data) throw new Error()
      if (tool === 'admin.ui.search' || tool === 'admin.ui.pages') {
        if (!Array.isArray(data.destinations)) throw new Error()
        setChoices(data.destinations)
        if (tool === 'admin.ui.pages' && Number.isSafeInteger(data.nextOffset)) setNextOffset(data.nextOffset)
        setStatus(data.destinations.length ? 'idle' : 'empty')
      } else {
        if (typeof data.href !== 'string' || !/^\/[a-zA-Z0-9_-]/.test(data.href)
          || new URL(data.href, window.location.origin).origin !== window.location.origin) throw new Error()
        setLink({ href: data.href, title: t(data.nameCs, data.nameEn) })
        setStatus('idle')
      }
    } catch {
      setStatus('failed')
    } finally {
      clearTimeout(timeout)
      pending.current = null
    }
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const args: Record<string, unknown> = {}
    for (const [field, value] of new FormData(event.currentTarget)) {
      if (value) args[field] = schema?.properties[field]?.type === 'boolean' ? true : value
    }
    void call(name, args)
  }

  return <section className="card" style={{ padding: 16, marginBottom: 20 }}>
    <h2>{t('Navigace operátora', 'Operator navigation')} · MCP</h2>
    <form onSubmit={submit} onChange={clear}>
      <fieldset disabled={status === 'pending'} style={{ display: 'flex', flexWrap: 'wrap', gap: 12, border: 0 }}>
        <label>{t('Akce', 'Action')}
          <select value={name} onChange={event => setName(event.target.value)}>
            <option value="admin.ui.search">{t('Najít stránku', 'Find page')}</option>
            {tools.map(tool => <option key={tool.name} value={tool.name}>{labels[tool.name] ?? tool.name}</option>)}
          </select>
        </label>
        {schema ? Object.entries(schema.properties).map(([field, spec]) => (
          <label key={name + field}>{labels[field] ?? field}
            {spec.enum
              ? <select name={field} required={schema.required?.includes(field)}>
                  <option value="">{t('Vyberte', 'Select')}</option>
                  {spec.enum.map(value => <option key={value} value={value}>{value}</option>)}
                </select>
              : <input name={field} type={spec.type === 'boolean' ? 'checkbox' : 'text'} required={schema.required?.includes(field)} />}
          </label>
        )) : <label>{t('Název stránky', 'Page name')}
          <input type="search" name="query" maxLength={100} required />
        </label>}
        <button type="submit" className="btn btn-secondary">
          {schema ? t('Připravit odkaz', 'Prepare link') : t('Hledat', 'Search')}
        </button>
        {!schema && <button className="btn btn-secondary" type="button" onClick={() => call('admin.ui.pages', {})}>
          {t('Procházet stránky', 'Browse pages')}
        </button>}
      </fieldset>
    </form>
    <div role="status">
      {status === 'pending' && t('Načítám…', 'Loading…')}
      {status === 'empty' && t('Žádné výsledky.', 'No results.')}
      {status === 'failed' && t('Akce není dostupná. Ověřte vstupy a oprávnění.', 'Action unavailable. Check inputs and permissions.')}
    </div>
    {choices.length > 0 && <ul>
      {choices.map(item => <li key={item.destination}>
        <button type="button" className="btn btn-secondary" onClick={() => call('admin.ui.navigate', { destination: item.destination })}>
          {t(item.nameCs, item.nameEn)}
        </button>
      </li>)}
    </ul>}
    {nextOffset !== null && <button type="button" className="btn btn-secondary"
      onClick={() => call('admin.ui.pages', { offset: nextOffset })}>{t('Další stránky', 'Next pages')}</button>}
    {link && <Link prefetch={false} className="btn btn-primary" href={link.href}>{link.title}</Link>}
  </section>
}
