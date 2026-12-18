// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useLanguage } from '@/lib/i18n/LanguageContext'
import { buildFinrepForm, formatAmount, parseFinrepPackage, parseStatutoryArtefact } from './reportForms'

const cellStyle = { border: '1px solid #999', padding: '3px 8px' } as const
const numStyle = { ...cellStyle, textAlign: 'right' as const, fontVariantNumeric: 'tabular-nums' as const, whiteSpace: 'nowrap' as const }

/** Renders the attested artefact text as the filed report. Shows only what the bytes contain. */
export function ReportFormView({ source, text }: { source: 'finrep' | 'statutory'; text: string }) {
  const { t } = useLanguage()
  if (source === 'statutory') return <StatutoryTable text={text} />
  const pkg = parseFinrepPackage(text)
  if (!pkg) return <p role="alert">{t('Balíček nelze přečíst jako šablonu FINREP.', 'The package cannot be read as a FINREP template.')}</p>
  const form = buildFinrepForm(pkg)
  return (
    <section aria-label={t('Šablona výkazu', 'Report template')} className="report-form">
      <h3 style={{ margin: '8px 0' }}>{form.layout?.title ?? pkg.templateId}</h3>
      <p style={{ fontSize: 12, margin: '0 0 8px' }}>
        {t('Období', 'Period')} {pkg.period} · {t('revize', 'revision')} {pkg.revision} · Framework {pkg.framework} · DPM {pkg.dpm} · {t('taxonomie', 'taxonomy')} {pkg.taxonomy}
      </p>
      {form.layout && (
        <table style={{ borderCollapse: 'collapse', fontSize: 13 }}>
          <thead>
            <tr>
              <th style={cellStyle} />
              <th style={cellStyle}>{t('Řádek', 'Row')}</th>
              {form.layout.columns.map(c => <th key={c.code} style={cellStyle}>{c.label}<br /><code>{c.code}</code></th>)}
            </tr>
          </thead>
          <tbody>
            {form.rows.map(row => (
              <tr key={row.code} style={row.total ? { fontWeight: 600 } : undefined}>
                <td style={{ ...cellStyle, paddingLeft: 8 + row.indent * 18 }}>{row.label}</td>
                <td style={cellStyle}><code>{row.code}</code></td>
                {row.values.map((cell, i) => cell
                  ? <td key={i} style={numStyle}>{formatAmount(cell.value)} {cell.currency}</td>
                  : <td key={i} style={{ ...cellStyle, background: '#e6e6e6' }} title={t('Nevykázáno', 'Not reported')} />)}
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {form.unplaced.length > 0 && (
        <div role="note" style={{ marginTop: 8 }}>
          <strong>{form.layout
            ? t('Buňky mimo známé rozložení šablony (podány, zobrazeny bez popisu):', 'Cells outside the known template layout (filed, shown without a label):')
            : t('Rozložení této šablony není k dispozici; podané buňky:', 'No layout is available for this template; filed cells:')}</strong>
          <ul>{form.unplaced.map(c => <li key={`${c.row}|${c.col}|${c.currency}`}><code>{c.row}/{c.col}</code>: {formatAmount(c.value)} {c.currency}</li>)}</ul>
        </div>
      )}
      <button type="button" onClick={() => window.print()} style={{ marginTop: 8 }}>{t('Tisk / PDF', 'Print / PDF')}</button>
    </section>
  )
}

function StatutoryTable({ text }: { text: string }) {
  const { t } = useLanguage()
  const view = parseStatutoryArtefact(text)
  return (
    <section aria-label={t('Obsah výkazu', 'Return content')} className="report-form">
      <p style={{ fontSize: 12 }}>
        {t('Výkaz se podává jako data, nikoli jako tiskopis; zobrazeno jako tabulka ukazatelů.',
          'This return is filed as data, not as a printed form; shown as a datapoint table.')}
      </p>
      <dl style={{ display: 'grid', gridTemplateColumns: 'max-content 1fr', gap: '2px 12px', fontSize: 13 }}>
        {view.header.map(([k, v]) => [<dt key={`k${k}`}>{k}</dt>, <dd key={`v${k}`} style={{ margin: 0 }}><code>{v}</code></dd>])}
      </dl>
      <table style={{ borderCollapse: 'collapse', fontSize: 13, marginTop: 8 }}>
        <thead><tr><th style={cellStyle}>{t('Ukazatel', 'Datapoint')}</th><th style={cellStyle}>{t('Hodnota', 'Value')}</th></tr></thead>
        <tbody>{view.datapoints.map(([k, v]) => (
          <tr key={k}><td style={cellStyle}><code>{k}</code></td><td style={numStyle}>{formatAmount(v)}</td></tr>
        ))}</tbody>
      </table>
      {view.other.length > 0 && (
        <details style={{ marginTop: 8 }}>
          <summary>{t('Řádky výkazu', 'Return lines')} ({view.other.length})</summary>
          <pre style={{ fontSize: 12, whiteSpace: 'pre-wrap' }}>{view.other.join('\n')}</pre>
        </details>
      )}
      <button type="button" onClick={() => window.print()} style={{ marginTop: 8 }}>{t('Tisk / PDF', 'Print / PDF')}</button>
    </section>
  )
}
