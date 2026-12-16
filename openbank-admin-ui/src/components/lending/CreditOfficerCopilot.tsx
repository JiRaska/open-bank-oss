// SPDX-License-Identifier: Apache-2.0
'use client'
import { useCallback, useEffect, useState } from 'react'
import { FileText, ShieldCheck, Sparkles } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'

type Capability = { available: boolean; mode: string | null; defaultModel: string | null; models: { id: string }[] }
type Brief = {
  id: string; modelId: string; feedback?: 'ACCEPT' | 'EDIT' | 'REJECT' | null
  feedbackHistory?: { id: string; action: 'ACCEPT' | 'EDIT' | 'REJECT'; actor: string; createdAt: string }[]
  brief: {
    summary: string; memo: string; customerExplanation: string
    facts: { text: string; pointer: string; value: string }[]
    openItems: { code: string; message: string; disposition: string }[]
    sources: { pointer: string; label: string; value: string }[]
    policy: { outcome: string; reasons: string[] }
  }
}
export function CreditOfficerCopilot({ applicationId }: { applicationId: string }) {
  return <CreditOfficerCopilotForApplication key={applicationId} applicationId={applicationId} />
}

function CreditOfficerCopilotForApplication({ applicationId }: { applicationId: string }) {
  const { t } = useLanguage()
  const [capability, setCapability] = useState<Capability | null>(null)
  const [brief, setBrief] = useState<Brief | null>(null)
  const [selected, setSelected] = useState<number | null>(null)
  const [memo, setMemo] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const load = useCallback(async (signal?: AbortSignal) => {
    const response = await fetch('/api/agent/credit-officer', { cache: 'no-store', signal }).catch(() => null)
    if (signal?.aborted) return
    if (response?.ok) setCapability(await response.json())
    else setCapability({ available: false, mode: null, defaultModel: null, models: [] })
    const latest = await fetch(`/api/agent/credit-officer?applicationId=${applicationId}`, { cache: 'no-store', signal }).catch(() => null)
    if (signal?.aborted) return
    if (latest?.ok) {
      const restored = await latest.json() as Brief
      if (signal?.aborted) return
      if (typeof restored?.brief?.memo !== 'string') {
        setError(t('Poslední brief se nepodařilo obnovit. Stále můžete vytvořit nový.', 'The latest brief could not be restored. You can still generate a new one.'))
        return
      }
      setBrief(restored); setMemo(restored.brief.memo); setSelected(null)
    } else if (latest && latest.status !== 404) setError(t('Poslední brief se nepodařilo obnovit. Stále můžete vytvořit nový.', 'The latest brief could not be restored. You can still generate a new one.'))
  }, [applicationId, t])
  useEffect(() => {
    const controller = new AbortController()
    void Promise.resolve().then(() => load(controller.signal))
    return () => controller.abort()
  }, [load])
  async function generate() {
    setBusy(true); setError(null)
    const response = await fetch('/api/agent/credit-officer', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'generate', applicationId }),
    }).catch(() => null)
    if (response?.ok) {
      const result = await response.json() as Brief
      setBrief(result); setMemo(result.brief.memo); setSelected(null)
    } else setError(response?.status === 503
      ? t('Model je dočasně nedostupný. Brief nebyl vytvořen.', 'The model is temporarily unavailable. No brief was created.')
      : t('Brief se nepodařilo vytvořit. Zkuste to znovu.', 'The brief could not be generated. Try again.'))
    setBusy(false)
  }
  async function feedback(action: 'ACCEPT' | 'EDIT' | 'REJECT') {
    if (!brief) return
    setBusy(true); setError(null)
    const response = await fetch('/api/agent/credit-officer', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'feedback', briefId: brief.id, feedback: action, ...(action === 'EDIT' ? { editedMemo: memo } : {}) }),
    }).catch(() => null)
    if (response?.ok) setBrief(await response.json())
    else setError(t('Zpětnou vazbu se nepodařilo uložit.', 'Feedback could not be saved.'))
    setBusy(false)
  }
  return <section className="card" style={{ padding: 16, marginBottom: 16 }} aria-labelledby="officer-copilot-title">
    <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 12 }}>
      <Sparkles size={18} aria-hidden="true" /><h2 id="officer-copilot-title" style={{ fontSize: 16, margin: 0 }}>{t('Copilot úvěrového pracovníka', 'Credit officer copilot')}</h2>
    </div>
    <p style={{ fontSize: 12, color: 'var(--text-secondary)' }}>{t('Pouze podpora návrhu. Nemůže schválit, zamítnout, nacenit ani přesunout žádost.', 'Draft support only. It cannot approve, decline, price or move an application.')}</p>
    {capability && !capability.available && <div data-testid="copilot-unavailable" role="status" style={{ fontSize: 13 }}>{t('Není dostupný žádný způsobilý model. Posouzení pracovníkem pokračuje bez AI.', 'No eligible model is available. Officer review continues without AI.')}</div>}
    {capability?.available && <button type="button" className="btn btn-secondary" onClick={() => void generate()} disabled={busy}>{busy ? t('Pracuji…', 'Working…') : t('Vytvořit brief', 'Generate brief')}</button>}
    {error && <div role="alert" style={{ color: 'var(--danger)', fontSize: 13, marginTop: 12 }}>{error}</div>}
    {brief && <div style={{ marginTop: 16, display: 'grid', gap: 14 }}>
      <div><strong>{brief.brief.summary}</strong><div style={{ fontSize: 11, color: 'var(--text-tertiary)', marginTop: 4 }}>{t('Model', 'Model')}: {brief.modelId} · {t('vychází z neměnného dossieru', 'grounded in the immutable dossier')}</div></div>
      <div><h3 style={{ fontSize: 13 }}>{t('Citovaná fakta', 'Cited facts')}</h3>{brief.brief.facts.map((fact, index) => <button type="button" key={`${fact.pointer}-${index}`} onClick={() => setSelected(index)} style={{ display: 'block', textAlign: 'left', border: 0, background: 'none', color: 'var(--accent)', padding: '4px 0' }}>{fact.text}</button>)}
        {selected !== null && brief.brief.facts[selected] && <div data-testid="citation-detail" style={{ padding: 10, background: 'var(--surface-secondary)', fontSize: 12 }}><code>{brief.brief.facts[selected].pointer}</code><div>{brief.brief.facts[selected].value}</div></div>}</div>
      <div data-testid="engine-policy" style={{ fontSize: 13 }}><ShieldCheck size={15} aria-hidden="true" /> {t('Politika enginu (jen ke čtení)', 'Engine policy (read-only)')}: <strong>{brief.brief.policy.outcome}</strong>{brief.brief.policy.reasons.length > 0 && ` · ${brief.brief.policy.reasons.join(', ')}`}</div>
      {brief.brief.openItems.length > 0 && <ul>{brief.brief.openItems.map(item => <li key={item.code} style={{ fontSize: 13 }}>{item.message} <strong>{item.disposition}</strong></li>)}</ul>}
      <label htmlFor="officer-memo" style={{ fontSize: 12, fontWeight: 600 }}>{t('Poznámka pracovníka', 'Officer memo')}</label>
      <textarea id="officer-memo" aria-label={t('Poznámka pracovníka', 'Officer memo')} value={memo} onChange={e => setMemo(e.target.value)} maxLength={12000} rows={6} />
      <div><h3 style={{ fontSize: 13 }}>{t('Návrh vysvětlení pro klienta', 'Draft customer explanation')}</h3><p style={{ fontSize: 13 }}>{brief.brief.customerExplanation}</p></div>
      <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
        <button type="button" className="btn btn-secondary" onClick={() => void feedback('ACCEPT')} disabled={busy}>{t('Přijmout brief', 'Accept brief')}</button>
        <button type="button" className="btn btn-secondary" onClick={() => void feedback('EDIT')} disabled={busy || !memo.trim()}>{t('Uložit úpravu', 'Save edit')}</button>
        <button type="button" className="btn btn-secondary" onClick={() => void feedback('REJECT')} disabled={busy}>{t('Odmítnout brief', 'Reject brief')}</button>
      </div>
      {brief.feedback && <div role="status" style={{ fontSize: 12 }}><FileText size={14} aria-hidden="true" /> {t('Zpětná vazba uložena', 'Feedback saved')}: {brief.feedback}</div>}
      {brief.feedbackHistory && brief.feedbackHistory.length > 0 && <div data-testid="feedback-history" style={{ fontSize: 12 }}>
        <h3 style={{ fontSize: 13 }}>{t('Historie zpětné vazby', 'Feedback history')}</h3>
        <ul>{brief.feedbackHistory.map(item => <li key={item.id}>{item.createdAt} · {item.actor} · {item.action}</li>)}</ul>
      </div>}
    </div>}
  </section>
}
