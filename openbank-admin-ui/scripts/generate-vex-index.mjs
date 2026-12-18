// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0408 D3: bake the human VEX verdicts (ADR-0030 D1, openbank-libs/governance/vex) into
// vex-index.json, so the vulnerability count subtracts exactly what a human already triaged.
// Derived - never committed, never hand-edited (.gitignore).
//
// Output: { generatedAt, fleet: {CVE: status}, components: {component: {CVE: status}} }
// `_fleet.vex.json` applies to every image; `<component>.openvex.json` to that component.
// A statement naming several products still keys by the file's component: the file is the
// unit a human reviewed.

import { readFileSync, writeFileSync, readdirSync, existsSync } from 'fs'
import { join, dirname } from 'path'
import { fileURLToPath } from 'url'

const HERE = dirname(fileURLToPath(import.meta.url))
const VEX_DIR = process.env.OPENBANK_VEX_DIR ?? join(HERE, '..', '..', 'openbank-libs', 'governance', 'vex')
const OUT = process.env.OPENBANK_VEX_INDEX_OUT ?? join(HERE, '..', 'vex-index.json')
const STATUSES = new Set(['not_affected', 'fixed', 'affected', 'under_investigation'])

export function buildIndex(dir) {
  const index = { generatedAt: new Date().toISOString(), fleet: {}, components: {} }
  if (!existsSync(dir)) throw new Error(`VEX directory not found: ${dir}`)
  for (const file of readdirSync(dir).sort()) {
    let component
    if (file === '_fleet.vex.json') component = null
    else if (file.endsWith('.openvex.json')) component = file.slice(0, -'.openvex.json'.length)
    else continue
    const doc = JSON.parse(readFileSync(join(dir, file), 'utf8'))
    const target = component === null ? index.fleet : (index.components[component] ??= {})
    for (const st of doc.statements ?? []) {
      const cve = st?.vulnerability?.name
      const status = st?.status
      if (typeof cve !== 'string' || !STATUSES.has(status)) {
        throw new Error(`${file}: statement without a vulnerability name or with unknown status '${status}'`)
      }
      target[cve] = status
    }
  }
  return index
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const index = buildIndex(VEX_DIR)
  writeFileSync(OUT, JSON.stringify(index, null, 1) + '\n')
  const n = Object.keys(index.fleet).length + Object.values(index.components).reduce((a, c) => a + Object.keys(c).length, 0)
  console.log(`vex-index.json: ${n} verdicts across ${Object.keys(index.components).length} components (+fleet)`)
}
