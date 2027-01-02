// SPDX-License-Identifier: Apache-2.0
'use client'

import { useEffect, useRef, useState, type FormEvent } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'

// Reviewed staff reads in McpToolRegistry. The server independently reauthorizes tools/call.
const reads = new Set([
  'list_accounts', 'get_balance', 'list_transactions', 'list_consents', 'get_statement',
  'get_payment_confirmation', 'count_marketing_consents', 'markets.list_grants',
  'markets.get_grant', 'markets.simulate_admission',
])

interface Field {
  type: 'string' | 'integer'
  description?: string
  minimum?: number
  maximum?: number
}

export interface OperatorTool {
  name: string
  description?: string
  annotations?: { readOnlyHint?: boolean, destructiveHint?: boolean }
  inputSchema?: { type: string, properties?: Record<string, Field>, required?: string[] }
}

export function canQuery(tool: OperatorTool) {
  const schema = tool.inputSchema
  if (!reads.has(tool.name) || tool.annotations?.readOnlyHint !== true || tool.annotations.destructiveHint
    || schema?.type !== 'object' || !schema.properties || Array.isArray(schema.properties)
    || typeof schema.properties !== 'object') return false
  const fields = Object.keys(schema.properties)
  return fields.every(name => {
    const field = schema.properties?.[name]
    return /^[a-zA-Z][\w.-]*$/.test(name) && (field?.type === 'string' || field?.type === 'integer')
      && (field.description === undefined || typeof field.description === 'string')
      && (field.minimum === undefined || Number.isSafeInteger(field.minimum))
      && (field.maximum === undefined || Number.isSafeInteger(field.maximum))
  }) && (schema.required === undefined || (Array.isArray(schema.required)
    && schema.required.every(name => fields.includes(name))))
}

export function OperatorQuery({ tool }: { tool: OperatorTool }) {
  const { t } = useLanguage()
  const pending = useRef<AbortController | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [result, setResult] = useState('')
  const fields = Object.entries(tool.inputSchema?.properties ?? {})
  useEffect(() => () => pending.current?.abort(), [])

  async function run(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (pending.current || !canQuery(tool)) return
    setResult('')
    setError('')
    const data = new FormData(event.currentTarget)
    const args: Record<string, string | number> = {}
    for (const [name, field] of fields) {
      const value = String(data.get(name) ?? '').trim()
      if (!value && !tool.inputSchema?.required?.includes(name)) continue
      const number = Number(value)
      if (!value || (field.type === 'integer' && (!Number.isSafeInteger(number)
        || number < (field.minimum ?? Number.MIN_SAFE_INTEGER) || number > (field.maximum ?? Number.MAX_SAFE_INTEGER)))) {
        setError(t('Zkontrolujte hodnotu pole', 'Check the field') + ' ' + name)
        return
      }
      args[name] = field.type === 'integer' ? number : value
    }

    const controller = new AbortController()
    pending.current = controller
    setLoading(true)
    const timeout = setTimeout(() => controller.abort(), 15000)
    try {
      const response = await fetch('/api/agent/obo-mcp', {
        method: 'POST', cache: 'no-store', signal: controller.signal,
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/call', params: { name: tool.name, arguments: args } }),
      })
      if (!response.ok) throw new Error()
      const rpc = await response.json()
      const content = rpc?.result?.content
      if (rpc?.jsonrpc !== '2.0' || rpc.id !== 2 || rpc.error || rpc.result?.isError
        || !Array.isArray(content) || !content.length
        || content.some(item => item?.type !== 'text' || typeof item.text !== 'string')) throw new Error()
      setResult(content.map(item => item.text).join('\n'))
    } catch {
      setError(t('Dotaz se nezdařil. Ověřte vstupy a oprávnění.', 'Query failed. Check your inputs and permissions.'))
    } finally {
      clearTimeout(timeout)
      pending.current = null
      setLoading(false)
    }
  }

  return <form autoComplete="off" onSubmit={run} onChange={() => { setResult(''); setError('') }}>
    <h3>{tool.name}</h3>
    {typeof tool.description === 'string' && <p>{tool.description}</p>}
    <fieldset disabled={loading}>
      {fields.map(([name, field]) => <label key={name} style={{ display: 'block', marginBottom: 8 }}>
        {name}{tool.inputSchema?.required?.includes(name) && ' *'}
        <input name={name} required={tool.inputSchema?.required?.includes(name)}
          type={field.type === 'integer' ? 'number' : 'text'} min={field.minimum} max={field.maximum} />
        {field.description && <small>{field.description}</small>}
      </label>)}
      <button className="btn btn-primary" type="submit">
        {loading ? t('Načítám…', 'Loading…') : t('Spustit dotaz pod mou identitou', 'Run query under my identity')}
      </button>
    </fieldset>
    {error && <p role="alert">{error}</p>}
    {result && <pre style={{ maxHeight: 320, overflow: 'auto', whiteSpace: 'pre-wrap' }}>{result}</pre>}
  </form>
}
