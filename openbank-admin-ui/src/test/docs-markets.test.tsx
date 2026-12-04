// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

// Markets and distribution guide (#16327): the generator reads the real contract and fails loudly
// on a missing source, and the page renders its glossary and delivery block from that output.
import fs from 'node:fs'
import { mkdtempSync, rmSync, cpSync, mkdirSync } from 'node:fs'
import { tmpdir } from 'node:os'
import path from 'node:path'
import { describe, expect, it } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'
import { MarketsGuide } from '@/components/docs/MarketsGuide'
import { deliveryPhase, isMarketsFacts, type MarketsFacts } from '@/lib/docs/marketsFacts'
// @ts-expect-error -- plain ESM generator without type declarations
import { buildMarkets, SOURCES } from '../../scripts/generate-markets.mjs'

const repo = path.resolve(process.cwd(), '..')
const build = buildMarkets as (repo: string) => MarketsFacts
const sources = SOURCES as Record<string, string>

function sandbox(skip?: string): string {
  const dir = mkdtempSync(path.join(tmpdir(), 'openbank-markets-'))
  for (const rel of Object.values(sources)) {
    if (rel === skip) continue
    mkdirSync(path.dirname(path.join(dir, rel)), { recursive: true })
    cpSync(path.join(repo, rel), path.join(dir, rel))
  }
  return dir
}

describe('generate-markets', () => {
  it('reads the real passport modes, grant states and operations from the contract', () => {
    const facts = build(repo)
    expect(isMarketsFacts(facts)).toBe(true)
    expect(facts.operatingModes).toEqual(expect.arrayContaining(['FOS', 'BRANCH']))
    expect(facts.grantStates).toEqual(expect.arrayContaining(['PROPOSED', 'APPROVED', 'REVOKED']))
    expect(facts.admissionOperations.flatMap(o => o.operations)).toEqual(expect.arrayContaining(['SIGN', 'DISBURSE']))
    expect(facts.refusals.some(r => r.operationId === 'admitPassportCommitment' && r.headers.some(h => h.values.includes('refused')))).toBe(true)
    expect(facts.adrs.find(a => a.number === '0380')).toMatchObject({ onMain: true, decisionStatus: 'accepted' })
  })

  it('fails loudly when a source is missing instead of emitting an empty list', () => {
    for (const rel of [sources.openapi, sources.eventSchema, sources.passportMode, sources.adrIndex]) {
      const dir = sandbox(rel)
      try {
        expect(() => build(dir)).toThrow(/not found/)
      } finally { rmSync(dir, { recursive: true, force: true }) }
    }
  })

  it('fails when the Kotlin and wire declarations of the modes disagree', () => {
    const dir = sandbox()
    try {
      const kt = path.join(dir, sources.passportMode)
      fs.writeFileSync(kt, fs.readFileSync(kt, 'utf8').replace('FOS, BRANCH', 'FOS, BRANCH, HOME'))
      expect(() => build(dir)).toThrow(/disagree/)
    } finally { rmSync(dir, { recursive: true, force: true }) }
  })

  it('tolerates only ADR-0394 being absent, as an unmerged proposal', () => {
    const dir = sandbox()
    try {
      const idx = path.join(dir, sources.adrIndex)
      const index = JSON.parse(fs.readFileSync(idx, 'utf8'))
      index.adrs = index.adrs.filter((a: { number: string }) => a.number !== '0394')
      fs.writeFileSync(idx, JSON.stringify(index))
      expect(build(dir).adrs.find(a => a.number === '0394')).toMatchObject({ onMain: false })
      index.adrs = index.adrs.filter((a: { number: string }) => a.number !== '0152')
      fs.writeFileSync(idx, JSON.stringify(index))
      expect(() => build(dir)).toThrow(/ADR-0152/)
    } finally { rmSync(dir, { recursive: true, force: true }) }
  })
})

describe('MarketsGuide', () => {
  it('renders glossary and delivery block from the generated facts', () => {
    const facts = build(repo)
    render(<LanguageProvider><MarketsGuide facts={facts} /></LanguageProvider>)
    const glossary = screen.getByTestId('markets-glossary')
    for (const mode of facts.operatingModes) expect(within(glossary).getAllByText(mode).length).toBeGreaterThan(0)
    const delivery = screen.getByTestId('delivery')
    for (const adr of facts.adrs) {
      const item = delivery.querySelector(`[data-adr="${adr.number}"]`)
      expect(item?.getAttribute('data-phase')).toBe(deliveryPhase(adr))
    }
    expect(screen.getByTestId('grant-states').textContent).toContain('APPROVED')
  })

  it('never presents an unmerged ADR-0394 as accepted', () => {
    expect(deliveryPhase({ number: '0394', onMain: false, title: null, decisionStatus: null, deliveryStatus: null, file: null })).toBe('not-merged')
    expect(deliveryPhase({ number: '0394', onMain: true, title: 'x', decisionStatus: 'proposed', deliveryStatus: 'planned', file: 'f' })).toBe('proposed')
  })

  it('renders an honest unavailable state without markets.json', () => {
    render(<LanguageProvider><MarketsGuide facts={null} /></LanguageProvider>)
    expect(screen.queryByTestId('markets-glossary')).toBeNull()
    expect(screen.getAllByText(/not available in this build|nejsou v tomto buildu/).length).toBeGreaterThan(0)
  })

  it('is listed in the Docs navigation', () => {
    const src = (f: string) => fs.readFileSync(path.resolve(process.cwd(), 'src', f), 'utf8')
    expect(src('lib/navigation/catalog.ts')).toContain("href: '/docs/markets'")
  })
})
