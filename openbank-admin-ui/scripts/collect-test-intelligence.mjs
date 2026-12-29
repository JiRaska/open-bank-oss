#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// Compose repository governance and staged CI artifacts into the versioned,
// read-only Test Intelligence snapshot decided by ADR-0273.

import fs from 'fs'
import path from 'path'
import { fileURLToPath } from 'url'
import { parse as parseYaml, parseDocument } from 'yaml'
import { parseStringPromise } from 'xml2js'
import { executionEvidenceTotals } from '../src/lib/test-intelligence-execution-evidence.mjs'
import { createRunProjection } from '../src/lib/test-intelligence-run-projection.mjs'
import { projectIdentifierConformance } from '../src/lib/test-intelligence-identifier-conformance.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const args = process.argv.slice(2)
const arg = (name, fallback) => {
  const index = args.indexOf(name)
  return index >= 0 && args[index + 1] ? args[index + 1] : fallback
}
const repo = path.resolve(arg('--repo', path.resolve(here, '..', '..')))
const out = path.resolve(arg('--out', path.resolve(here, '..', 'test-intelligence.json')))
const staleAfterMs = Number(arg('--stale-after-days', '14')) * 86_400_000
const maxFutureSkewMs = 5 * 60_000
const collectedAt = new Date()
const warnings = []

const exists = file => fs.existsSync(file)
const readJson = file => {
  try { return JSON.parse(fs.readFileSync(file, 'utf8')) } catch { return null }
}
const readText = file => {
  try { return fs.readFileSync(file, 'utf8') } catch { return '' }
}
const observedAt = file => {
  try { return fs.statSync(file).mtime.toISOString() } catch { return null }
}
const {
  safeRun, stateFrom, freshnessAwareState, thresholdObservation, retainedThresholdObservation,
  thresholdBackedState, validBuildAttestation, retainActionableFailure,
  projectRunEnvelope,
} = createRunProjection({ collectedAt, staleAfterMs, maxFutureSkewMs, warn: message => warnings.push(message) })

function releasedComponents() {
  return fs.readdirSync(repo, { withFileTypes: true })
    .filter(entry => entry.isDirectory() && entry.name.startsWith('openbank-'))
    .map(entry => entry.name)
    .filter(name => exists(path.join(repo, name, 'version.txt')))
    .sort()
}

function allFiles(dir, predicate) {
  if (!exists(dir)) return []
  const result = []
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) result.push(...allFiles(full, predicate))
    else if (predicate(full)) result.push(full)
  }
  return result
}

export function classifyJUnitEvidence(task, identity, component) {
  const integrationIdentity = /(?:\.integration\.|\.it\.|IT(?:$|\$|\.))/i.test(identity)
  // JVM services commonly keep true end-to-end HTTP tests in the ordinary Gradle `test`
  // task. The task name alone cannot distinguish them from unit tests, so retain the
  // explicit suite/class convention used by the CI run-envelope collector.
  const e2eIdentity = /(?:\.e2e\.|E2E(?:$|\$|\.))/i.test(identity)
  if (/integration|inttest/i.test(task) || integrationIdentity) return 'integration'
  if (/e2e|playwright/i.test(task) || e2eIdentity) return 'e2e'
  return component === 'openbank-simulation' ? 'simulation' : 'unit'
}

async function junitEvidence(component) {
  const root = path.join(repo, component, 'build', 'test-results')
  // Gradle's TEST-*.xml convention is not universal: Vitest and Playwright emit
  // arbitrary XML names with a <testsuites> wrapper.  This is a fallback for a
  // missing run envelope, so losing those reports would turn a real CI result
  // into a false "not run" observation in the operator UI.
  const files = allFiles(root, file => file.endsWith('.xml'))
  const buckets = new Map()
  for (const file of files) {
    const relative = path.relative(root, file).split(path.sep)
    const task = relative[0] || 'test'
    let parsed
    try {
      parsed = await parseStringPromise(fs.readFileSync(file, 'utf8'), { explicitArray: true })
    } catch {
      warnings.push(`unparsable JUnit report skipped: ${path.relative(repo, file)}`)
      continue
    }
    const directSuites = Array.isArray(parsed?.testsuite) ? parsed.testsuite : parsed?.testsuite ? [parsed.testsuite] : []
    const wrappers = Array.isArray(parsed?.testsuites) ? parsed.testsuites : parsed?.testsuites ? [parsed.testsuites] : []
    const suites = directSuites.length ? directSuites : wrappers.flatMap(wrapper => wrapper.testsuite ?? [])
    if (!suites.length) continue
    // Gradle commonly puts Quarkus/API/DB `*IT` classes under the ordinary `test`
    // task. Directory-only classification was the reason those tests disappeared
    // from the integration count. Prefer explicit task metadata, then the JUnit
    // suite/class identity carried by the artifact itself.
    for (const suite of suites) {
      const attributes = suite.$ ?? {}
      const cases = suite.testcase ?? []
      const identity = [attributes.name, ...cases.map(item => item.$?.classname)].filter(Boolean).join(' ')
      const kind = classifyJUnitEvidence(task, identity, component)
      const bucket = buckets.get(kind) ?? {
        kind, source: `JUnit:${task}`, environment: 'ci', durationMs: 0,
        counts: { discovered: 0, executed: 0, passed: 0, failed: 0, skipped: 0, errors: 0 },
        observedAt: null,
      }
      const value = name => Number(attributes[name] ?? 0)
      const discovered = value('tests')
      const failures = value('failures')
      const errors = value('errors')
      const skipped = value('skipped')
      bucket.counts.discovered += discovered
      bucket.counts.failed += failures + errors
      bucket.counts.errors += errors
      bucket.counts.skipped += skipped
      bucket.counts.executed += Math.max(0, discovered - skipped)
      bucket.counts.passed += Math.max(0, discovered - failures - errors - skipped)
      bucket.durationMs += Math.round(value('time') * 1000)
      const at = observedAt(file)
      if (at && (!bucket.observedAt || at > bucket.observedAt)) bucket.observedAt = at
      buckets.set(kind, bucket)
    }
  }
  return [...buckets.values()].map(bucket => ({
    ...bucket,
    state: stateFrom(bucket.counts.failed, bucket.counts.executed, bucket.observedAt),
  }))
}

// A simulation suite is evidence for a service only when that suite actually ran.
// Keep the mapping at JUnit-class granularity: the harness-wide 58-test total belongs
// to openbank-simulation, while these rows describe specific domain paths.
const simulationScenarios = [
  { classname: 'com.openbank.simulation.DstSimulationTest', components: ['openbank-ledger-service', 'openbank-transaction-service'], scope: 'Seeded payment, ledger and saga domain sweep (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.SepaSettlementScenarioTest', components: ['openbank-sepa-payment', 'openbank-settlement-service'], scope: 'SEPA payment and settlement domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.FeeBillingScenarioTest', components: ['openbank-billing-service'], scope: 'Billing fee domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.InterestAccrualScenarioTest', components: ['openbank-interest-service'], scope: 'Interest accrual domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.StatementCloseScenarioTest', components: ['openbank-statement-service'], scope: 'Statement close domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.LendingEclCalibrationScenarioTest', components: ['openbank-lending-service'], scope: 'Lending ECL calibration domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.StandingOrderScenarioTest', components: ['openbank-standing-order-service'], scope: 'Standing order execution sweep domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.SddCollectionScenarioTest', components: ['openbank-sdd-service'], scope: 'SEPA direct-debit collection domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.DelegatedSpendScenarioTest', components: ['openbank-delegation-service'], scope: 'Delegated spend ceiling and reservation domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.SwiftScenarioTest', components: ['openbank-swift-service'], scope: 'SWIFT MT103 cross-border money-path domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.FxConversionScenarioTest', components: ['openbank-fx-service'], scope: 'FX conversion (fixing, inverted side-swap, margin arithmetic) domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.FxScreeningScenarioTest', components: ['openbank-fx-service'], scope: 'FX screening domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.CardAuthorizationScenarioTest', components: ['openbank-card-processing-service'], scope: 'Card authorization (held amount, lifecycle clear/reverse/expire) domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.CardClearingScenarioTest', components: ['openbank-card-processing-service'], scope: 'Card clearing domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.PensionLifecycleScenarioTest', components: ['openbank-pension-service'], scope: 'Pension contract lifecycle (contributions, state return) domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.PensionFundTradingScenarioTest', components: ['openbank-pension-fund-service'], scope: 'Pension fund unit register (forward-priced NAV trading, corrections) domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.CardIssuanceScenarioTest', components: ['openbank-card-issuance-service'], scope: 'Card issuance lifecycle (status machine, limits, delegation authority) domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.NostroBreakScenarioTest', components: ['openbank-treasury-service'], scope: 'Treasury nostro break aging, alert and four-eyes resolution domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.ClearingCycleScenarioTest', components: ['openbank-clearing-service'], scope: 'Clearing cycle domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.DomesticClearingScenarioTest', components: ['openbank-domestic-payment'], scope: 'Domestic payment clearing domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.SctInstSettlementScenarioTest', components: ['openbank-sepa-instant'], scope: 'SCT Inst settlement domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.StandingOrderExecutionScenarioTest', components: ['openbank-standing-order-service'], scope: 'Standing order execution domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.ProductBacktestTest', components: ['openbank-products'], scope: 'Product IR backtest over synthetic portfolios domain scenario (pure JVM)' },
  { classname: 'com.openbank.simulation.scenario.ProductReplayScenarioTest', components: ['openbank-products'], scope: 'Signed product revision replay over generated portfolios domain scenario (pure JVM)' },
]

async function simulationScenarioEvidence() {
  const component = 'openbank-simulation'
  const root = path.join(repo, component, 'build', 'test-results', 'test')
  const envelope = readJson(path.join(repo, component, 'build', 'test-intelligence', 'run.json'))
  const projected = new Map()
  // CI stages both documents from one immutable service artifact. Reconcile the
  // XML cases with its run envelope too, so a lone or mismatched local XML cannot
  // acquire the run's verdict and provenance.
  if (![1, 2].includes(envelope?.schemaVersion) || envelope.component !== component
      || !Array.isArray(envelope.testCases)
      || !Array.isArray(envelope.suites)
      || !envelope.suites.some(suite => suite.kind === 'simulation')) return projected
  const run = safeRun(envelope.run, `${component}:scenarios`)
  if (!run) return projected
  for (const scenario of simulationScenarios) {
    const filename = `TEST-${scenario.classname}.xml`
    const file = path.join(root, filename)
    if (!exists(file)) continue
    let parsed
    try {
      parsed = await parseStringPromise(fs.readFileSync(file, 'utf8'), { explicitArray: true })
    } catch {
      warnings.push(`unparsable JUnit report skipped: ${path.relative(repo, file)}`)
      continue
    }
    const suite = parsed?.testsuite
    if (suite?.$?.name !== scenario.classname || !Array.isArray(suite.testcase) || !suite.testcase.length
        || suite.testcase.some(item => item.$?.classname !== scenario.classname)) continue
    const cases = suite.testcase
    const identity = item => {
      const name = item.$?.name ?? 'unknown'
      const definition = name.replace(/\s*(?:\[[^\]]*]|\([^)]*\))\s*$/, '').trim() || name
      return `${definition}\0${item.skipped !== undefined ? 'skipped' : item.failure !== undefined || item.error !== undefined ? 'failed' : 'passed'}`
    }
    const expected = envelope.testCases.filter(item => item.kind === 'simulation' && item.classname === scenario.classname)
    const expectedIdentities = expected.map(item => `${item.name}\0${item.state}`).sort()
    const actualIdentities = cases.map(identity).sort()
    if (expectedIdentities.length !== actualIdentities.length
        || expectedIdentities.some((value, index) => value !== actualIdentities[index])) continue
    const skipped = cases.filter(item => item.skipped !== undefined).length
    const failures = cases.filter(item => item.failure !== undefined).length
    const errors = cases.filter(item => item.error !== undefined).length
    const at = envelope.run.observedAt
    const counts = {
      discovered: cases.length, executed: cases.length - skipped,
      passed: cases.length - skipped - failures - errors,
      failed: failures + errors, skipped, errors,
    }
    const evidence = {
      kind: 'simulation', state: stateFrom(counts.failed, counts.executed, at), observedAt: at,
      source: `JUnit:test/${filename}`, environment: 'ci',
      durationMs: Math.round(cases.reduce((sum, item) => sum + Number(item.$?.time ?? 0), 0) * 1000),
      counts, detail: `${scenario.scope}; ${scenario.classname}`,
      run,
    }
    for (const service of scenario.components) {
      projected.set(service, [...(projected.get(service) ?? []), evidence])
    }
  }
  return projected
}

function runEnvelope(component) {
  const file = path.join(repo, component, 'build', 'test-intelligence', 'run.json')
  return projectRunEnvelope(readJson(file), component, observedAt(file))
}

function componentOwners() {
  const file = path.join(repo, 'CODEOWNERS')
  const owners = new Map()
  let fallback = 'unowned'
  if (!exists(file)) return { owners, fallback }
  for (const raw of fs.readFileSync(file, 'utf8').split('\n')) {
    const line = raw.replace(/\s+#.*$/, '').trim()
    if (!line || line.startsWith('#')) continue
    const [pattern, ...values] = line.split(/\s+/)
    if (pattern === '*') fallback = values.join(' ') || fallback
    const match = /^\/([^/*]+)\/$/.exec(pattern)
    if (match && values.length) owners.set(match[1], values.join(' '))
  }
  return { owners, fallback }
}

function retryFlakyMetadata(item) {
  if (item?.state !== 'passed' || item.retryFlaky !== true
      || !Number.isSafeInteger(item.failedAttemptCount) || item.failedAttemptCount < 1
      || !Number.isSafeInteger(item.failedAttemptDurationMs) || item.failedAttemptDurationMs < 0
      || !Number.isSafeInteger(item.durationMs) || item.failedAttemptDurationMs > item.durationMs) return null
  return {
    retryFlaky: true,
    failedAttemptCount: item.failedAttemptCount,
    failedAttemptDurationMs: item.failedAttemptDurationMs,
  }
}

function safeAddNonNegativeIntegers(left, right) {
  if (!Number.isSafeInteger(left) || left < 0 || !Number.isSafeInteger(right) || right < 0
      || left > Number.MAX_SAFE_INTEGER - right) return null
  return left + right
}

function saturatingSumNonNegativeIntegers(values) {
  let total = 0
  for (const value of values) {
    const next = safeAddNonNegativeIntegers(total, value)
    if (next === null) return Number.MAX_SAFE_INTEGER
    total = next
  }
  return total
}

function mergeSameRunTestCase(previous, next) {
  const retryRows = [previous, next].filter(item => item.retryFlaky === true)
  const mergedDurationMs = safeAddNonNegativeIntegers(previous.durationMs, next.durationMs)
  const failedAttemptCount = retryRows.reduce(
    (sum, item) => sum === null ? null : safeAddNonNegativeIntegers(sum, item.failedAttemptCount), 0,
  )
  const failedAttemptDurationMs = retryRows.reduce(
    (sum, item) => sum === null ? null : safeAddNonNegativeIntegers(sum, item.failedAttemptDurationMs), 0,
  )
  const merged = {
    ...previous,
    ...next,
    durationMs: mergedDurationMs ?? Math.max(
      Number.isSafeInteger(previous.durationMs) && previous.durationMs >= 0 ? previous.durationMs : 0,
      Number.isSafeInteger(next.durationMs) && next.durationMs >= 0 ? next.durationMs : 0,
    ),
  }
  delete merged.retryFlaky
  delete merged.failedAttemptCount
  delete merged.failedAttemptDurationMs
  if (retryRows.length > 0 && mergedDurationMs !== null && failedAttemptCount !== null
      && failedAttemptDurationMs !== null && failedAttemptDurationMs <= mergedDurationMs) {
    Object.assign(merged, {
      retryFlaky: true,
      failedAttemptCount,
      failedAttemptDurationMs,
    })
  }
  return merged
}

// Read each immutable run once. Keeping thousands of full envelopes alongside
// their normalized observations exhausted the deploy runner's heap.
function collectRunHistory(currentEnvelopes) {
  const files = allFiles(path.join(repo, 'openbank-admin-ui', 'test-run-history'), file => file.endsWith('.json'))
  const history = []
  const uniqueServiceRuns = new Map()
  const grouped = new Map()

  function consume(envelope, historical) {
    if (![1, 2].includes(envelope?.schemaVersion) || !envelope.run) return
    const { component, run, suites, specializedEvidence, testInfrastructure } = envelope
    if (historical) history.push({ component, run, specializedEvidence })
    if (!component) return
    const runKey = `${component}:${run.id}:${run.attempt}`
    uniqueServiceRuns.set(runKey, { component, run, suites, specializedEvidence, testInfrastructure })
    if (!Array.isArray(envelope.testCases)) return
    const envelopeRows = new Map()
    for (const item of envelope.testCases) {
      const key = `${runKey}:${item.fingerprint}:${item.state}`
      const { fingerprint, state, durationMs, kind, classname, name, testDefinitionPath } = item
      const observation = {
        fingerprint, state, durationMs, kind, classname, name, testDefinitionPath, component, run,
        ...retryFlakyMetadata(item),
      }
      const previous = envelopeRows.get(key)
      envelopeRows.set(key, previous ? mergeSameRunTestCase(previous, observation) : observation)
    }
    // A retained snapshot can be the same immutable run as the current envelope. Keep one
    // observation per run/state after aggregating distinct parameter/project invocations within it.
    for (const observation of envelopeRows.values()) {
      const rows = grouped.get(observation.fingerprint) ?? new Map()
      rows.set(`${runKey}:${observation.state}`, observation)
      grouped.set(observation.fingerprint, rows)
    }
  }
  for (const file of files) consume(readJson(file), true)
  for (const envelope of currentEnvelopes) consume(envelope, false)
  return { history, uniqueServiceRuns, grouped }
}

function testCaseHistory(grouped) {
  const ownership = componentOwners()
  return [...grouped.entries()].map(([fingerprint, observations]) => {
    const rows = [...observations.values()]
    rows.sort((a, b) => Date.parse(a.run.observedAt) - Date.parse(b.run.observedAt)
      || String(a.run.id).localeCompare(String(b.run.id))
      || Number(a.run.attempt) - Number(b.run.attempt))
    const executed = rows.filter(item => item.state !== 'skipped')
    const failures = executed.filter(item => item.state === 'failed')
    const commitStates = new Map()
    for (const item of executed) {
      const states = commitStates.get(item.run.commit) ?? new Set()
      states.add(item.state)
      commitStates.set(item.run.commit, states)
    }
    const sameCommitTransitions = [...commitStates.values()].filter(states => states.has('passed') && states.has('failed')).length
    const last = rows.at(-1)
    const latestRunRows = rows.filter(item => item.component === last.component
      && String(item.run.id) === String(last.run.id) && Number(item.run.attempt) === Number(last.run.attempt))
    const latestRunStates = new Set(latestRunRows.map(item => item.state))
    const lastState = latestRunStates.has('failed') ? 'failed'
      : latestRunStates.has('passed') ? 'passed' : 'skipped'
    const latest = latestRunRows.find(item => item.state === lastState) ?? last
    const retryFlakyRows = executed.filter(item => item.retryFlaky === true)
    const latestRetryFlaky = retryFlakyRows.at(-1)
    const wastedDurationMs = saturatingSumNonNegativeIntegers([
      ...failures.map(item => item.durationMs),
      ...retryFlakyRows.map(item => item.failedAttemptDurationMs),
    ])
    const retryRun = latestRetryFlaky
      ? safeRun(latestRetryFlaky.run, `retry-flaky:${latest.component}:${fingerprint}`)
      : undefined
    const lastRun = safeRun(latest.run, `test:${latest.component}:${fingerprint}`)
    return {
      fingerprint, component: latest.component, kind: latest.kind, classname: latest.classname, name: latest.name,
      // This is a verified path to the test definition, when a JVM report can provide one. It
      // is intentionally not a claimed production dependency or a test-selection recommendation.
      testDefinitionPath: latest.testDefinitionPath ?? null,
      ...(lastRun ? { lastRun } : {}),
      recentRuns: rows.slice(-10).reverse().flatMap(row => {
        const run = safeRun(row.run, `test:${row.component}:${fingerprint}`)
        return run ? [{ state: row.state, durationMs: row.durationMs, run }] : []
      }),
      owner: ownership.owners.get(latest.component) ?? ownership.fallback,
      // Preserve the established same-commit transition signal, then let the newest run group
      // decide terminal precedence independently of testcase array order.
      state: sameCommitTransitions > 0 ? 'flaky' : lastState === 'failed' ? 'failing' : lastState === 'skipped' ? 'skipped' : retryFlakyRows.length > 0 ? 'flaky' : 'stable',
      lastState, observations: rows.length,
      failureRate: executed.length ? Math.round(failures.length * 10_000 / executed.length) / 100 : null,
      averageDurationMs: Math.round(rows.reduce((sum, item) => sum + item.durationMs, 0) / rows.length),
      wastedDurationMs,
      sameCommitTransitions, lastObservedAt: latest.run.observedAt,
      ...(retryFlakyRows.length > 0 ? {
        retryFlaky: true,
        failedAttemptCount: latestRetryFlaky.failedAttemptCount,
        failedAttemptDurationMs: latestRetryFlaky.failedAttemptDurationMs,
        ...(retryRun ? { retryRun } : {}),
      } : {}),
    }
  }).sort((a, b) => {
    const priority = { flaky: 0, failing: 1, skipped: 2, stable: 3 }
    return priority[a.state] - priority[b.state] || b.wastedDurationMs - a.wastedDurationMs || a.name.localeCompare(b.name)
  }).slice(0, 2000)
}

function testImpact(currentEnvelopes) {
  // Do not infer "unaffected" from a definition path or a passing suite. The current contract
  // intentionally exposes exactly what is known: source provenance exists for some JVM tests,
  // while a verified test-to-production mapping has not been collected yet (#7207).
  const retained = currentEnvelopes.map(item => item?.testImpact)
    .filter(item => item?.schemaVersion === 1)
  const fullyDeclared = currentEnvelopes.length > 0 && retained.length === currentEnvelopes.length
  return {
    schemaVersion: 1,
    mode: 'shadow',
    mappingState: 'unknown',
    selectionState: 'unavailable',
    declaredByAllRetainedRuns: fullyDeclared,
    detail: fullyDeclared
      ? 'Every retained run explicitly reports that no verified test-to-production mapping was collected. Full suites remain authoritative.'
      : 'One or more retained runs predate the impact contract. No test-to-production mapping is assumed; full suites remain authoritative.',
  }
}

function ratio(covered, missed) {
  const total = covered + missed
  return total === 0 ? null : Math.round((covered / total) * 10_000) / 100
}

function coverage(component) {
  const candidates = [
    path.join(repo, component, 'build', 'reports', 'kover', 'report.xml'),
    path.join(repo, component, 'build', 'reports', 'kover', 'xml', 'report.xml'),
  ]
  const file = candidates.find(exists)
  if (!file) return {
    state: 'not-run', observedAt: null, source: null,
    lines: { covered: 0, missed: 0, percentage: null },
    branches: { covered: 0, missed: 0, percentage: null },
  }
  const xml = fs.readFileSync(file, 'utf8')
  const counter = type => {
    const matches = [...xml.matchAll(new RegExp(`<counter\\s+type="${type}"\\s+missed="(\\d+)"\\s+covered="(\\d+)"\\s*/>`, 'g'))]
    const match = matches.at(-1)
    const missed = Number(match?.[1] ?? 0)
    const covered = Number(match?.[2] ?? 0)
    return { covered, missed, percentage: ratio(covered, missed) }
  }
  const at = observedAt(file)
  return {
    state: stateFrom(0, 1, at), observedAt: at, source: path.relative(repo, file),
    lines: counter('LINE'), branches: counter('BRANCH'),
  }
}

function moneyPathComponents() {
  const file = path.join(repo, 'openbank-libs', 'governance', 'rules.yaml')
  try {
    const raw = parseYaml(fs.readFileSync(file, 'utf8'))
    return new Set(raw?.money_path_services ?? raw?.services?.money_path ?? [])
  } catch (error) {
    warnings.push(`money-path inventory unavailable: ${error.message}`)
    return new Set()
  }
}

// A 'pending' pact-broker verdict is unresolved for one of several distinct reasons
// (collect-quality-report.mjs's `reasonCode`); fall back to a generic sentence for a
// legacy/unclassified snapshot rather than pretending the reason is known (#7544).
const PENDING_DETAIL_BY_REASON = {
  'query-error': item => item.detail
    ?? 'The Pact Broker returned an error when this pair’s verification was queried. This is not a passing result.',
  'no-provider-main-version': item => item.detail
    ?? `${item.provider} has no published main-branch version in the Pact Broker, so provider verification cannot be dispatched yet. This is not a passing result.`,
  'pending-verification': item => item.detail
    ?? 'Provider verification has not completed for the latest versions in the Pact Broker yet. This is not a passing result.',
}

function pendingContractDetail(item) {
  const byReason = item.reasonCode && PENDING_DETAIL_BY_REASON[item.reasonCode]
  if (byReason) return byReason(item)
  if (!item.consumerVersion) {
    return 'The committed Pact has no immutable consumer-version provenance in this snapshot, so the Broker was not queried. This is not a passing result.'
  }
  return 'Pact Broker provider-verification verdict was unavailable when this immutable deployment snapshot was built. This is not a passing result.'
}

function contracts() {
  const quality = readJson(path.join(repo, 'openbank-admin-ui', 'quality-report.json'))
  if (quality?.contracts) return quality.contracts.map(item => ({
    consumer: item.consumer, provider: item.provider, pactFile: item.pactFile,
    consumerVersion: item.consumerVersion ?? null, providerVersion: item.providerVersion ?? null,
    // A pact file existing, or even carrying interactions, is never itself evidence of a pass —
    // only a broker status of 'passed' can produce state 'passed' below.
    state: item.status === 'pending' ? 'unknown' : freshnessAwareState(item.status, item.verifiedAt),
    observedAt: item.verifiedAt ?? null, interactions: item.interactions?.length ?? 0,
    unavailableReason: item.status === 'pending' ? (item.reasonCode ?? null) : null,
    verificationDetail: item.status === 'pending'
      ? pendingContractDetail(item)
      : `Verified by the Pact Broker provider replay for consumer ${item.consumerVersion?.slice(0, 12) ?? 'unknown'} and provider ${item.providerVersion?.slice(0, 12) ?? 'unknown'} retained in this deployment snapshot.`,
  }))
  const dir = path.join(repo, 'pacts')
  if (!exists(dir)) return []
  return fs.readdirSync(dir).filter(name => name.endsWith('.json')).flatMap(name => {
    const pact = readJson(path.join(dir, name))
    return pact ? [{
      consumer: pact.consumer?.name ?? 'unknown', provider: pact.provider?.name ?? 'unknown',
      pactFile: name, state: 'unknown', observedAt: null, interactions: pact.interactions?.length ?? 0,
      unavailableReason: null,
      verificationDetail: 'No Pact Broker verification snapshot was bundled. This is not a passing result.',
    }] : []
  })
}

function pitestMutationScore(detected, total) {
  return total ? Math.floor((detected * 100 + Math.floor(total / 2)) / total) : null
}

function legacyMutationThreshold(evidence) {
  if (typeof evidence?.detail !== 'string') return null
  const match = evidence.detail.match(/^\d+\/\d+ killed \(\d+(?:\.\d+)?%, target (\d+(?:\.\d+)?)%\)$/)
  const threshold = Number(match?.[1])
  return Number.isFinite(threshold) && threshold >= 0 && threshold <= 100 ? threshold : null
}

async function mutations(components) {
  const result = []
  for (const component of components) {
    const file = path.join(repo, component, 'build', 'reports', 'pitest', 'mutations.xml')
    if (!exists(file)) continue
    const parsed = await parseStringPromise(fs.readFileSync(file, 'utf8'), { explicitArray: true })
    const items = parsed?.mutations?.mutation ?? []
    const status = name => items.filter(item => item.$?.status === name).length
    const killed = status('KILLED')
    const timedOut = status('TIMED_OUT')
    const survived = status('SURVIVED')
    const noCoverage = status('NO_COVERAGE')
    const at = observedAt(file)
    const mutationRun = readJson(path.join(path.dirname(file), 'test-intelligence-run.json'))
    const specialized = mutationRun?.specializedEvidence?.find(item => item.kind === 'mutation')
    const provenance = safeRun(mutationRun?.run, `mutation:${component}`)
    const legacyThreshold = legacyMutationThreshold(specialized)
    const specializedState = legacyThreshold === null
      ? specialized?.state
      : items.length === 0 ? 'skipped' : pitestMutationScore(killed + timedOut, items.length) < legacyThreshold ? 'failed' : 'passed'
    result.push({
      component, state: specialized
        ? freshnessAwareState(specializedState, mutationRun?.run?.observedAt ?? at)
        : 'unknown', observedAt: mutationRun?.run?.observedAt ?? at,
      total: items.length, killed, timedOut, survived, noCoverage,
      score: pitestMutationScore(killed + timedOut, items.length),
      ...(provenance ? { run: provenance } : {}),
    })
  }
  return result
}

function mutationComponents() {
  const workflow = readText(path.join(repo, '.github', 'workflows', 'pitest.yml'))
  const serviceMatrix = workflow.match(/\n {8}service:\s*\n([\s\S]*?)\n {4}steps:/)?.[1] ?? ''
  const matrixComponents = [...serviceMatrix.matchAll(/- (openbank-[a-z0-9-]+)/g)].map(match => match[1])
  const fixedComponents = [...workflow.matchAll(
    /--mutation-report\s+["']?(openbank-[a-z0-9-]+)\/build\/reports\/pitest\/mutations\.xml["']?/g,
  )].map(match => match[1])
  // A fixed lane can report on a narrower target than its Gradle module. In
  // particular, authz and advisory libs-runtime PIT publish separate verdicts.
  const fixedLaneComponents = [...workflow.matchAll(/--service\s+["'](openbank-[a-z0-9-]+)["']/g)]
    .map(match => match[1])
  return new Set([...matrixComponents, ...fixedComponents, ...fixedLaneComponents])
}

// Trace contracts (openbank-libs-testing TraceContract.verifiedAs) prove the observable
// distributed-system contract and print a bounded marker into the JUnit XML system-out.
// The CI run-envelope collector turns that marker into specialized trace evidence; this
// scan is the local/operator-UI fallback so the matrix shows the same trace layer without
// a CI envelope. Only the caller-chosen low-entropy contract id is read back — never
// trace ids, attribute values or fixture data.
const TRACE_CONTRACT_MARKER = /^OPENBANK_TRACE_CONTRACT_V1:([a-z0-9][a-z0-9._-]{0,63})$/gm

function traceContractComponents() {
  const declared = new Set()
  for (const component of fs.readdirSync(repo)) {
    const source = path.join(repo, component, 'src')
    if (!exists(source) || !component.startsWith('openbank-')) continue
    if (allFiles(source, file => /TraceContractIT\.(kt|java)$/.test(file)).length > 0) declared.add(component)
  }
  return declared
}

async function traceMarkerEvidence(component) {
  const root = path.join(repo, component, 'build', 'test-results')
  if (!exists(root)) return []
  const observed = new Map()
  for (const file of allFiles(root, candidate => candidate.endsWith('.xml'))) {
    let parsed
    try {
      parsed = await parseStringPromise(readText(file), { explicitArray: true })
    } catch {
      // The ordinary JUnit fallback also reports this malformed artifact.
      continue
    }
    const direct = parsed?.testsuite ? [parsed.testsuite].flat() : []
    const wrappers = parsed?.testsuites ? [parsed.testsuites].flat() : []
    const suites = direct.length ? direct : wrappers.flatMap(wrapper => wrapper.testsuite ?? [])
    for (const suite of suites) {
      const attributes = suite.$ ?? {}
      const count = (name, fallback) => Number(attributes[name] ?? fallback)
      const tests = count('tests', NaN)
      const cases = suite.testcase ?? []
      const failures = Math.max(count('failures', 0), cases.filter(item => item.failure?.length).length)
      const errors = Math.max(count('errors', 0), cases.filter(item => item.error?.length).length)
      const skipped = Math.max(count('skipped', 0), cases.filter(item => item.skipped?.length).length)
      const counts = [tests, failures, errors, skipped]
      const valid = counts.every(value => Number.isSafeInteger(value) && value >= 0)
        && failures + errors + skipped <= tests
      const at = observedAt(file)
      const state = failures > 0 || errors > 0 ? 'failed'
        : !valid ? 'unknown' : stateFrom(0, tests - skipped, at)
      const output = [...(suite['system-out'] ?? []), ...(suite.testcase ?? []).flatMap(item => item['system-out'] ?? [])]
        .map(item => typeof item === 'string' ? item : item._ ?? '').join('\n')
      for (const match of output.matchAll(TRACE_CONTRACT_MARKER)) {
        const contractId = match[1]
        const previous = observed.get(contractId)
        // A later successful file must not hide another failed/unknown suite for the contract.
        const rank = { passed: 0, stale: 1, skipped: 2, 'not-run': 3, unknown: 4, failed: 5 }
        if (!previous || rank[state] > rank[previous.state]) observed.set(contractId, { state, at })
      }
    }
  }
  return [...observed].map(([contractId, { state, at }]) => ({
    kind: 'trace', state, source: `trace-contract:${contractId}`, environment: 'ci', observedAt: at ?? null,
  }))
}

function platformCapabilities() {
  const file = path.join(repo, 'openbank-libs', 'governance', 'test-intelligence-capabilities.yaml')
  try {
    const document = parseDocument(fs.readFileSync(file, 'utf8'), { uniqueKeys: true })
    if (document.errors.length) throw new Error(document.errors.map(error => error.message).join('; '))
    const capabilities = document.toJS()?.capabilities
    if (!Array.isArray(capabilities) || capabilities.length === 0) throw new Error('expected a non-empty capability list')
    const states = new Set(['implemented', 'external-blocked', 'ownership-blocked', 'safety-blocked', 'intentionally-deferred'])
    const ids = new Set()
    return capabilities.map((item, index) => {
      const prefix = `capability #${index + 1}`
      if (!item || typeof item !== 'object' || Array.isArray(item)) throw new Error(`${prefix} is not a mapping`)
      if (typeof item.id !== 'string' || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(item.id)) throw new Error(`${prefix} has an invalid id`)
      if (ids.has(item.id)) throw new Error(`${prefix} duplicates id ${item.id}`)
      ids.add(item.id)
      if (typeof item.title !== 'string' || !item.title.trim()) throw new Error(`${prefix} has an empty title`)
      if (typeof item.state !== 'string' || !states.has(item.state)) throw new Error(`${prefix} has an unsupported state`)
      if (typeof item.evidence !== 'string' || !item.evidence.trim()) throw new Error(`${prefix} has no evidence pointer`)
      if (item.state !== 'implemented' && (typeof item.blocker !== 'string' || !item.blocker.trim())) throw new Error(`${prefix} has no blocker`)
      if (item.state === 'implemented' && item.blocker !== undefined) throw new Error(`${prefix} has an unexpected blocker`)
      return { id: item.id, title: item.title, state: item.state, blocker: item.blocker ?? null, evidence: item.evidence }
    })
  } catch (error) {
    warnings.push(`test-intelligence capability register unavailable: ${error.message}`)
    return []
  }
}

// ADR-0273 applicability register: which components SHOULD own e2e, trace and simulation
// evidence. Without it the matrix divides by every component and cannot tell "not applicable"
// from "missing". Evidence always implies applicability, so the register can never hide a row.
function crossServiceComponent(component) {
  const main = path.join(repo, component, 'src', 'main')
  if (!exists(main)) return false
  const config = allFiles(path.join(main, 'resources'), file => /application[^/]*\.ya?ml$/.test(file))
  if (config.some(file => /mp\.messaging|^\s*messaging:/m.test(readText(file)))) return true
  return allFiles(main, file => /\.(kt|java)$/.test(file)).some(file => readText(file).includes('@RegisterRestClient'))
}

function layerApplicability(components) {
  const file = path.join(repo, 'openbank-libs', 'governance', 'test-layer-applicability.yaml')
  let layers
  try {
    const document = parseDocument(fs.readFileSync(file, 'utf8'), { uniqueKeys: true })
    if (document.errors.length) throw new Error(document.errors.map(error => error.message).join('; '))
    layers = document.toJS()?.layers
    if (!layers || typeof layers !== 'object') throw new Error('expected a layers mapping')
  } catch (error) {
    warnings.push(`test-layer applicability register unavailable: ${error.message}`)
    return []
  }
  const known = new Set(components.map(item => item.component))
  return ['e2e', 'trace', 'simulation'].map(kind => {
    const layer = layers[kind] ?? {}
    const entries = list => (Array.isArray(list) ? list : []).filter(item => {
      if (typeof item?.component !== 'string' || typeof item?.reason !== 'string' || !item.reason.trim()) {
        warnings.push(`test-layer applicability ${kind}: entry without component or reason`)
        return false
      }
      if (!known.has(item.component)) warnings.push(`test-layer applicability ${kind}: unknown component ${item.component}`)
      return true
    })
    const include = entries(layer.include)
    // An exclusion is the only way out of a layer, and it needs a reason. Money-path components
    // are applicable on every layer unless excluded, so an unlisted one reads as missing, never
    // as not applicable (check-test-layer-applicability.py enforces the register's shape).
    const exclusions = new Map(entries(layer.exclude).map(item => [item.component, item.reason]))
    const reasons = new Map(include.map(item => [item.component, item.reason]))
    const rows = components.map(component => {
      const evidence = component.evidence.filter(item => item.kind === kind)
      let reason = reasons.get(component.component) ?? null
      if (!reason && evidence.length) reason = 'Publishes evidence for this layer.'
      const excluded = !reason && exclusions.has(component.component)
      if (!reason && !excluded) {
        if (component.moneyPath) reason = 'Money-path component.'
        else if (layer.derive === 'cross-service' && component.released && crossServiceComponent(component.component)) {
          reason = 'Declares a Kafka channel or outbound REST client.'
        }
      }
      if (excluded) reason = exclusions.get(component.component)
      const applicable = !excluded && reason !== null
      const passed = evidence.some(item => item.state === 'passed')
      return {
        component: component.component, moneyPath: component.moneyPath, applicable,
        status: !applicable ? 'not-applicable' : evidence.length === 0 ? 'missing' : passed ? 'present' : 'unproven',
        reason,
      }
    })
    const count = status => rows.filter(row => row.status === status).length
    return {
      kind, rule: typeof layer.rule === 'string' ? layer.rule : null, components: rows,
      applicable: rows.filter(row => row.applicable).length, notApplicable: count('not-applicable'),
      present: count('present'), unproven: count('unproven'), missing: count('missing'),
    }
  })
}

function requiredControls(components, contracts, mutations, performance, synthetics, runVersionByComponent = new Map()) {
  const pactParticipants = new Set(contracts.flatMap(item => [item.consumer, item.provider]))
  const mutationParticipants = mutationComponents()
  const traceDeclared = traceContractComponents()
  const mutationByComponent = new Map(mutations.map(item => [item.component, item]))
  const performanceComponents = new Set(performance.map(item => item.component).filter(Boolean))
  const controls = []
  const observation = (component, kind) => {
    const rows = component.evidence.filter(item => item.kind === kind)
    const precedence = ['failed', 'blocked', 'unknown', 'not-run', 'stale', 'skipped', 'passed']
    return rows.sort((left, right) => precedence.indexOf(left.state) - precedence.indexOf(right.state))[0]
  }
  const addEvidence = (component, kind, reason) => {
    const row = observation(component, kind)
    controls.push({
      id: `${component.component}:${kind}`, component: component.component, kind,
      state: row?.state ?? 'not-run', reason, source: row?.source ?? null,
      observedAt: row?.observedAt ?? null,
    })
  }
  for (const component of components) {
    if (component.released) {
      addEvidence(component, 'unit', 'Every released component must publish executable test evidence.')
      if (exists(path.join(repo, component.component, 'build.gradle.kts'))) {
        controls.push({
          id: `${component.component}:coverage`, component: component.component, kind: 'coverage',
          state: component.coverage.state, reason: 'Every released Gradle component is subject to the Kover coverage ratchet.',
          source: component.coverage.source, observedAt: component.coverage.observedAt,
        })
      }
      if (component.component === 'openbank-admin-ui') addEvidence(component, 'e2e', 'The operator UI requires its Playwright journey evidence.')
      if (component.moneyPath || component.testInfrastructure.declared.length > 0) {
        addEvidence(component, 'integration', component.moneyPath
          ? 'Money-path components require integration evidence.'
          : 'A declared container topology requires an integration run.')
      }
      if (pactParticipants.has(component.component)) addEvidence(component, 'contract', 'The component participates in a governed Pact contract.')
      if (traceDeclared.has(component.component)) addEvidence(component, 'trace', 'The component declares a trace contract suite and must publish its trace evidence.')
      if (performanceComponents.has(component.component)) addEvidence(component, 'performance', 'A governed k6 scenario exists for this component.')
      for (const resource of component.testInfrastructure.declared) {
        const rows = component.testInfrastructure.observed.filter(item => item.resource === resource)
        const starts = rows.filter(item => item.lifecycle === 'started').length
        const stops = rows.filter(item => item.lifecycle === 'stopped').length
        controls.push({
          id: `${component.component}:runtime:${resource}`, component: component.component, kind: 'runtime',
          state: starts > 0 && starts === stops ? 'passed' : starts > 0 || stops > 0 ? 'failed' : 'not-run',
          reason: `Declared ${resource} topology requires balanced start and stop proof from the same run.`,
          source: rows.length ? `test-intelligence-run:v${runVersionByComponent.get(component.component) ?? 1}` : null,
          observedAt: rows.map(item => item.observedAt).sort().at(-1) ?? null,
        })
      }
    }
    if (mutationParticipants.has(component.component)) {
      const row = mutationByComponent.get(component.component)
      controls.push({
        id: `${component.component}:mutation`, component: component.component, kind: 'mutation',
        state: row?.state ?? 'not-run', reason: 'The component has a governed Pitest lane and must publish its mutation result.',
        source: row ? 'Pitest:mutations.xml' : null, observedAt: row?.observedAt ?? null,
      })
    }
  }
  for (const journey of synthetics) controls.push({
    id: `synthetic:${journey.id}`, component: null, kind: 'synthetic', state: journey.state,
    reason: journey.falsifies || `Governed synthetic journey ${journey.id}.`,
    source: journey.live?.source ?? journey.ci?.run?.url ?? 'openbank-libs/governance/journeys.yaml',
    observedAt: journey.live?.observedAt ?? journey.ci?.observedAt ?? null,
    ...(journey.blocker ? { blocker: journey.blocker } : {}),
  })
  return controls.sort((left, right) => left.id.localeCompare(right.id))
}

function performance() {
  const catalogFile = path.join(repo, 'perf', 'scenarios.yaml')
  const catalog = fs.existsSync(catalogFile)
    ? parseYaml(fs.readFileSync(catalogFile, 'utf8'))?.scenarios ?? []
    : []
  const plans = new Map(catalog.map(item => [item.id, item]))
  const definitions = [
    ...allFiles(path.join(repo, 'perf', 'k6'), file => file.endsWith('.js')),
    ...fs.readdirSync(repo, { withFileTypes: true })
      .filter(entry => entry.isDirectory() && entry.name.startsWith('openbank-'))
      .flatMap(entry => allFiles(path.join(repo, entry.name, 'src', 'test', 'k6'), file => file.endsWith('.js'))),
  ]
  const definitionsByComponent = new Map()
  for (const file of definitions) {
    const component = path.relative(repo, file).split(path.sep)[0]
    if (!component.startsWith('openbank-')) continue
    definitionsByComponent.set(component, (definitionsByComponent.get(component) ?? 0) + 1)
  }
  const summaries = allFiles(path.join(repo, 'openbank-admin-ui', 'perf-artifacts'), file => file.endsWith('-summary.json'))
  // A no-target baseline has a versioned envelope but deliberately no k6 summary.
  // It is still evidence: the UI must distinguish that outcome from a lost artifact.
  const runSidecars = allFiles(path.join(repo, 'openbank-admin-ui', 'perf-artifacts'), file => file.endsWith('-summary.json.run.json'))
  return definitions.map(file => {
    const raw = fs.readFileSync(file, 'utf8')
    const thresholds = (raw.match(/thresholds\s*:/g) ?? []).length
    const relative = path.relative(repo, file).split(path.sep)
    const component = relative[0].startsWith('openbank-') ? relative[0] : null
    const localId = path.basename(file, '.js')
    const plan = plans.get(localId)
    const id = component ? `${component}-${localId.replace(/^openbank-/, '')}` : localId
    const matchesScenario = candidate => {
      const name = path.basename(candidate)
      // perf-gate names its artifact after the service, not the script.  That fallback is
      // unambiguous only while the service declares exactly one k6 scenario; otherwise leaving
      // the result not-run is safer than attaching one scenario's latency to another.
      const singleScenarioServiceSummary = component
        && definitionsByComponent.get(component) === 1
        && name === `${component}-summary.json`
      return name.includes(id) || name.includes(localId) || singleScenarioServiceSummary
    }
    const summaryFile = summaries.find(matchesScenario)
    const runSidecar = runSidecars.find(matchesScenario)
    const summary = summaryFile ? readJson(summaryFile) : null
    const summaryMeta = summaryFile ? readJson(`${summaryFile}.meta.json`) : null
    // perf-gate writes sibling <service>-summary.json and <service>-run.json files.
    // Keep the former sidecar spelling as a fallback for any older retained artifact.
    const performanceRun = summaryFile
      ? readJson(summaryFile.replace(/-summary\.json$/, '-run.json')) ?? readJson(`${summaryFile}.run.json`)
      : readJson(runSidecar)
    const specialized = performanceRun?.specializedEvidence?.find(item => item.kind === 'performance')
    const summaryThresholds = summaryFile ? thresholdObservation(summary) : undefined
    const number = value => typeof value === 'number' && Number.isFinite(value) ? value : null
    const ratePercent = value => {
      const rate = number(value)
      return rate === null ? null : Math.round(rate * 10_000) / 100
    }
    const metrics = summary ? {
      p95Ms: number(summary.metrics?.http_req_duration?.values?.['p(95)'] ?? summary.metrics?.http_req_duration?.['p(95)']),
      errorRatePercent: ratePercent(summary.metrics?.http_req_failed?.values?.rate ?? summary.metrics?.http_req_failed?.value),
      checkPassRatePercent: ratePercent(summary.metrics?.checks?.values?.rate ?? summary.metrics?.checks?.value),
      requests: number(summary.metrics?.http_reqs?.values?.count ?? summary.metrics?.http_reqs?.count),
    } : undefined
    const at = summaryFile ? observedAt(summaryFile) : null
    const provenance = safeRun(performanceRun?.run ?? summaryMeta?.run, `performance:${id}`)
    const specializedState = specialized
      ? thresholdBackedState(
          freshnessAwareState(specialized.state, performanceRun?.run?.observedAt ?? at),
          summaryThresholds,
          specialized.thresholdResults,
        )
      : null
    if (specialized?.state === 'passed' && specializedState === 'unknown') {
      warnings.push(`thresholdless performance pass downgraded: ${id}`)
    } else if (!specialized && summaryThresholds && !summaryThresholds.valid) {
      warnings.push(`performance summary has no valid threshold denominator: ${id}`)
    }
    const summaryDetail = summaryThresholds
      ? (summaryThresholds.failed > 0
          ? `${summaryThresholds.count} threshold result(s), ${summaryThresholds.failed} breached${summaryThresholds.valid ? '' : '; additional invalid threshold outcome(s)'}`
          : summaryThresholds.count === 0 || summaryThresholds.valid
          ? `${summaryThresholds.count} threshold result(s), 0 breached`
          : 'k6 summary contains invalid threshold outcomes')
      : 'Scenario is declared; the latest k6 run artifact is not bundled into this image.'
    const retainedThresholds = retainedThresholdObservation(specialized?.thresholdResults)
    const authoritativeThresholds = summaryThresholds?.valid
      ? summaryThresholds
      : summaryFile ? undefined : retainedThresholds
    return {
      id, component,
      state: specialized
        ? specializedState
        : (summaryThresholds?.failed > 0
            ? stateFrom(summaryThresholds.failed, Math.max(summaryThresholds.count, 1), at)
            : summaryThresholds?.valid
            ? stateFrom(summaryThresholds.failed, summaryThresholds.count, at)
            : summaryFile ? 'unknown' : 'not-run'),
      observedAt: performanceRun?.run?.observedAt ?? at,
      source: path.relative(repo, file), thresholds,
      ...(authoritativeThresholds ? { thresholdResults: {
        evaluated: authoritativeThresholds.count,
        breached: authoritativeThresholds.failed,
      } } : {}),
      ...(plan ? { plan: {
        executionMode: plan.execution_mode,
        safetyBoundary: plan.safety_boundary,
        targetSchedule: plan.target_schedule ?? null,
        baselineReport: plan.baseline_report ?? null,
        blocker: plan.blocker ?? null,
      } } : {}),
      ...(metrics ? { metrics } : {}),
      detail: summaryThresholds?.failed > 0 || (summaryThresholds && !summaryThresholds.valid)
        ? summaryDetail
        : specialized?.detail ?? summaryDetail,
      ...(provenance ? { run: provenance } : {}),
    }
  })
}

function syntheticJourneys(history) {
  const file = path.join(repo, 'openbank-libs', 'governance', 'journeys.yaml')
  try {
    const raw = parseYaml(fs.readFileSync(file, 'utf8'))
    const latestCi = new Map()
    const latestVariants = new Map()
    const workflowByJourney = new Map((raw?.journeys ?? [])
      .filter(item => item?.workflow && item?.workflow_name)
      .map(item => [item.id, item.workflow_name]))
    history.sort((a, b) => Date.parse(a.run.observedAt) - Date.parse(b.run.observedAt))
    for (const envelope of history) {
      const provenance = safeRun(envelope.run, `synthetic:${envelope.component ?? 'unknown'}`)
      for (const evidence of envelope.specializedEvidence ?? []) {
        if (evidence.kind !== 'synthetic' || !evidence.source?.startsWith('journey:')) continue
        const journeyId = evidence.source.slice('journey:'.length)
        const expectedWorkflow = workflowByJourney.get(journeyId)
        if (expectedWorkflow && envelope.run.workflow !== expectedWorkflow) {
          warnings.push(`synthetic evidence workflow mismatch omitted: ${journeyId}`)
          continue
        }
        const freshnessState = freshnessAwareState(evidence.state, envelope.run.observedAt)
        const evidenceState = evidence.variant
          ? freshnessState
          : thresholdBackedState(freshnessState, undefined, evidence.thresholdResults)
        const validRecovery = ['passed', 'stale'].includes(evidenceState)
          && (Boolean(evidence.variant) || Boolean(retainedThresholdObservation(evidence.thresholdResults)))
        if (!evidence.variant && evidence.state === 'passed' && evidenceState === 'unknown') {
          warnings.push(`thresholdless synthetic pass downgraded: ${journeyId}`)
        }
        const observation = {
          state: evidenceState, observedAt: envelope.run.observedAt,
          detail: evidence.detail ?? 'Synthetic run retained without detail.',
          ...(retainedThresholdObservation(evidence.thresholdResults) ? {
            thresholdResults: evidence.thresholdResults,
          } : {}),
          ...(provenance ? { run: provenance } : {}),
          ...(validBuildAttestation(evidence.buildAttestation) ? { buildAttestation: evidence.buildAttestation } : {}),
        }
        if (evidence.variant) {
          const variants = latestVariants.get(journeyId) ?? new Map()
          variants.set(evidence.variant, retainActionableFailure(variants.get(evidence.variant), observation, validRecovery))
          latestVariants.set(journeyId, variants)
        } else {
          latestCi.set(journeyId, retainActionableFailure(latestCi.get(journeyId), observation, validRecovery))
        }
      }
    }
    return (raw?.journeys ?? []).map(item => {
      const expectedVariants = Array.isArray(item.browser_variants) ? item.browser_variants : []
      const observedVariants = latestVariants.get(item.id)
      const variants = expectedVariants.map(browser => ({
        browser,
        ...(observedVariants?.get(browser) ?? {
          state: 'not-run', observedAt: null,
          detail: 'No retained immutable envelope for this declared browser variant.',
        }),
      }))
      const variantState = variants.some(variant => variant.state === 'failed') ? 'failed'
        : variants.some(variant => variant.state !== 'passed') ? 'not-run' : 'passed'
      const variantCi = variants.length ? {
        state: variantState,
        observedAt: variants.map(variant => variant.observedAt).filter(Boolean).sort().at(-1) ?? new Date(0).toISOString(),
        detail: `${variants.filter(variant => variant.state === 'passed').length}/${variants.length} declared browser variants passed.`,
        run: variants.find(variant => variant.run)?.run,
        variants,
      } : null
      return {
      id: item.id, title: item.name ?? item.title ?? item.id, status: item.status,
      capability: item.capability ?? '',
      state: item.status === 'active' ? 'unknown' : 'blocked', severity: item.severity,
      executor: item.workflow ? 'github-actions' : 'kubernetes-cronjob',
      schedule: item.schedule ?? item.target_schedule ?? null, environment: item.environment ?? null,
      covers: item.covers ?? item.covered_services ?? [],
      falsifies: item.falsification ?? '', blocker: item.blocked_by ?? null,
      runtimeNote: item.runtime_note ?? null,
      ...(variantCi?.run ? { ci: variantCi } : latestCi.has(item.id) ? { ci: latestCi.get(item.id) } : {}),
    }
    })
  } catch (error) {
    warnings.push(`synthetic journey catalogue unavailable: ${error.message}`)
    return []
  }
}

function journeyCoverage(journeys) {
  const rules = parseYaml(fs.readFileSync(path.join(repo, 'openbank-libs', 'governance', 'rules.yaml'), 'utf8'))
  const catalog = parseYaml(fs.readFileSync(path.join(repo, 'openbank-libs', 'governance', 'journeys.yaml'), 'utf8'))
  const moneyPath = rules?.money_path_services ?? []
  const activeCoverage = new Map()
  for (const journey of journeys.filter(item => item.status === 'active')) {
    for (const component of journey.covers) {
      activeCoverage.set(component, [...(activeCoverage.get(component) ?? []), journey.id])
    }
  }
  const accountability = catalog?.money_path_accountability ?? {}
  const defaultReason = accountability.default_blocker ?? null
  const reasons = new Map((accountability.services ?? []).map(item => [item.service, item.note ?? item.blocked_by ?? defaultReason]))
  const services = moneyPath.map(component => ({
    component,
    state: activeCoverage.has(component) ? 'covered' : 'unwatched',
    journeys: activeCoverage.get(component) ?? [],
    reason: activeCoverage.has(component) ? null : reasons.get(component) ?? null,
  }))
  return {
    moneyPathTotal: moneyPath.length,
    activelyCovered: services.filter(item => item.state === 'covered').length,
    explicitlyUnwatched: services.filter(item => item.state === 'unwatched' && item.reason).length,
    services,
  }
}

function mobileClientRuns() {
  const evidenceDir = path.join(repo, 'openbank-admin-ui', 'client-test-evidence')
  const mobileFiles = allFiles(evidenceDir, file => path.basename(file).startsWith('openbank-app-') && file.endsWith('.json'))
  return mobileFiles.map(readJson)
    .filter(item => item?.schemaVersion === 1 && item?.component === 'openbank-app' && item?.run)
    .sort((a, b) => Date.parse(b.run?.observedAt ?? 0) - Date.parse(a.run?.observedAt ?? 0))
}

function clientEvidenceState(suite, observedAt) {
  // A private-client artifact is immutable CI evidence, but it is still only
  // useful while it is recent.  Do not turn a recorded failure into "stale":
  // the failure remains the more important operator verdict.
  return freshnessAwareState(suite.state, observedAt)
}

async function clientExperiences() {
  const mobileRuns = mobileClientRuns()
  // Mobile lanes complete independently.  Select the latest *execution of each
  // evidence kind*, rather than treating a later connected-device artifact as a
  // replacement for the earlier unit/visual artifact from the same app build.
  // This preserves provenance and prevents an E2E run from visually erasing
  // passing deterministic checks.
  const latestMobile = mobileRuns[0]
  const latestMobileSuites = new Map()
  for (const run of mobileRuns) {
    for (const suite of run.suites ?? []) {
      if (!latestMobileSuites.has(suite.kind)) latestMobileSuites.set(suite.kind, { suite, run })
    }
  }
  const appSource = path.join(repo, '.app-src')
  const appSourceAvailable = exists(appSource)
  // A file named RumMonitor is not evidence that it exports a useful, privacy-bounded
  // signal. Verify the closed schema at collection time: source capability stays separate
  // from runtime arrival, and a missing attribute cannot render as a passing exporter.
  const androidSource = readText(path.join(appSource, 'shared/src/androidMain/kotlin/tech/openbank/app/telemetry/RumMonitor.android.kt'))
  const iosSource = readText(path.join(appSource, 'shared/src/iosMain/kotlin/tech/openbank/app/telemetry/RumMonitor.ios.kt'))
  const tracePropagationSource = readText(path.join(appSource, 'shared/src/commonMain/kotlin/tech/openbank/app/telemetry/TraceparentPlugin.kt'))
  const iosPayloadTest = readText(path.join(appSource, 'shared/src/iosTest/kotlin/tech/openbank/app/telemetry/RumMonitorIosTest.kt'))
  const tracePropagationTest = readText(path.join(appSource, 'shared/src/commonTest/kotlin/tech/openbank/app/telemetry/TraceparentPluginTest.kt'))
  const requiredResourceAttributes = ['app.version', 'os.type', 'os.version', 'device.model']
  const sourceHas = (source, values) => values.every(value => source.includes(value))
  const correlationImplemented = sourceHas(tracePropagationSource, ['traceparent', 'x-correlation-id'])
    && sourceHas(tracePropagationTest, ['traceparent', 'x-correlation-id'])
  const androidRum = sourceHas(androidSource, [...requiredResourceAttributes, 'screen.name']) && correlationImplemented
  const iosRum = sourceHas(iosSource, [...requiredResourceAttributes, 'screen.name'])
    && sourceHas(iosPayloadTest, [...requiredResourceAttributes, 'screen.name']) && correlationImplemented
  // Tempo's bounded arrival projection deliberately does not query `os.*`: the current
  // gateway retains such attributes only when a newly built consented client happens to
  // be sampled, and older clients are allowed to omit them. A generic openbank-app trace
  // is therefore not evidence for either Android or iOS individually (ADR-0088 D4).
  const platformRum = (platform, implemented) => ({
    platform,
    capability: implemented ? 'passed' : appSourceAvailable ? 'not-run' : 'unknown',
    runtime: 'unknown',
    detail: implemented
      ? `${platform === 'android' ? 'Android' : 'iOS'} exporter source contains the allow-listed attributes, screen.name and tested trace/correlation propagation; generic Tempo arrival cannot attribute a sampled trace to this OS.`
      : appSourceAvailable
        ? `${platform === 'android' ? 'Android' : 'iOS'} source does not prove the complete allow-listed exporter contract.`
        : 'Client source was not staged for this deployment; platform capability is unknown.',
  })
  const webEvidence = runEnvelope('openbank-admin-ui')?.evidence ?? await junitEvidence('openbank-admin-ui')
  const mobileEvidence = [...latestMobileSuites.values()].map(({ suite: item, run }) => {
    const provenance = safeRun(run.run, `client:${run.component ?? 'openbank-app'}`)
    return {
      kind: item.kind, state: clientEvidenceState(item, run.run?.observedAt ?? null), observedAt: run.run?.observedAt ?? null,
      source: 'openbank-app-test-intelligence:v1', environment: 'ci', durationMs: item.durationMs,
      counts: item.counts, detail: item.detail,
      ...(provenance ? { run: provenance } : {}),
    }
  })
  if (!latestMobile) warnings.push('openbank-app execution artifact is not bundled; mobile test verdict is not inferred from source.')
  return [
    {
      id: 'admin-ui', title: 'Admin UI web', surface: 'web', platforms: ['web'], evidence: webEvidence,
      rum: {
        state: 'unknown', policy: 'authenticated', observedAt: null,
        source: null, sampledSpansLast7d: null, errorSpansLast7d: null,
        detail: 'Authenticated browser RUM capability is present; runtime arrival remains separate from Playwright evidence and is not inferred from this build snapshot.',
      }, blocker: null,
    },
    {
      id: 'openbank-app', title: 'OpenBank customer app', surface: 'mobile', platforms: ['android', 'ios'], evidence: mobileEvidence,
      rum: {
        state: androidRum || iosRum ? 'unknown' : 'not-run', policy: 'consent-gated', observedAt: null,
        source: null, sampledSpansLast7d: null, errorSpansLast7d: null,
        platforms: [platformRum('android', androidRum), platformRum('ios', iosRum)],
        detail: androidRum || iosRum
          ? `Mobile RUM source contract is verified for ${androidRum ? 'Android' : ''}${androidRum && iosRum ? ' and ' : ''}${iosRum ? 'iOS' : ''}; runtime arrival is intentionally not inferred from a CI artifact.`
          : 'openbank-app source was not staged for this deployment, so RUM implementation status is unknown.',
      }, blocker: latestMobile ? null : 'Latest private-app CI evidence artifact was not available to this deployment.',
    },
  ]
}

// Staged by admin-ui-deploy.yml from the newest main `identifier-conformance` artifact
// (identifier-differential.yml). Absent = no spec-conformance evidence, never green.
function identifierConformance() {
  const file = path.join(repo, 'openbank-admin-ui', 'identifier-conformance', 'identifier-conformance.json')
  if (!exists(file)) return projectIdentifierConformance(null, freshnessAwareState)
  const projected = projectIdentifierConformance(readJson(file) ?? {}, freshnessAwareState)
  if (projected.state === 'invalid') warnings.push(projected.detail)
  return projected
}

async function main() {
  const names = releasedComponents()
  const governedMutationComponents = mutationComponents()
  const simulation = 'openbank-simulation'
  const tooling = exists(path.join(repo, simulation)) ? [simulation] : []
  const internalMutationComponents = [...governedMutationComponents]
    .filter(component => !names.includes(component) && !tooling.includes(component))
    .sort()
  const moneyPath = moneyPathComponents()
  const simulationByService = await simulationScenarioEvidence()
  const currentEnvelopes = [...names, ...tooling]
    .map(component => readJson(path.join(repo, component, 'build', 'test-intelligence', 'run.json')))
    .filter(Boolean)
  const runVersionByComponent = new Map(currentEnvelopes
    .filter(item => [1, 2].includes(item?.schemaVersion) && item?.component)
    .map(item => [item.component, item.schemaVersion]))
  const components = await Promise.all(names.map(async component => {
    const envelope = runEnvelope(component)
    return {
      component, released: true, moneyPath: moneyPath.has(component),
      evidence: [...(envelope?.evidence ?? await junitEvidence(component)), ...(simulationByService.get(component) ?? [])],
      coverage: envelope?.coverage ?? coverage(component),
      testInfrastructure: envelope?.testInfrastructure ?? { declared: [], observed: [] },
    }
  }))
  if (exists(path.join(repo, simulation))) {
    const envelope = runEnvelope(simulation)
    components.push({
      component: simulation, released: false, moneyPath: false,
      evidence: envelope?.evidence ?? await junitEvidence(simulation),
      coverage: envelope?.coverage ?? coverage(simulation),
      testInfrastructure: envelope?.testInfrastructure ?? { declared: [], observed: [] },
    })
  }
  for (const component of internalMutationComponents) {
    components.push({
      component, released: false, moneyPath: false, evidence: [], coverage: coverage(component),
      testInfrastructure: { declared: [], observed: [] },
    })
  }
  const mutationEvidence = await mutations([...names, ...internalMutationComponents])
  for (const item of mutationEvidence) {
    components.find(component => component.component === item.component)?.evidence.push({
      kind: 'mutation', state: item.state, observedAt: item.observedAt,
      source: 'Pitest:mutations.xml', environment: 'ci', detail: `${item.score ?? '—'}% mutation score`,
    })
  }
  const contractEvidence = contracts()
  for (const item of contractEvidence) {
    for (const componentName of new Set([item.consumer, item.provider])) {
      components.find(component => component.component === componentName)?.evidence.push({
        kind: 'contract', state: item.state, observedAt: item.observedAt,
        source: `Pact:${item.pactFile}`, environment: 'ci',
        detail: `${item.consumer} -> ${item.provider} (${item.interactions} interactions)`,
      })
    }
  }
  // Trace contract markers from locally staged JUnit XML. CI envelopes already carry the
  // same specialized evidence; rows already present (by source) win, so this only fills
  // the gap where no envelope reached the deployment.
  for (const component of components) {
    const known = new Set(component.evidence.filter(item => item.kind === 'trace').map(item => item.source))
    for (const row of await traceMarkerEvidence(component.component)) {
      if (!known.has(row.source)) component.evidence.push(row)
    }
  }
  const performanceEvidence = performance()
  for (const item of performanceEvidence) {
    if (!item.component) continue
    components.find(component => component.component === item.component)?.evidence.push({
      kind: 'performance', state: item.state, observedAt: item.observedAt,
      source: `k6:${item.source}`, environment: item.id === 'money-path-smoke' ? 'sandbox' : 'ci',
      detail: item.detail,
      ...(item.thresholdResults ? { thresholdResults: item.thresholdResults } : {}),
    })
  }
  const { history: retainedRuns, uniqueServiceRuns, grouped } = collectRunHistory(currentEnvelopes)
  const synthetic = syntheticJourneys(retainedRuns)
  const controls = requiredControls(components, contractEvidence, mutationEvidence, performanceEvidence, synthetic, runVersionByComponent)
  const capabilities = platformCapabilities()
  const layerCoverage = layerApplicability(components)
  const syntheticCoverage = journeyCoverage(synthetic)
  const clientExperience = await clientExperiences()
  for (const component of components) {
    const declaration = readText(path.join(repo, component.component, 'governance.yaml'))
    const domain = declaration ? parseYaml(declaration)?.dataDomain : null
    if (typeof domain === 'string') component.domain = domain
  }
  const testCases = testCaseHistory(grouped)
  const impact = testImpact(currentEnvelopes)
  const failingEvidence = components.flatMap(item => item.evidence).filter(item => item.state === 'failed').length
  const staleEvidence = components.flatMap(item => item.evidence).filter(item => item.state === 'stale').length
  const unknownEvidence = components.flatMap(item => item.evidence).filter(item => item.state === 'unknown').length
  const unresolvedEvidence = components.flatMap(item => item.evidence)
    .filter(item => ['unknown', 'not-run', 'blocked'].includes(item.state)).length
  // A Pact declaration can add an unresolved row without a provider replay. Conversely, an
  // observed suite that skipped every test is still a real zero-execution result.
  const { componentsWithExecutionEvidence, missingEvidence } = executionEvidenceTotals(components)
  const historyDir = path.join(repo, 'openbank-admin-ui', 'test-intelligence-history')
  const historicalSnapshots = allFiles(historyDir, file => file.endsWith('.json'))
    .flatMap(file => {
      const item = readJson(file)
      if (!item?.collectedAt || !item.totals) return []
      const { collectedAt, totals, components, performance } = item
      return [{ collectedAt, totals, components, performance }]
    })
  const historicalEvidenceStates = new Set(['passed', 'failed', 'skipped', 'not-run', 'stale', 'blocked', 'unknown'])
  const historicalReports = historicalSnapshots.map(item => {
    const historicalComponents = Array.isArray(item.components)
      && item.components.every(component => Array.isArray(component?.evidence)
        && component.evidence.every(evidence => evidence && typeof evidence === 'object'
          && !Array.isArray(evidence) && historicalEvidenceStates.has(evidence.state)
          && (evidence.observedAt === undefined || evidence.observedAt === null
            || typeof evidence.observedAt === 'string')))
      ? item.components
      : null
    const correctedExecutionTotals = historicalComponents
      ? { components: historicalComponents.length, ...executionEvidenceTotals(historicalComponents) }
      : {}
    return { collectedAt: item.collectedAt, ...item.totals, ...correctedExecutionTotals }
  })
  const currentPoint = { collectedAt: collectedAt.toISOString(), components: components.length,
    componentsWithExecutionEvidence,
    failingEvidence, missingEvidence, staleEvidence, unknownEvidence, unresolvedEvidence }
  const history = [...historicalReports, currentPoint]
    .sort((a, b) => Date.parse(a.collectedAt) - Date.parse(b.collectedAt))
    .filter((item, index, all) => index === 0 || item.collectedAt !== all[index - 1].collectedAt)
    .slice(-30)
  const performanceHistoryByScenario = new Map()
  for (const snapshot of [...historicalSnapshots, { collectedAt: collectedAt.toISOString(), performance: performanceEvidence }]) {
    if (!Number.isFinite(Date.parse(snapshot.collectedAt))) continue
    for (const item of snapshot.performance ?? []) {
      const metrics = item?.metrics
      if (!item?.id || !metrics || !Object.values(metrics).some(value => typeof value === 'number' && Number.isFinite(value))) continue
      const normalized = {
        p95Ms: typeof metrics.p95Ms === 'number' && Number.isFinite(metrics.p95Ms) ? metrics.p95Ms : null,
        errorRatePercent: typeof metrics.errorRatePercent === 'number' && Number.isFinite(metrics.errorRatePercent) ? metrics.errorRatePercent : null,
        checkPassRatePercent: typeof metrics.checkPassRatePercent === 'number' && Number.isFinite(metrics.checkPassRatePercent) ? metrics.checkPassRatePercent : null,
        requests: typeof metrics.requests === 'number' && Number.isFinite(metrics.requests) ? metrics.requests : null,
      }
      const key = `${item.id}:${snapshot.collectedAt}`
      const rows = performanceHistoryByScenario.get(item.id) ?? new Map()
      const run = safeRun(item.run, `performance-history:${item.id}`)
      rows.set(key, {
        id: item.id, collectedAt: snapshot.collectedAt,
        state: ['passed', 'failed', 'skipped', 'not-run', 'stale', 'blocked', 'unknown'].includes(item.state) ? item.state : 'unknown',
        observedAt: typeof item.observedAt === 'string' ? item.observedAt : null,
        metrics: normalized,
        ...(run ? { run } : {}),
      })
      performanceHistoryByScenario.set(item.id, rows)
    }
  }
  const performanceHistory = [...performanceHistoryByScenario.values()]
    .flatMap(rows => [...rows.values()].sort((a, b) => Date.parse(a.collectedAt) - Date.parse(b.collectedAt)).slice(-30))
    .sort((a, b) => a.id.localeCompare(b.id) || Date.parse(a.collectedAt) - Date.parse(b.collectedAt))
  const serviceRunHistory = [...uniqueServiceRuns.values()]
    .map(item => {
      const run = safeRun(item.run, `history:${item.component}`)
      return run ? { component: item.component, run,
        states: Object.fromEntries([
          ...(item.suites ?? []).map(suite => [suite.kind, suite.state]),
          ...(item.specializedEvidence ?? []).map(evidence => [evidence.kind, evidence.state]),
        ]),
        infrastructureStarted: (item.testInfrastructure?.observed ?? []).filter(event => event.lifecycle === 'started').length,
        infrastructureStopped: (item.testInfrastructure?.observed ?? []).filter(event => event.lifecycle === 'stopped').length } : null
    }).filter(Boolean)
  const clientRunHistory = mobileClientRuns().map(item => {
    const run = safeRun(item.run, `history:${item.component ?? 'openbank-app'}`)
    return run ? {
      component: item.component, run,
      states: Object.fromEntries((item.suites ?? []).map(suite => [suite.kind, suite.state])),
      infrastructureStarted: 0, infrastructureStopped: 0,
    } : null
  }).filter(Boolean)
  const runHistory = [...serviceRunHistory, ...clientRunHistory]
    .sort((a, b) => Date.parse(b.run.observedAt) - Date.parse(a.run.observedAt)).slice(0, 500)
  const report = {
    schemaVersion: 1, collectedAt: collectedAt.toISOString(), components,
    contracts: contractEvidence, mutations: mutationEvidence, performance: performanceEvidence, performanceHistory,
    syntheticJourneys: synthetic, journeyCoverage: syntheticCoverage, history, runHistory, testCases, testImpact: impact,
    clientExperiences: clientExperience, identifierConformance: identifierConformance(), requiredControls: controls, platformCapabilities: capabilities, layerCoverage,
    totals: {
      components: components.length,
      componentsWithExecutionEvidence,
      moneyPathComponents: components.filter(item => item.moneyPath).length,
      failingEvidence, missingEvidence, staleEvidence, unknownEvidence, unresolvedEvidence,
      requiredControls: controls.length,
      requiredControlGaps: controls.filter(item => item.state !== 'passed').length,
    },
    warnings,
  }
  fs.writeFileSync(out, JSON.stringify(report, null, 2))
  console.log(`[collect-test-intelligence] ${report.totals.componentsWithExecutionEvidence}/${report.totals.components} components with execution evidence -> ${out}`)
}

if (args.includes('--self-test')) {
  const assert = (actual, expected, label) => {
    if (actual !== expected) throw new Error(`${label}: expected ${expected}, got ${actual}`)
  }
  assert(classifyJUnitEvidence('test', 'com.openbank.payment.PaymentApiIT', 'openbank-payment-service'), 'integration', 'IT precedence')
  assert(classifyJUnitEvidence('test', 'com.openbank.customer.OnboardingE2E', 'openbank-customer-edge'), 'e2e', 'named E2E suite')
  assert(classifyJUnitEvidence('test', 'com.openbank.UnitTest', 'openbank-service'), 'unit', 'ordinary suite')
  assert(classifyJUnitEvidence('test', 'com.openbank.simulation.DstSimulationTest', 'openbank-simulation'), 'simulation', 'simulation suite')
  console.log('collect-test-intelligence self-test: classification evidence is preserved')
} else {
  main().catch(error => { console.error(error); process.exit(1) })
}
