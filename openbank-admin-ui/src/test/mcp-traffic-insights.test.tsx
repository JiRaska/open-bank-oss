// SPDX-License-Identifier: Apache-2.0
import { fireEvent, render, screen } from '@testing-library/react'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { parse } from 'yaml'
import { expect, it } from 'vitest'
import { McpTrafficInsights } from '@/components/delegations/McpTrafficInsights'
import { LanguageProvider } from '@/lib/i18n/LanguageContext'

it('opens the provisioned dashboard and switches its panels and detail link to the same traffic source', () => {
  const manifest = parse(readFileSync(resolve(__dirname,
    '../../../openbank-infra/gitops/components/observability/dashboard-openbank-customer-mcp.yaml'), 'utf8'))
  const dashboard = JSON.parse(manifest.data['openbank-customer-mcp.json'])
  const variable = dashboard.templating.list.find((item: { name: string }) => item.name === 'synthetic')
  expect(variable.current.value).toBe('false')
  expect(dashboard.panels.map((panel: { id: number }) => panel.id)).toEqual([1, 2, 3])
  for (const panel of dashboard.panels) expect(panel.targets[0].expr).toContain('synthetic="$synthetic"')

  render(<LanguageProvider initialLanguage="en"><McpTrafficInsights /></LanguageProvider>)
  const details = screen.getByRole('link', { name: 'Detailed analysis' })
  expect(details.getAttribute('href')).toContain(`/tools/grafana/d/${dashboard.uid}?`)
  expect(details.getAttribute('href')).toContain('var-synthetic=false')
  fireEvent.click(screen.getByRole('button', { name: /Customer MCP traffic/ }))
  const panel = () => screen.getByTitle('Tool calls').getAttribute('src')
  expect(panel()).toContain(`/tools/grafana/d-solo/${dashboard.uid}?`)
  expect(panel()).toContain('var-synthetic=false')
  fireEvent.change(screen.getByRole('combobox', { name: 'Traffic source' }), { target: { value: 'true' } })
  expect(panel()).toContain('var-synthetic=true')
  expect(details.getAttribute('href')).toContain('var-synthetic=true')
})
