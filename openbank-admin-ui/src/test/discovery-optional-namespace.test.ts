// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest'

vi.mock('@/lib/evidence/contentSource', () => ({ readAdminUiContentSnapshot: vi.fn() }))
import { collectServiceDiscovery } from '@/lib/discovery'

const originalRequired = process.env.OPENBANK_NAMESPACES
const originalOptional = process.env.OPENBANK_OPTIONAL_NAMESPACES

afterEach(() => {
  if (originalRequired === undefined) delete process.env.OPENBANK_NAMESPACES
  else process.env.OPENBANK_NAMESPACES = originalRequired
  if (originalOptional === undefined) delete process.env.OPENBANK_OPTIONAL_NAMESPACES
  else process.env.OPENBANK_OPTIONAL_NAMESPACES = originalOptional
})

describe('optional service discovery namespaces', () => {
  it('only queries the additional namespace after it is configured', async () => {
    process.env.OPENBANK_NAMESPACES = 'accounts'
    delete process.env.OPENBANK_OPTIONAL_NAMESPACES
    const paths: string[] = []
    const list = async (path: string) => {
      paths.push(path)
      return { items: [] }
    }
    expect((await collectServiceDiscovery(list)).status).toBe('complete')
    expect(paths.some(path => path.includes('/operational-resilience/'))).toBe(false)
    process.env.OPENBANK_OPTIONAL_NAMESPACES = 'operational-resilience,accounts'
    paths.length = 0
    expect((await collectServiceDiscovery(list)).status).toBe('complete')
    expect(paths.filter(path => path.includes('/operational-resilience/'))).toHaveLength(2)
    expect(paths.filter(path => path.includes('/accounts/'))).toHaveLength(2)
  })
})
