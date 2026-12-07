// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Bakes the facts behind the "Markets and distribution" guide (/docs/markets, #16327) into
// markets.json. Every enum and status on that page's glossary comes from here, read from the
// sources of truth — never re-typed in the component:
//
//   - openbank-product-catalog/src/main/resources/openapi.yaml   (passport grant / admission contract)
//   - openbank-product-catalog/src/main/resources/event-schemas/passport-grant-changed-v1.schema.json
//   - openbank-libs-market/src/main/kotlin/com/openbank/libs/market/PassportMode.kt
//   - docs/adr/index.json                                         (decision + delivery status of each ADR)
//
// WHAT IT REFUSES TO DO
//   A missing or reshaped source FAILS the script rather than writing an empty list: a glossary
//   with no operating modes reads as "the platform supports no market", which is a confident lie.
//   The three mode declarations (OpenAPI, event schema, Kotlin) must agree, or it fails too.
//   ADR-0394 is the one tolerated absence: while it is an unmerged proposal it is recorded as
//   `onMain: false`, never as a status read from a file that does not exist on this branch.
//
// Usage: node scripts/generate-markets.mjs [--repo <path>] [--out <file>]

import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { parse as parseYaml } from 'yaml'

export const SOURCES = {
  openapi: 'openbank-product-catalog/src/main/resources/openapi.yaml',
  eventSchema: 'openbank-product-catalog/src/main/resources/event-schemas/passport-grant-changed-v1.schema.json',
  passportMode: 'openbank-libs-market/src/main/kotlin/com/openbank/libs/market/PassportMode.kt',
  adrIndex: 'docs/adr/index.json',
}

/** ADRs the guide cites. Only 0394 may be absent (open proposal); any other absence is an error. */
export const ADRS = ['0031', '0152', '0337', '0352', '0380', '0394']
const MAY_BE_ABSENT = new Set(['0394'])

function fail(message) {
  throw new Error(`generate-markets: ${message}`)
}

function read(repo, rel) {
  const file = path.join(repo, rel)
  if (!existsSync(file)) fail(`${rel} not found under ${repo}. Refusing to write a markets.json without it.`)
  return readFileSync(file, 'utf8')
}

function enumOf(schema, where) {
  const values = schema?.enum
  if (!Array.isArray(values) || values.length === 0) fail(`${where} declares no enum`)
  return values.map(String)
}

function sameSet(a, b) {
  return a.length === b.length && [...a].sort().join() === [...b].sort().join()
}

export function buildMarkets(repo) {
  const openapi = parseYaml(read(repo, SOURCES.openapi))
  const schemas = openapi?.components?.schemas ?? {}
  const proposal = schemas.PassportGrantProposal
  if (!proposal) fail(`${SOURCES.openapi} has no PassportGrantProposal schema`)
  const modes = enumOf(proposal.properties?.mode, 'PassportGrantProposal.mode')

  const event = JSON.parse(read(repo, SOURCES.eventSchema))
  const eventModes = enumOf(event.properties?.mode, 'passport-grant-changed-v1 mode')
  const grantStates = enumOf(event.properties?.state, 'passport-grant-changed-v1 state')

  const kotlin = read(repo, SOURCES.passportMode)
  const kotlinMatch = /enum\s+class\s+PassportMode\s*\{([^}]*)\}/.exec(kotlin)
  if (!kotlinMatch) fail(`${SOURCES.passportMode} no longer declares enum class PassportMode`)
  const kotlinModes = kotlinMatch[1].split(',').map(s => s.trim()).filter(Boolean)

  if (!sameSet(modes, eventModes) || !sameSet(modes, kotlinModes)) {
    fail(`operating modes disagree: OpenAPI [${modes}] / event [${eventModes}] / Kotlin [${kotlinModes}]`)
  }

  const admissionOperations = [
    { schema: 'PassportAccountAdmissionRequest', scope: 'account' },
    { schema: 'PassportCommitmentRequest', scope: 'commitment' },
  ].map(({ schema, scope }) => {
    const s = schemas[schema]
    if (!s) fail(`${SOURCES.openapi} has no ${schema} schema`)
    return { scope, schema, operations: enumOf(s.properties?.operation, `${schema}.operation`) }
  })

  // Refusal signals: the contract's admission operations and what a refusal looks like on the
  // wire. The contract declares no reason-code enum today; that is recorded, not papered over.
  const refusals = []
  for (const [route, item] of Object.entries(openapi.paths ?? {})) {
    if (!route.includes('passport')) continue
    for (const [method, op] of Object.entries(item ?? {})) {
      const refused = op?.responses?.['409']
      if (!refused) continue
      const headers = Object.entries(refused.headers ?? {}).map(([name, h]) => ({
        name,
        values: Array.isArray(h?.schema?.enum) ? h.schema.enum.map(String) : [],
      }))
      refusals.push({
        operationId: op.operationId ?? `${method.toUpperCase()} ${route}`,
        method: method.toUpperCase(),
        path: route,
        status: 409,
        description: refused.description ?? '',
        headers,
      })
    }
  }
  if (refusals.length === 0) fail(`${SOURCES.openapi} declares no 409 refusal on any passport operation`)
  const reasonCodeEnum = schemas.AdmissionRefusalReason?.enum ?? null

  const index = JSON.parse(read(repo, SOURCES.adrIndex))
  if (!Array.isArray(index.adrs)) fail(`${SOURCES.adrIndex} has no adrs array`)
  const adrs = ADRS.map(number => {
    const entry = index.adrs.find(a => String(a.number) === number)
    if (!entry) {
      if (!MAY_BE_ABSENT.has(number)) fail(`ADR-${number} is missing from ${SOURCES.adrIndex}`)
      return { number, onMain: false, title: null, decisionStatus: null, deliveryStatus: null, file: null }
    }
    return {
      number,
      onMain: true,
      title: entry.title,
      decisionStatus: entry.decision_status,
      deliveryStatus: entry.delivery_status,
      file: `docs/adr/${entry.file}`,
    }
  })

  return {
    schema: 'openbank.markets/v1',
    sources: Object.values(SOURCES),
    operatingModes: modes,
    grantStates,
    admissionOperations,
    refusals,
    reasonCodeEnum,
    adrs,
  }
}

function arg(name, fallback) {
  const i = process.argv.indexOf(name)
  return i > -1 && process.argv[i + 1] ? process.argv[i + 1] : fallback
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const repo = path.resolve(arg('--repo', path.join(process.cwd(), '..')))
  const out = path.resolve(arg('--out', path.join(process.cwd(), 'markets.json')))
  try {
    const payload = buildMarkets(repo)
    writeFileSync(out, `${JSON.stringify(payload, null, 2)}\n`, 'utf8')
    console.log(`generate-markets: ${payload.operatingModes.length} mode(s), ${payload.refusals.length} refusal signal(s), ${payload.adrs.length} ADR(s) -> ${path.relative(process.cwd(), out)}`)
  } catch (err) {
    console.error(err instanceof Error ? err.message : String(err))
    process.exit(1)
  }
}
