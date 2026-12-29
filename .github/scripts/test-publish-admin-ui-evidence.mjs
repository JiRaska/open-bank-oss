// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { DATASETS, parseArgs, publishDataset } from './publish-admin-ui-evidence.mjs'
import { ADMIN_UI_CONTENT_MAX_BYTES } from '../../openbank-admin-ui/src/lib/evidence/contentSnapshotLimits.ts'
import { TEST_INTELLIGENCE_SNAPSHOT_MAX_BYTES } from '../../openbank-admin-ui/src/lib/evidence/testIntelligenceSnapshot.ts'
import { workspaceCase, workspaceReport } from '../../openbank-admin-ui/e2e/fixtures/test-intelligence-workspace.ts'
import { collectAdminUiContent } from '../../openbank-admin-ui/scripts/collect-admin-ui-content.mjs'

const sha = 'b'.repeat(40)
const collectedAt = '2026-10-19T10:00:00.000Z'
const now = () => Date.parse('2026-10-19T10:05:00.000Z')
const env = { GITHUB_SHA: 'a'.repeat(40), EVIDENCE_SOURCE_SHA: sha, GITHUB_RUN_ID: '123', GITHUB_RUN_ATTEMPT: '1' }
const dimensions = Array.from({ length: 9 }, (_, index) => ({ code: `C${index + 1}`, name: `Dimension ${index + 1}` }))
const readiness = {
  schema_version: 1, generated_for: '2026-10-19', collected_at: collectedAt, source_sha: sha,
  scope: { kind: 'service-module-matrix-v1', service_count: 1, money_path_count: 0,
    roster_sha256: createHash('sha256').update('example:false').digest('hex') },
  dimensions,
  services: [{ service: 'example', money_path: false, gate: 'GO',
    scores: Object.fromEntries(dimensions.map(({ code }) => [code, 2])),
    evidence: Object.fromEntries(dimensions.map(({ code }) => [code, 'source evidence'])) }],
}
const security = { generatedAt: '2026-10-16T10:00:00.000Z', ...Object.fromEntries(
  ['netpol', 'freshness', 'credentials', 'fuzz', 'threatModels', 'mttr'].map(key => [key, { available: false, reason: 'unavailable' }]),
) }

function harness(body, publishEnv = env) {
  const directory = mkdtempSync(join(tmpdir(), 'admin-evidence-dataset-test-'))
  const file = join(directory, 'input.json')
  writeFileSync(file, JSON.stringify(body))
  const puts = []
  const execFileSync = (_command, args) => {
    assert.equal(args[0], 's3api')
    if (args[1] === 'list-objects-v2') return 'null'
    assert.equal(args[1], 'put-object')
    const value = flag => args[args.indexOf(flag) + 1]
    puts.push({ key: value('--key'), conditional: value('--if-none-match'), body: JSON.parse(readFileSync(value('--body'), 'utf8')) })
    return '{}'
  }
  return { puts, publish: (dataset, overrides = {}) => publishDataset({ dataset, file, bucket: 'fixture-evidence', env: publishEnv, now, execFileSync, ...overrides }), cleanup: () => rmSync(directory, { recursive: true, force: true }) }
}

test('closed dataset registry rejects arbitrary path and duplicate CLI dataset', () => {
  assert.deepEqual(Object.keys(DATASETS).sort(), ['content', 'gate-health', 'readiness', 'security-kpis', 'test-intelligence'])
  assert.throws(() => parseArgs(['--dataset', '../other']), /supported/)
  assert.throws(() => parseArgs(['--dataset', 'readiness', '--dataset', 'security-kpis']), /duplicate/)
})

test('content dataset is bound to its reviewed-source collection time and SHA fields', () => {
  assert.equal(DATASETS.content.collectedAt({ collectedAt }), collectedAt)
  assert.equal(DATASETS.content.snapshotSourceSha({ sourceSha: sha }), sha)
})

test('content publication uses only the versioned content prefix and preserves source provenance', async () => {
  const sourceSha = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim()
  const snapshot = JSON.parse(collectAdminUiContent({ sourceSha }).toString('utf8'))
  const h = harness(snapshot, { ...env, EVIDENCE_SOURCE_SHA: sourceSha })
  try {
    await h.publish('content', { now: () => Date.now() + 1_000 })
    assert.equal(h.puts.length, 2)
    assert.match(h.puts[0].key, /^admin-ui\/content\/domains-v1\/snapshots\/123-1-[a-f0-9]{64}\.json$/)
    assert.equal(h.puts[1].key, 'admin-ui/content/domains-v1/current.json')
    assert.equal(h.puts[1].body.collectedAt, snapshot.collectedAt)
    assert.equal(h.puts[1].body.sourceSha, sourceSha)
    assert.ok(h.puts.every(put => put.key !== 'admin-ui/content/current.json'), 'legacy reader pointer is untouched')
    assert.ok(h.puts.every(put => put.conditional === '*'))
  } finally { h.cleanup() }
})

for (const [dataset, body, timestamp] of [['readiness', readiness, collectedAt], ['security-kpis', security, security.generatedAt]]) {
  test(`${dataset} preserves producer time and checked-out source SHA with a fixed object prefix`, () => {
    const h = harness(body)
    try {
      h.publish(dataset, { prefix: 'other/prefix' })
      assert.equal(h.puts.length, 2)
      assert.match(h.puts[0].key, new RegExp(`^admin-ui/${dataset}/snapshots/123-1-[a-f0-9]{64}\\.json$`))
      assert.equal(h.puts[1].key, `admin-ui/${dataset}/current.json`)
      assert.equal(h.puts[1].body.collectedAt, timestamp)
      const expectedTtl = dataset === 'security-kpis' ? 8 * 24 * 60 * 60 * 1000 : 60 * 60 * 1000
      assert.equal(Date.parse(h.puts[1].body.expiresAt) - now(), expectedTtl)
      assert.equal(h.puts[1].body.sourceSha, sha)
      assert.ok(h.puts.every(put => put.conditional === '*'))
    } finally { h.cleanup() }
  })
}

test('readiness source mismatch fails before any write', () => {
  const h = harness({ ...readiness, source_sha: 'c'.repeat(40) })
  try {
    assert.throws(() => h.publish('readiness'), /source SHA does not match/)
    assert.equal(h.puts.length, 0)
  } finally { h.cleanup() }
})

test('malformed data cannot publish into any dataset', async () => {
  const h = harness({})
  try {
    for (const dataset of Object.keys(DATASETS)) {
      if (dataset === 'content') await assert.rejects(h.publish(dataset), /schema validation/)
      else assert.throws(() => h.publish(dataset), /schema validation/)
    }
    assert.equal(h.puts.length, 0)
  } finally { h.cleanup() }
})


test('complete repository corpus above two MiB publishes only under the versioned content prefix', async () => {
  const sourceSha = execFileSync('git', ['rev-parse', 'HEAD'], { encoding: 'utf8' }).trim()
  const snapshot = JSON.parse(collectAdminUiContent({ sourceSha, includeRepositoryDocumentation: true }))
  assert.ok(Buffer.byteLength(JSON.stringify(snapshot)) > 2 * 1024 * 1024)
  const h = harness(snapshot, { ...env, EVIDENCE_SOURCE_SHA: sourceSha })
  try {
    await h.publish('content', { now: () => Date.now() + 1_000 })
    assert.equal(h.puts.length, 2)
    assert.match(h.puts[0].key, /^admin-ui\/content\/domains-v1\/snapshots\//)
    assert.equal(h.puts[1].key, 'admin-ui/content/domains-v1/current.json')
    assert.equal(h.puts[1].body.sourceSha, sourceSha)
  } finally { h.cleanup() }
})

test('content and test provenance remain bounded while small datasets retain two MiB limits', async () => {
  const tooLargeForOthers = harness({ padding: 'x'.repeat(2 * 1024 * 1024) })
  try {
    for (const dataset of Object.keys(DATASETS).filter(name => !['content', 'test-intelligence'].includes(name))) {
      assert.throws(() => tooLargeForOthers.publish(dataset), /input exceeds size limit/)
    }
    assert.equal(tooLargeForOthers.puts.length, 0)
  } finally { tooLargeForOthers.cleanup() }
  const withinContentLimit = harness({ padding: 'x'.repeat(ADMIN_UI_CONTENT_MAX_BYTES - 1024) })
  try {
    // The size is accepted, so the rejection comes from the schema.
    await assert.rejects(withinContentLimit.publish('content'), /schema validation/)
    assert.equal(withinContentLimit.puts.length, 0)
  } finally { withinContentLimit.cleanup() }
  const tooLargeForContent = harness({ padding: 'x'.repeat(ADMIN_UI_CONTENT_MAX_BYTES) })
  try {
    await assert.rejects(tooLargeForContent.publish('content'), /input exceeds size limit/)
    assert.equal(tooLargeForContent.puts.length, 0)
  } finally { tooLargeForContent.cleanup() }
  const tooLargeForTests = harness({ padding: 'x'.repeat(TEST_INTELLIGENCE_SNAPSHOT_MAX_BYTES) })
  try {
    assert.throws(() => tooLargeForTests.publish('test-intelligence'), /input exceeds size limit/)
    assert.equal(tooLargeForTests.puts.length, 0)
  } finally { tooLargeForTests.cleanup() }
})

test('publishes the full test roster with bounded run provenance beyond two MiB', () => {
  const snapshot = workspaceReport({ testCases: Array.from({ length: 2000 }, (_, index) => ({
    ...workspaceCase, fingerprint: `capacity-${index}`, observations: 10,
    recentRuns: Array.from({ length: 10 }, (_, runIndex) => ({ state: 'passed', durationMs: 12, run: {
      ...workspaceCase.lastRun, id: String(101 - runIndex), url: `https://github.com/JiRaska/open-bank-oss/actions/runs/${101 - runIndex}`,
      observedAt: new Date(Date.parse(workspaceCase.lastObservedAt) - runIndex * 60_000).toISOString(),
    } })),
  })) })
  const bytes = Buffer.byteLength(JSON.stringify(snapshot))
  assert.ok(bytes > 2 * 1024 * 1024)
  assert.ok(bytes < TEST_INTELLIGENCE_SNAPSHOT_MAX_BYTES)
  const h = harness(snapshot)
  try {
    h.publish('test-intelligence', { now: () => Date.now() + 1_000 })
    assert.equal(h.puts.length, 2)
    assert.match(h.puts[0].key, /^admin-ui\/test-intelligence\/snapshots\//)
    assert.equal(h.puts[0].body.testCases.length, 2000)
    assert.equal(h.puts[1].key, 'admin-ui/test-intelligence/current.json')
  } finally { h.cleanup() }
})
