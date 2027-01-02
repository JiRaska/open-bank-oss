// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { render, screen } from '@testing-library/react'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { ReportFormView } from '@/components/regulatory/ReportFormView'
import {
  buildFinrepForm, FINREP_LAYOUTS, formatAmount, parseFinrepPackage, parseStatutoryArtefact,
} from '@/components/regulatory/reportForms'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

const PACKAGE = [
  'manifest=F01.01|2026-09-30|1|4.2|4.2|4.2',
  'r0010|c0010|CZK=1500.25',
  'r0380|c0010|CZK=987654321.5',
  'r9999|c0010|CZK=7',
  '',
].join('\n')

describe('FINREP template form', () => {
  it('parses the frozen package verbatim', () => {
    const pkg = parseFinrepPackage(PACKAGE)
    expect(pkg?.templateId).toBe('F01.01')
    expect(pkg?.cells).toEqual([
      { row: 'r0010', col: 'c0010', currency: 'CZK', value: '1500.25' },
      { row: 'r0380', col: 'c0010', currency: 'CZK', value: '987654321.5' },
      { row: 'r9999', col: 'c0010', currency: 'CZK', value: '7' },
    ])
  })

  it('rejects a document that is not a package instead of guessing', () => {
    expect(parseFinrepPackage('hello')).toBeNull()
    expect(parseFinrepPackage('manifest=F01.01|2026-09-30|1|4.2|4.2|4.2\ngarbage\n')).toBeNull()
  })

  it('places cells by row and column and never drops a cell the layout does not know', () => {
    const form = buildFinrepForm(parseFinrepPackage(PACKAGE)!)
    expect(form.rows.find(r => r.code === 'r0380')?.values[0]?.value).toBe('987654321.5')
    expect(form.rows.find(r => r.code === 'r0020')?.values[0]).toBeNull()
    expect(form.unplaced).toEqual([{ row: 'r9999', col: 'c0010', currency: 'CZK', value: '7' }])
  })

  it('lists every cell when the template has no layout', () => {
    const form = buildFinrepForm(parseFinrepPackage(PACKAGE.replace('F01.01', 'F99.99'))!)
    expect(form.layout).toBeNull()
    expect(form.unplaced).toHaveLength(3)
  })

  it('has a layout with unique row codes for every template finrep submits', () => {
    for (const id of ['F01.01', 'F01.02', 'F01.03', 'F02.00', 'F12.01', 'F12.02', 'F18.00', 'F19.00']) {
      const codes = FINREP_LAYOUTS[id].rows.map(r => r.code)
      expect(new Set(codes).size).toBe(codes.length)
    }
  })

  it('has a column for every F 18.00 and F 19.00 datapoint finrep emits', () => {
    const fixture = JSON.parse(readFileSync(
      join(__dirname, '../../../openbank-finrep-service/src/test/resources/eba/reporting-framework-4.2-datapoints.json'), 'utf8',
    )) as { supportedFacts: { templateId: string; rowRef: string; colRef: string }[] }
    for (const id of ['F18.00', 'F19.00']) {
      const facts = fixture.supportedFacts.filter(f => f.templateId === id)
      expect(facts.length).toBeGreaterThan(0)
      expect(FINREP_LAYOUTS[id].columns.map(c => c.code)).toEqual(facts.map(f => f.colRef))
      const text = [`manifest=${id}|2026-09-30|1|4.2|4.2|4.2`, ...facts.map(f => `${f.rowRef}|${f.colRef}|CZK=1`), ''].join('\n')
      expect(buildFinrepForm(parseFinrepPackage(text)!).unplaced).toEqual([])
    }
  })

  it('places every F 12 datapoint finrep emits and shows the other official columns as not reported', () => {
    const fixture = JSON.parse(readFileSync(
      join(__dirname, '../../../openbank-finrep-service/src/test/resources/eba/reporting-framework-4.2-datapoints.json'), 'utf8',
    )) as { supportedFacts: { templateId: string; rowRef: string; colRef: string }[] }
    const emptyColumns: Record<string, string[]> = { 'F12.01': ['c0050', 'c0070', 'c0110', 'c0120', 'c0125'], 'F12.02': [] }
    for (const id of ['F12.01', 'F12.02']) {
      const facts = fixture.supportedFacts.filter(f => f.templateId === id)
      expect(facts.length).toBeGreaterThan(0)
      const text = [`manifest=${id}|2026-09-30|1|4.2|4.2|4.2`, ...facts.map(f => `${f.rowRef}|${f.colRef}|CZK=1`), ''].join('\n')
      const form = buildFinrepForm(parseFinrepPackage(text)!)
      expect(form.unplaced).toEqual([])
      expect(form.rows.flatMap(row => row.values).filter(Boolean)).toHaveLength(facts.length)
      const empty = FINREP_LAYOUTS[id].columns.filter((_, i) => form.rows.every(row => row.values[i] === null)).map(c => c.code)
      expect(empty).toEqual(emptyColumns[id])
    }
  })

  it('formats exact decimals without a float round-trip', () => {
    expect(formatAmount('12345678901234567.89')).toBe('12\u00a0345\u00a0678\u00a0901\u00a0234\u00a0567,89')
    expect(formatAmount('-1000')).toBe('-1\u00a0000')
  })

  it('renders the template with labels, values and the unplaced cell', () => {
    render(<LanguageProvider><ReportFormView source="finrep" text={PACKAGE} /></LanguageProvider>)
    expect(screen.getByText('Total assets')).toBeTruthy()
    expect(screen.getByText(/987.654.321,5 CZK/)).toBeTruthy()
    expect(screen.getByText('r9999/c0010')).toBeTruthy()
  })
})

describe('statutory return table', () => {
  const TEXT = 'catalogue=cnb@3\nreturn=BD1\nentity=X\nperiod=MONTHLY:2026-09\nrevision=2\nlines=1\nA.01=100\nB.02=-3.5\nLINE|foo|bar\n'

  it('splits header, datapoints and verbatim lines', () => {
    const view = parseStatutoryArtefact(TEXT)
    expect(view.header.map(h => h[0])).toEqual(['catalogue', 'return', 'entity', 'period', 'revision', 'lines'])
    expect(view.datapoints).toEqual([['A.01', '100'], ['B.02', '-3.5']])
    expect(view.other).toEqual(['LINE|foo|bar'])
  })

  it('renders as a datapoint table', () => {
    render(<LanguageProvider><ReportFormView source="statutory" text={TEXT} /></LanguageProvider>)
    expect(screen.getByText('A.01')).toBeTruthy()
    expect(screen.getByText('-3,5')).toBeTruthy()
  })
})
