// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict'
import test from 'node:test'
import { csv, inspectFile, registryRows, snapshot } from './admin-mcp-coverage.mjs'

test('dynamic pages and direct controls retain source evidence without loading UI modules', () => {
  const rows = inspectFile('src/app/(backoffice)/aml/[id]/page.tsx', `
    // <Button onClick={ignore} />
    export default function Detail() {
      return <form onSubmit={save}><Button onClick={() => review()}/></form>
    }`)
  assert.deepEqual(rows.map(row => row.id), ['/aml/[id]', 'form', 'form.onSubmit.save', 'Button.onClick.inline'])
  assert.equal(rows.at(-1).line, 4)
})

test('inventory groups method exports without interpreting catch-all routes as discrete actions', () => {
  const rows = inspectFile('src/app/api/[...path]/route.ts', `
    export const { GET, POST } = handlers
    export const PUT = forward
    export async function DELETE() {}
    export { run as PATCH }
    function HEAD() {}
  `)
  assert.deepEqual(rows.map(row => row.id), ['GET', 'POST', 'PUT', 'DELETE', 'PATCH'].map(v => v + ' /api/[...path]'))
  assert.equal(inspectFile('src/app/api/x/route.ts', 'export * from "./handler"')[0].kind, 'unresolved-http')
})

test('snapshot tolerates formatting and detects handler changes, added and removed controls', () => {
  const scan = s => snapshot(inspectFile('src/components/Filter.tsx', s))
  const button = '<button onClick={apply} />'
  assert.equal(scan(button), scan('\n' + button))
  assert.notEqual(scan(button), scan(button.replace('apply', 'clear')))
  assert.notEqual(scan(button), scan('<>' + button + button + '</>'))
  assert.notEqual(scan(button), scan(''))
})

test('registry declarations preserve channel distinction and require resolvable names', () => {
  const staff = registryRows('mcp', 'name = "same",', new Map())
  const agent = registryRows('agent', 'name = Tools.CHECK,', new Map([['Tools.CHECK', 'same']]))
  assert.notEqual(snapshot(staff), snapshot(agent))
  assert.throws(() => registryRows('agent', 'name = NEW,', new Map()), /unresolved/)
  assert.throws(() => registryRows('mcp', '', new Map()), /Empty/)
  assert.match(csv([...staff, ...agent]), /"same".*"unverified"/)
})

test('CSV escapes evidence paths containing quotes or commas', () => {
  const data = csv(inspectFile('src/app/a,"x"/page.tsx', 'export default Page'))
  assert.match(data, /"src\/app\/a,""x""\/page.tsx"/)
})

test('approval suggestions do not count as additional registrations', () => {
  const rows = inspectFile('src/lib/agent/actions/approvals.ts', `
    add('admin.approvals.pending', { id }, 'request')
    const operation = { name: 'admin.approvals.pending' }
  `)
  assert.deepEqual(rows.map(row => row.id), ['admin.approvals.pending'])
})

test('embedded tools include both direct and workflow definitions', () => {
  const rows = inspectFile('src/lib/agent/tools.ts', `
    const tools = [{name: 'admin.ui.search'}, workflow('admin.aml.case', 'Review')]
  `)
  assert.deepEqual(rows.map(row => row.id), ['admin.ui.search', 'admin.aml.case'])
})
