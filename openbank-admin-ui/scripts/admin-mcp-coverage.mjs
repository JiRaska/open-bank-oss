// SPDX-License-Identifier: Apache-2.0
// ADR-0224 D6. Source inventory only. No discovery, user data or grants.
// node scripts/admin-mcp-coverage.mjs --csv > /tmp/admin-mcp.csv
// --check compares the reviewed surface. Inspect the --update diff on every change.
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'

const root = resolve(import.meta.dirname, '..')
const baseline = join(root, 'scripts/admin-mcp-surface.txt')
const verbs = new Set(['GET', 'POST', 'PATCH', 'PUT', 'DELETE', 'OPTIONS', 'HEAD'])
const controls = new Set(['onClick', 'onSubmit', 'onSelect', 'onConfirm', 'onAction', 'formAction'])
const compare = (a, b) => a < b ? -1 : a > b ? 1 : 0

export function inspectFile(file, source) {
  const tree = ts.createSourceFile(file, source, ts.ScriptTarget.Latest, false)
  const rows = []
  function add(kind, id, node) {
    const line = tree.getLineAndCharacterOfPosition(node.getStart(tree)).line + 1
    rows.push({ kind, id, file, line })
  }
  if (file.startsWith('src/lib/')) {
    function definition(node) {
      // Inbox suggestions refer to already registered adapters by name.
      if (file === 'src/lib/agent/actions/approvals.ts' && ts.isCallExpression(node)
        && ts.isIdentifier(node.expression) && node.expression.text === 'add') return
      if (file.startsWith('src/lib/agent/actions/') && ts.isStringLiteral(node)
        && /^admin\.(form|approvals|bulk)\.[a-zA-Z0-9._-]+$/.test(node.text) && !node.text.endsWith('.')) {
        add('embedded', node.text, node)
      } else if (!file.startsWith('src/lib/agent/actions/') && ts.isPropertyAssignment(node) && node.name.getText(tree) === 'name') {
        const expression = node.initializer
        const options = ts.isConditionalExpression(expression) ? [expression.whenTrue, expression.whenFalse] : [expression]
        for (const option of options) {
          if (ts.isStringLiteral(option) && option.text.startsWith('admin.')) add('embedded', option.text, option)
        }
      }
      if (ts.isCallExpression(node) && node.expression.getText(tree) === 'workflow'
        && node.arguments.length && ts.isStringLiteral(node.arguments[0])) {
        add('embedded', node.arguments[0].text, node)
      }
      ts.forEachChild(node, definition)
    }
    definition(tree)
  }
  const route = dirname(file).slice('src/app'.length).replace(/\/\([^/]+\)/g, '') || '/'
  if (file.startsWith('src/app/') && /\/page\.[jt]sx?$/.test(file)) add('page', route, tree)
  if (file.startsWith('src/app/') && /\/route\.[jt]sx?$/.test(file)) {
    const before = rows.length
    function method(node) {
      if (node && verbs.has(node.text)) add('http', node.text + ' ' + route, node)
    }
    for (const statement of tree.statements) {
      if (ts.isExportDeclaration(statement) && statement.exportClause && ts.isNamedExports(statement.exportClause)) {
        statement.exportClause.elements.forEach(entry => method(entry.name))
      }
      if (!statement.modifiers?.some(mod => mod.kind === ts.SyntaxKind.ExportKeyword)) continue
      if (ts.isFunctionDeclaration(statement)) method(statement.name)
      if (ts.isVariableStatement(statement)) {
        for (const { name } of statement.declarationList.declarations) {
          if (ts.isObjectBindingPattern(name)) name.elements.forEach(entry => method(entry.name))
          else method(name)
        }
      }
    }
    if (rows.length === before) add('unresolved-http', route, tree)
  }
  function visit(node) {
    if (ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) {
      const tag = node.tagName.getText(tree)
      if (tag === 'form') add('control', 'form', node)
      for (const attr of node.attributes.properties) {
        if (ts.isJsxAttribute(attr) && controls.has(attr.name.text)) {
          const handler = attr.initializer?.expression
          const ref = handler && (ts.isIdentifier(handler) || ts.isPropertyAccessExpression(handler))
            ? handler.getText(tree) : 'inline'
          add('control', [tag, attr.name.text, ref].join('.'), attr)
        }
      }
    }
    ts.forEachChild(node, visit)
  }
  if (file.endsWith('x')) visit(tree)
  return rows
}

// Keep each channel distinct even if literal names overlap. Include the current
// Kotlin constant references so a new unresolved declaration fails the check.
export function registryRows(service, source, constants) {
  const file = registryDir(service) + '/McpToolRegistry.kt'
  const rows = []
  const pattern = /^\s*(?:name\s*=\s*("[\w.-]+"|[\w.]+)|([\w.]+)\.DEFINITION),?\s*$/gm
  for (const match of source.matchAll(pattern)) {
    const value = match[1] ?? match[2] + '.NAME'
    const id = value.startsWith('"') ? value.slice(1, -1) : constants.get(value)
    if (!id) throw new Error('Review unresolved tool declaration ' + value + ' in ' + file)
    rows.push({ kind: service, id, file, line: source.slice(0, match.index).trimEnd().split('\n').length + 1 })
  }
  if (!rows.length) throw new Error('Empty tool registry in ' + file)
  return rows
}

function registryDir(service) {
  return '../openbank-' + service + '-service/src/main/kotlin/com/openbank/' + service + '/application'
}

function tools(service) {
  const dir = registryDir(service)
  const read = name => readFileSync(join(root, dir, name + '.kt'), 'utf8')
  const constants = new Map()
  if (service === 'agent') {
    for (const name of ['ProductAuthoringTools', 'AmlDecisionProposalTool', 'SanctionsReviewTool']) {
      for (const [, key, value] of read(name).matchAll(/const val (\w+) = "([\w.-]+)"/g)) {
        constants.set(name + '.' + key, value)
      }
    }
    constants.set('AML_PROPOSE_DECISION', constants.get('AmlDecisionProposalTool.NAME'))
  }
  return registryRows(service, read('McpToolRegistry'), constants)
}

export function inventory() {
  const rows = []
  for (const dir of ['src/app', 'src/components']) {
    for (const path of readdirSync(join(root, dir), { recursive: true }).sort()) {
      if (!/\.[jt]sx$|(?:^|\/)(?:route|page)\.[jt]s$/.test(path) || /\.(?:test|stories|spec)\./.test(path)) continue
      const file = dir + '/' + path
      rows.push(...inspectFile(file, readFileSync(join(root, file), 'utf8')))
    }
  }
  const actions = 'src/lib/agent/actions'
  const modules = readdirSync(join(root, actions)).filter(path => path.endsWith('.ts')).map(path => actions + '/' + path)
  for (const file of ['src/lib/navigation/operatorMcp.ts', 'src/lib/agent/operatorWorkflows.ts', ...modules]) {
    rows.push(...inspectFile(file, readFileSync(join(root, file), 'utf8')))
  }
  return [...rows, ...tools('agent'), ...tools('mcp')]
}

// Line shifts do not change the snapshot. Repeated controls keep their multiplicity.
export function snapshot(rows) {
  const groups = new Map()
  for (const { file, id } of rows) {
    if (!groups.has(file)) groups.set(file, [])
    groups.get(file).push(id)
  }
  return [...groups.keys()].sort(compare).map(file => file + '\t' + groups.get(file).sort(compare).join(' ')).join('\n') + '\n'
}

export function csv(rows) {
  const quote = value => '"' + String(value).replaceAll('"', '""') + '"'
  const lines = rows.map(({ kind, id, file, line }) =>
    [kind, id, file, line, 'unverified'].map(quote).join(','))
  return ['kind,identifier,file,line,operator_parity', ...lines].join('\r\n') + '\r\n'
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const rows = inventory()
  const mode = process.argv[2] ?? '--csv'
  if (mode === '--csv') process.stdout.write(csv(rows))
  else if (mode === '--update') writeFileSync(baseline, snapshot(rows))
  else if (mode === '--check') {
    if (snapshot(rows) !== readFileSync(baseline, 'utf8')) {
      throw new Error('Admin MCP surface changed. Review workflow parity and inspect the diff after node scripts/admin-mcp-coverage.mjs --update')
    }
    console.log('Admin MCP source inventory matches the snapshot. Runtime parity requires separate role tests.')
  } else throw new Error('Use --csv, --check or --update')
}
