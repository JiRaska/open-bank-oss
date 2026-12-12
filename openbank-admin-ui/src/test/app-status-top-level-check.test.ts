// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { afterEach, describe, expect, it } from 'vitest'
import { spawnSync } from 'child_process'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'fs'
import { tmpdir } from 'os'
import path from 'path'

// The top-level identity check in `generate-app-status.mjs --check` (#18687). The committed
// artefact lives in a PUBLIC repository and the app's own repo is PRIVATE, so `app.repo` must be
// absent and `appRepo` must be the neutral id the generator emits. These drive the real CLI with
// no app source present: the identity check runs before the no-source skip, so each case is decided.

const SCRIPT = path.resolve(__dirname, '../../scripts/generate-app-status.mjs')
const COMMITTED = path.resolve(__dirname, '../../app-status.json')
const dirs: string[] = []

function check(against: string) {
  const dir = mkdtempSync(path.join(tmpdir(), 'app-status-top-'))
  dirs.push(dir)
  const file = path.join(dir, 'app-status.json')
  writeFileSync(file, against)
  return spawnSync(process.execPath, [SCRIPT, '--app-repo', path.join(dir, 'no-app-source'), '--against', file, '--check'], {
    encoding: 'utf8',
  })
}

afterEach(() => {
  for (const d of dirs.splice(0)) rmSync(d, { recursive: true, force: true })
})

describe('app-status --check top-level identity', () => {
  const committed = JSON.parse(readFileSync(COMMITTED, 'utf8'))

  it('passes the committed artefact', () => {
    const r = check(JSON.stringify(committed))
    expect(r.status).toBe(0)
    expect(r.stdout).toContain('top-level app/appRepo match the generator')
  })

  it('fails when app.repo is present', () => {
    const r = check(JSON.stringify({ ...committed, app: { ...committed.app, repo: 'ExampleOrg/private-app' } }))
    expect(r.status).toBe(1)
    expect(r.stdout).toContain('app.repo: present')
    expect(r.stdout).not.toContain('ExampleOrg/private-app')
  })

  it('fails when appRepo differs from the generator', () => {
    const r = check(JSON.stringify({ ...committed, appRepo: 'ExampleOrg/private-app' }))
    expect(r.status).toBe(1)
    expect(r.stdout).not.toContain('ExampleOrg/private-app')
  })

  it('fails CLOSED on an artefact it cannot parse', () => {
    const r = check('{ not json')
    expect(r.status).toBe(1)
    expect(r.stdout).toContain('cannot read')
  })
})
