// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { parseAllDocuments } from 'yaml'

// Project only schedule metadata. Workload templates and environment values stay out of the image.
const root = '../openbank-infra/gitops/components'
const entries = []
for (const file of readdirSync(root, { recursive: true }).sort()) {
  if (!file.endsWith('.yaml')) continue
  const yaml = readFileSync(join(root, file), 'utf8')
  for (const document of yaml.split(/^---[ \t]*(?:#.*)?$/m)) {
    if (!/^kind: *(CronJob|ScheduledBackup) *$/m.test(document)) continue
    const [parsed] = parseAllDocuments(document)
    if (parsed.errors.length) throw new Error('Invalid schedule manifest: ' + file)
    const { kind, metadata, spec } = parsed.toJS()
    if (!['CronJob', 'ScheduledBackup'].includes(kind)) continue
    if (typeof spec.schedule !== 'string' || typeof metadata.name !== 'string') {
      throw new Error('Missing schedule metadata: ' + file)
    }
    const owner = file.split('/')[0]
    entries.push({
      owner, name: metadata.name, kind, schedule: spec.schedule, zone: spec.timeZone ?? null,
      paused: spec.suspend === true, file: relative('..', join(root, file)),
    })
  }
}
writeFileSync('bank-schedule.json', JSON.stringify(entries))
console.log('Bank schedule:', entries.length, 'declared plans')
