// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { parseDocument, parseAllDocuments } from 'yaml'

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
      owner, namespace: metadata.namespace, name: metadata.name, kind, schedule: spec.schedule, zone: spec.timeZone ?? null,
      deadline: spec.startingDeadlineSeconds, concurrency: spec.concurrencyPolicy,
      paused: spec.suspend === true, file: relative('..', join(root, file)),
    })
  }
}
// Only project code identifiers and validated scheduling values, never arbitrary config.
function resolve(value, config) {
  const match = /\{([\w.-]+)(?::([^{}]*))?\}$/.exec(value)
  if (!match) return value
  const setting = config?.getIn(match[1].split('.'))
  return String(setting ?? match[2] ?? '').replace(/^\$\{[\w.-]+:(.*)\}$/, '$1')
}

for (const serviceDir of readdirSync('..').filter(name => name.startsWith('openbank-')).sort()) {
  const base = join('..', serviceDir, 'src/main')
  const dir = join(base, 'kotlin')
  if (!existsSync(dir)) continue
  const owner = serviceDir.slice(9)
  const yaml = join(base, 'resources/application.yaml')
  let config
  const plans = []
  const constants = new Map()
  for (const path of readdirSync(dir, { recursive: true }).sort()) {
    if (!path.endsWith('.kt')) continue
    const file = relative('..', join(dir, path))
    const raw = readFileSync(join(dir, path), 'utf8')
    if (!/@Scheduled|@WorkflowInterface|SCHEDULE_ZONE/.test(raw)) continue
    const code = raw.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*/g, '')
    for (const [, key, value] of code.matchAll(/const val (SCHEDULE_ZONE) = "([\w/]+)"/g)) {
      constants.set(path.split('/').pop().slice(0, -3) + '.' + key, value)
    }
    for (const [, name] of code.matchAll(/@WorkflowInterface\s+(?:public )?interface (\w+)/g)) {
      plans.push({ owner, file, name, kind: 'Temporal', schedule: '', paused: false, zone: null })
    }
    const annotations = [...code.matchAll(/^\s*@Scheduled\s*\(([^)]*)\)/gm)]
    if (!annotations.length) continue
    if (!config && existsSync(yaml)) config = parseDocument(readFileSync(yaml, 'utf8'))
    for (const match of annotations) {
      const [annotation, args] = match
      const body = code.slice(match.index + annotation.length)
      const method = /\bfun\s+(\w+)/.exec(body)?.[1]
      const name = path.split('/').pop().slice(0, -3) + '.' + method
      const expression = /\b(cron|every)\s*=\s*"([^"]+)"/.exec(args)
      const value = resolve(expression?.[2] ?? '', config)
      const interval = expression?.[1] === 'every'
      const valid = interval ? /^(?:PT?)?[\d.]+[smhdSMHD]$/ : /^[\d*,?/ -]+(?:SUN|MON|TUE|WED|THU|FRI|SAT)?$/
      const zone = /timeZone\s*=\s*"?([\w./+-]+)/.exec(args)?.[1] ?? null
      const label = /registerWorkflowLiveness\(\s*("[-\w.]+"|\w+)/.exec(code)?.[1]
      const metric = label?.startsWith('"') ? label.slice(1, -1) :
        [...code.matchAll(/const val (\w+)(?:: String)?\s*=\s*"([-\w.]+)"/g)].find(m => m[1] === label)?.[2]
      plans.push({ owner, file, name, kind: 'Quarkus', interval, zone,
        schedule: valid.test(value) ? value : '', paused: /^(off|disabled)$/i.test(value),
        metric: annotations.length === 1 ? metric : undefined,
        dispatch: annotations.length === 1 && body.includes('.startDetached(RunTrigger.SCHEDULED)') })
    }
  }
  const workflows = plans.filter(entry => entry.kind === 'Temporal')
  for (const plan of plans) {
    if (plan.dispatch && workflows.length === 1) plan.target = workflows[0].name
    delete plan.dispatch
    if (plan.zone?.includes('.')) plan.zone = constants.get(plan.zone) ?? null
    entries.push(plan)
  }
}
if (!entries.some(plan => plan.kind === 'Quarkus') || !entries.some(plan => plan.kind === 'Temporal')) {
  throw new Error('Missing Kotlin schedule sources')
}
writeFileSync('bank-schedule.json', JSON.stringify(entries))
console.log('Bank schedule:', entries.length, 'declarations')
