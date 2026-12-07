// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// ADR-0384 D4: per-client figures folded from the daily gold marts.

import { describe, expect, it } from 'vitest'
import { clientWarehouseStats, trailingWindow } from '@/lib/delegations/mcpOperator'

describe('clientWarehouseStats', () => {
  it('sums the window per client and ranks the deny mix', () => {
    const stats = clientWarehouseStats(
      [
        { client_id: 'a', calls: '10', rejects: 2, proposals_created: 2, proposals_approved: 1 },
        { client_id: 'a', calls: 5, rejects: 0, proposals_created: 0, proposals_approved: 0 },
        { client_id: 'b', calls: 1, rejects: 0, proposals_created: 0, proposals_approved: 0 },
      ],
      [
        { client_id: 'a', reject_layer: 'token', reject_reason: 'expired', rejects: 1 },
        { client_id: 'a', reject_layer: 'dpop', reject_reason: 'replay', rejects: 3 },
        { client_id: 'a', reject_layer: 'token', reject_reason: 'expired', rejects: 1 },
      ],
    )
    expect(stats.get('a')).toMatchObject({ calls: 15, rejects: 2, approvalRate: 0.5 })
    expect(stats.get('a')!.denyMix).toEqual([{ reason: 'dpop/replay', count: 3 }, { reason: 'token/expired', count: 2 }])
    expect(stats.get('b')!.approvalRate).toBeNull()
  })

  it('a 30-day window ends today and spans 30 days inclusive', () => {
    expect(trailingWindow(30, new Date('2026-12-02T10:00:00Z'))).toEqual({ from: '2026-11-03', to: '2026-12-02' })
  })
})
