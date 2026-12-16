// SPDX-License-Identifier: Apache-2.0

'use client'

import Link from 'next/link'
import { useEffect, useState } from 'react'
import { z } from 'zod'
import { Activity, RefreshCw } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { EmptyState, LoadingState, PageHeader, StatusBadge, type Tone } from '@/components/ui'
import { DataUnavailable, type UnavailableKind } from '@/components/feedback/DataUnavailable'
import { classifyBffFailure } from '@/lib/services/bff'

const timestamp = z.iso.datetime({ offset: true })
const runs = z.array(z.object({
  mailbox: z.string(),
  runKind: z.enum(['POLL', 'RECONCILE']).optional(),
  windowFrom: timestamp,
  windowThrough: timestamp,
  startedAt: timestamp,
  discoveredAt: timestamp.nullable(),
  status: z.enum(['RUNNING', 'COMPLETE', 'INCOMPLETE', 'DISCOVERY_FAILED', 'INTERRUPTED']),
  failureKind: z.enum(['AUTH', 'TRANSPORT', 'PROTOCOL', 'STORAGE', 'SATURATED', 'LEASE_LOST']).nullish(),
  discoveredCount: z.number().int().nonnegative(),
  importedCount: z.number().int().nonnegative(),
  pendingCount: z.number().int().nonnegative().nullable(),
}))

const tones: Record<z.infer<typeof runs>[number]['status'], Tone> = {
  RUNNING: 'info',
  COMPLETE: 'success',
  INCOMPLETE: 'warning',
  DISCOVERY_FAILED: 'danger',
  INTERRUPTED: 'warning',
}

export default function DataMailboxes() {
  const { t, language } = useLanguage()
  const [data, setData] = useState<z.infer<typeof runs> | null>(null)
  const [failure, setFailure] = useState<UnavailableKind | null>(null)
  const [refresh, setRefresh] = useState(0)
  useEffect(() => {
    const controller = new AbortController()

    async function load() {
      try {
        const response = await fetch('/api/legal-inbox/isds-runs', { cache: 'no-store', signal: controller.signal })
        if (!response.ok) {
          const kind = await classifyBffFailure(response)
          if (!controller.signal.aborted) setFailure(kind)
          return
        }
        const result = runs.parse(await response.json())
        if (!controller.signal.aborted) setData(result)
      } catch {
        if (!controller.signal.aborted) setFailure('error')
      }
    }

    void load()
    return () => controller.abort()
  }, [refresh])

  const date = (value: string) => new Date(value).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')
  const statuses = {
    RUNNING: t('Probíhá', 'Running'),
    COMPLETE: t('Dokončeno', 'Complete'),
    INCOMPLETE: t('Zprávy čekají na import', 'Messages pending import'),
    DISCOVERY_FAILED: t('Seznam se nepodařilo načíst', 'Could not list messages'),
    INTERRUPTED: t('Přerušeno', 'Interrupted'),
  }
  const failures = {
    AUTH: t('Přihlášení do ISDS selhalo', 'ISDS authentication failed'),
    TRANSPORT: t('Spojení s ISDS selhalo', 'Could not connect to ISDS'),
    PROTOCOL: t('Neočekávaná odpověď ISDS', 'Unexpected ISDS response'),
    STORAGE: t('Uložení selhalo', 'Storage failed'),
    SATURATED: t('Kapacita importu vyčerpána', 'Import capacity reached'),
    LEASE_LOST: t('Běh převzal jiný proces', 'Polling lock lost'),
  }

  return <>
    <PageHeader
      title={t('Datové schránky', 'Data mailboxes')}
      subtitle={t('Sledujte stahování zpráv z ISDS a ověřte, které běhy čekají na dokončení.', 'Track message imports from ISDS and see which runs need attention.')}
      icon={<Activity aria-hidden="true" size={23} />}
      actions={<div className="flex flex-wrap gap-2">
        <Link className="btn btn-ghost" href="/legal-process/inbox">{t('Doručené zprávy', 'Legal inbox')}</Link>
        <button className="btn btn-secondary" disabled={!data && !failure} onClick={() => {
          setData(null)
          setFailure(null)
          setRefresh(value => value + 1)
        }}><RefreshCw size={16} aria-hidden="true" />{t('Obnovit historii', 'Refresh history')}</button>
      </div>}
    />
    <section className="card overflow-hidden" aria-labelledby="mailbox-history">
      <div className="p-4 sm:px-6">
        <h2 id="mailbox-history" className="text-base font-semibold">{t('Historie vyčítání ISDS', 'ISDS polling history')}</h2>
      </div>
      {failure && <DataUnavailable kind={failure} service="ISDS" lang={language} dense
        title={failure === 'unauthorized' ? t('Přístup k historii schránek byl odepřen', 'Access to mailbox history was denied') : t('Historii se nepodařilo načíst', 'Could not load polling history')}
        detail={failure === 'unauthorized'
          ? t('Ověřte přihlášení a oprávnění k datové schránce.', 'Check your session and mailbox access.')
          : t('Zkuste obnovit historii za chvíli.', 'Try refreshing the history in a moment.')}
      />}
      {!failure && data === null && <LoadingState label={t('Načítání…', 'Loading…')} />}
      {data?.length === 0 && <EmptyState title={t('Žádné zaznamenané běhy', 'No recorded runs')} />}
      {!!data?.length && <div className="overflow-x-auto">
        <table className="data-table">
          <thead><tr>
            <th scope="col">{t('Schránka', 'Mailbox')}</th><th scope="col">{t('Spuštěno', 'Started')}</th>
            <th scope="col">{t('Stav', 'Status')}</th><th scope="col">{t('Okno vyčítání', 'Scan window')}</th>
            <th scope="col">{t('Nalezeno', 'Discovered')}</th><th scope="col">{t('Importováno', 'Imported')}</th>
            <th scope="col">{t('Čekalo po běhu', 'Pending after run')}</th>
          </tr></thead>
          <tbody>{data.map(run => <tr key={run.mailbox + run.startedAt + run.runKind}>
            <td><span className="font-semibold">{run.mailbox}</span>
              {run.runKind && <span className="block text-xs tone-text-neutral">{run.runKind === 'RECONCILE' ? t('Kontrolní běh', 'Reconciliation') : t('Pravidelný běh', 'Scheduled poll')}</span>}
            </td>
            <td><time dateTime={run.startedAt}>{date(run.startedAt)}</time></td>
            <td><StatusBadge status={run.status} label={statuses[run.status]} tone={tones[run.status]} withDot />
              {run.failureKind && <span className="mt-1 block text-xs tone-text-neutral">{failures[run.failureKind]}</span>}
            </td>
            <td><div>{date(run.windowFrom)} – {date(run.windowThrough)}</div>
              <span className="text-xs tone-text-neutral">{run.discoveredAt ? t('Seznam uložen', 'Discovery saved') : t('Bez potvrzení seznamu', 'Discovery not confirmed')}</span>
            </td>
            <td>{run.discoveredAt ? run.discoveredCount : '–'}</td>
            <td>{run.importedCount}</td><td>{run.pendingCount ?? '–'}</td>
          </tr>)}</tbody>
        </table>
      </div>}
    </section>
  </>
}
