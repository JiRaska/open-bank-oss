// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { describe, expect, it } from 'vitest'
import { foldFindings, rateByScore } from '@/lib/security/vulnPosture'

const row = (vuln_id: string, vuln_score?: string) =>
  ({ metric: { vuln_id, severity: 'Unknown', namespace: 'a', image_repository: 'x', ...(vuln_score === undefined ? {} : { vuln_score }) }, value: 1 })

describe('rateByScore (ADR-0408 D3)', () => {
  it('places a finding without a severity by its CVSS score', () => {
    const { rated, unrated } = rateByScore([row('a', '9'), row('b', '8.9'), row('c', '7'), row('d', '6.9'), row('e', '2.1')])
    expect(rated.map(r => r.metric.severity)).toEqual(['Critical', 'High', 'High', 'Medium', 'Medium'])
    expect(unrated).toEqual([])
    expect(foldFindings(rated, { fleet: {}, components: {} }, null).findings).toHaveLength(5)
  })

  it('keeps a finding without a usable score as unrated instead of dropping it', () => {
    const { rated, unrated } = rateByScore([row('a'), row('b', ''), row('c', '0'), row('d', 'n/a')])
    expect(rated).toEqual([])
    expect(unrated.map(r => r.metric.vuln_id)).toEqual(['a', 'b', 'c', 'd'])
  })
})
