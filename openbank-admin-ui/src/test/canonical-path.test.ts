// SPDX-License-Identifier: Apache-2.0

import { describe, expect, it } from 'vitest'
import { canonicalPathname, canonicalUpstreamPath } from '@/lib/auth/canonicalPath'

describe('canonical BFF paths', () => {
  it('collapses encoded parents onto the SBOM document', () => {
    expect(canonicalUpstreamPath(['q', 'openbank', '%2e%2e', 'openbank', 'sbom'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', '..', 'openbank', 'sbom'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', '%73bom'])).toBe('/q/openbank/sbom')
    expect(canonicalPathname('/api/svc/ledger-service/q/openbank/%252e%252e/openbank/sbom'))
      .toBe('/api/svc/ledger-service/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', '%25252525252E%25252525252E', 'openbank', 'sbom']))
      .toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom%00'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom '])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom\t'])).toBe('/q/openbank/sbom')
    expect(canonicalPathname('/api/svc/ledger-service/q/openbank/sbom%00'))
      .toBe('/api/svc/ledger-service/q/openbank/sbom')
    expect(canonicalPathname('/api/prod-readiness%00')).toBe('/api/prod-readiness')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom;x=1'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom?x'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom#x'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom%3Fx'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom%23x'])).toBe('/q/openbank/sbom')
    expect(canonicalUpstreamPath(['q', 'openbank', 'sbom%3Bx=1'])).toBe('/q/openbank/sbom')
    expect(canonicalPathname('/api/svc/ledger-service/q/openbank/sbom;x=1'))
      .toBe('/api/svc/ledger-service/q/openbank/sbom')
    expect(canonicalPathname('/api/svc/ledger-service/q/openbank/sbom%3Fx'))
      .toBe('/api/svc/ledger-service/q/openbank/sbom')
  })

  it('leaves an ordinary service path unchanged', () => {
    expect(canonicalUpstreamPath(['api', 'v1', 'accounts'])).toBe('/api/v1/accounts')
  })
})
