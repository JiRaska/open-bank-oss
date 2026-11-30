// SPDX-License-Identifier: Apache-2.0
'use client'

import { useEffect, useState } from 'react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import type { ReadVerification } from '@/lib/observability/mcp-read-verification'

export function McpReadVerification() {
  const { t, language } = useLanguage()
  const [data, setData] = useState<ReadVerification | null>(null)
  const [loading, setLoading] = useState(true)
  useEffect(() => {
    const controller = new AbortController()
    async function load() {
      try {
        const res = await fetch('/api/delegations/mcp-channel/verification', { signal: controller.signal, cache: 'no-store' })
        if (res.ok) {
          const result = await res.json()
          if (result?.inputs && !controller.signal.aborted) setData(result)
        }
      } catch {
        // A failed read leaves the measurements unknown.
      } finally {
        if (!controller.signal.aborted) setLoading(false)
      }
    }
    void load()
    return () => controller.abort()
  }, [])

  const unknown = t('Nezjištěno', 'Unknown')
  const schedule = { enabled: t('Zapnuto', 'Enabled'), paused: t('Pozastaveno', 'Paused'), unknown }
  const outcome = {
    succeeded: t('Proběhlo úspěšně', 'Passed'),
    failed: t('Selhalo', 'Failed'),
    'no-success-recorded': t('Žádný doložený úspěch', 'No verified success'), unknown,
  }
  const namedInputs = {
    identity: t('Testovací identita', 'Test identity'),
    trust: t('Důvěra mezi službami', 'Service trust'),
    realm: t('Přihlašovací prostředí', 'Sign-in configuration'),
  }
  const readiness = { ready: t('Připraveno', 'Ready'), pending: t('Nepřipraveno', 'Not ready'), unknown }
  return (
    <section className="card space-y-3 p-4" aria-labelledby="mcp-read-verification">
      <h2 className="text-sm font-semibold" id="mcp-read-verification">
        {t('Pravidelný test zůstatku', 'Scheduled balance check')}
      </h2>
      <p className="text-sm text-muted-foreground">{t(
        'Test načte zůstatek a ověří odvolání přístupu. Výsledek vychází z uchovaných běhů tohoto testu.',
        'The test reads a balance and checks that revoking access takes effect. Results come from retained runs of this check.',
      )}</p>
      {loading ? <p>{t('Načítám…', 'Loading…')}</p> : !data ? (
        <p>{t('Stav testu se nepodařilo načíst.', 'The check status could not be loaded.')}</p>
      ) : (
        <dl className="grid gap-3 text-sm sm:grid-cols-2 lg:grid-cols-3">
          <div><dt>{t('Plánování', 'Schedule')}</dt><dd className="font-medium">{schedule[data.schedule]}</dd></div>
          <div><dt>{t('Poslední zaznamenaný výsledek', 'Latest recorded outcome')}</dt><dd className="font-medium">{outcome[data.run]}</dd></div>
          {data.lastSuccess && <div>
            <dt>{t('Poslední úspěch', 'Last success')}</dt>
            <dd><time dateTime={data.lastSuccess}>{new Date(data.lastSuccess).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB', { timeZone: 'UTC' })} UTC</time></dd>
          </div>}
          {(Object.keys(namedInputs) as (keyof typeof namedInputs)[]).map(key => (
            <div key={key}><dt>{namedInputs[key]}</dt><dd className="font-medium">{readiness[data.inputs[key]]}</dd></div>
          ))}
        </dl>
      )}
    </section>
  )
}
