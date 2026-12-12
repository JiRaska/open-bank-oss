import { readFileSync } from 'node:fs'
import path from 'node:path'
import { describe, expect, it } from 'vitest'

const read = () => readFileSync(path.join(process.cwd(), 'src/app/system/tests/page.tsx'), 'utf8')
const root = () => path.resolve(process.cwd(), '..')

describe('Test Intelligence performance coverage scope', () => {
  it('keeps declared, executed, and undeclared performance scope visible', () => {
    const source = read()

    expect(source).toContain("const declaredComponents = new Set(report.performance.flatMap(row => row.component ? [row.component] : []))")
    expect(source).toContain("const executed = report.performance.filter(row => row.state === 'passed' || row.state === 'failed').length")
    expect(source).toContain("const undeclared = report.components.filter(component => !declaredComponents.has(component.component)).length")
    expect(source).toContain("t('Rozsah výkonnostních důkazů', 'Performance evidence scope')")
    expect(source).toContain("t('komponent bez deklarovaného scénáře', 'components without a declared scenario')")
  })

  it('does not describe the blocked money-path smoke as a running scheduled measurement', () => {
    const scenarios = readFileSync(path.join(root(), 'perf/scenarios.yaml'), 'utf8')
    const workflow = readFileSync(path.join(root(), '.github/workflows/perf-gate.yml'), 'utf8')

    expect(scenarios).toContain('id: money-path-smoke')
    expect(scenarios).toContain('execution_mode: planned-read-only-sandbox')
    expect(scenarios).toContain('an AUTHENTICATED cross-service read against a configured sandbox')
    expect(scenarios).toContain('an isolated money-path sandbox target reachable from a GitHub-hosted runner')
    // The declared scope is a living list (money-path read lanes join it); pin the two v1
    // members rather than the exact literal so a scope addition does not rewrite this guard.
    const declared = workflow.match(/DECLARED = \[([\s\S]*?)\]/)
    expect(declared).not.toBeNull()
    expect(declared![1]).toContain('"openbank-product-catalog"')
    expect(declared![1]).toContain('"openbank-flaky-test-hunter"')
  })

  it('refuses to turn an authorization rejection into money-path latency evidence', () => {
    const smoke = readFileSync(path.join(root(), 'perf/k6/money-path-smoke.js'), 'utf8')
    const workflow = readFileSync(path.join(root(), '.github/workflows/perf-baseline.yml'), 'utf8')

    expect(smoke).toContain('http.expectedStatuses(200)')
    expect(smoke).not.toContain('http.expectedStatuses(200, 401)')
    expect(smoke).toContain('"checks": ["rate==1.0"]')
    expect(smoke).toContain('"ledger journals 200"')
    expect(smoke).toContain('"txn list 200"')
    expect(smoke).not.toContain('"ledger journals 200|401"')
    expect(smoke).not.toContain('"txn list 200|401"')
    expect(smoke).toContain('Authorization: `Bearer ${__ENV.PERF_READ_TOKEN || ""}`')
    expect(workflow).toContain('PERF_READ_TOKEN: ${{ secrets.PERF_READ_TOKEN }}')
    // The k6 step hands the token to the runner via env:, and the runner (not the workflow)
    // forwards it into the container with `--env` and refuses to run without it.
    const runner = readFileSync(path.join(root(), '.github/scripts/run-k6-advisory-baseline.py'), 'utf8')
    const k6Step = workflow.slice(workflow.indexOf('- name: Run k6 baseline'))
    expect(k6Step.split('\n- name:')[0].split('\n      - name:')[0]).toContain('PERF_READ_TOKEN: ${{ env.PERF_READ_TOKEN }}')
    expect(k6Step).toContain('run-k6-advisory-baseline.py')
    expect(runner).toContain("'PERF_READ_TOKEN'")
    expect(runner).toContain("command += ['--env', name]")
    // Missing configuration is decided by the runner (#15636): it emits run=false plus a reason,
    // the workflow carries that reason into the not-run envelope, and the money-path job fails.
    expect(runner).toContain("'Missing authenticated target or required seeded fixture configuration: '")
    expect(workflow).toContain('--performance-not-run-detail "${{ steps.target.outputs.reason }}"')
    expect(workflow).toContain('- name: Require configured money-path target')
  })

  it('keeps cross-layer gaps reachable and bounds their initial rendering', () => {
    const source = read()

    expect(source).toContain("function EvidenceGapQueue")
    expect(source).toContain("t('Fronta skutečných mezer důkazů', 'Real evidence-gap queue')")
    expect(source).toContain("row.plan?.blocker")
    expect(source).toContain("platform.runtime !== 'passed'")
    expect(source).toContain('<EvidenceGapQueue report={full} selectTab={setTab} />')
    expect(source).toContain("{gaps.slice(0, visibleLimit).map(gap =>")
    expect(source).toContain('setVisibleLimit(visibleLimit + 25)')
    expect(source).toContain('attention={(openComponent, openRuns) =>')
    expect(source).toContain('<TestAttentionList report={full}')
    expect(source).not.toContain('gaps.slice(0, 12)')
  })
})
