// SPDX-License-Identifier: Apache-2.0
'use client'

import { useEffect, useRef, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'

// ADR-0224 D6. Discovery only. Never pass these names to the agent-service executor.
export function OperatorToolCatalog() {
  const { t } = useLanguage()
  const pending = useRef<AbortController | null>(null)
  const [state, setState] = useState<'idle' | 'loading' | 'disabled' | 'failed' | string[]>('idle')
  const [query, setQuery] = useState('')
  useEffect(() => () => pending.current?.abort(), [])

  async function discover() {
    if (pending.current) return
    const controller = new AbortController()
    pending.current = controller
    setState('loading')
    setQuery('')
    const timeout = setTimeout(() => controller.abort(), 15000)
    try {
      const response = await fetch('/api/agent/obo-mcp', {
        method: 'POST', cache: 'no-store', signal: controller.signal,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list', params: {} }),
      })
      if (response.status === 404) return setState('disabled')
      if (!response.ok) throw new Error()
      const rpc = await response.json()
      const tools = rpc?.result?.tools
      if (rpc?.jsonrpc !== '2.0' || rpc.id !== 1 || rpc.error || !Array.isArray(tools)
        || tools.some(tool => typeof tool?.name !== 'string' || !tool.name.trim())) throw new Error()
      setState(tools.map(tool => tool.name).sort())
    } catch {
      setState('failed')
    } finally {
      clearTimeout(timeout)
      pending.current = null
    }
  }

  const matches = Array.isArray(state) ? state.filter(name => name.toLowerCase().includes(query.trim().toLowerCase())) : []
  return <section className="card" style={{ padding: 16, marginBottom: 20 }}>
    <h2>{t('Nástroje operátora', 'Operator tools')} · MCP</h2>
    <p>{t('Načte seznam pod vaší identitou. Nástroje se nespustí.', 'List tools under your identity. No tools will run.')}</p>
    <button type="button" className="btn btn-secondary" disabled={state === 'loading'} onClick={discover}>
      {state === 'loading' ? t('Načítám…', 'Loading…') : t('Načíst nástroje operátora', 'Load operator tools')}
    </button>
    <div role="status">
      {state === 'disabled' && t('Kanál operátora není dostupný.', 'Operator channel unavailable.')}
      {state === 'failed' && t('Seznam nelze načíst.', 'Could not load tools.')}
      {Array.isArray(state) && (state.length === 0
        ? t('Server nevrátil žádné nástroje.', 'The server returned no tools.')
        : <span>{matches.length} / {state.length}</span>)}
    </div>
    {Array.isArray(state) && state.length > 0 && <>
      <label>{t('Hledat v nástrojích operátora', 'Filter operator tools')}
        <input type="search" value={query} onChange={event => setQuery(event.target.value)} />
      </label>
      <ul style={{ maxHeight: 240, overflow: 'auto' }}>
        {matches.map(name => <li key={name}><code>{name}</code></li>)}
      </ul>
    </>}
  </section>
}
