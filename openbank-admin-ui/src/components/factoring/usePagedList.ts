// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import type { z } from 'zod'
import type { UnavailableKind } from '@/components/feedback/DataUnavailable'
import { getJson } from '@/lib/services/resourceClient'
import { factoringUrl, PAGE_SIZE } from './api'

/** One server-paged list. A late answer for an old filter is dropped. */
export function usePagedList<T>(path: string, filter: Record<string, string>, schema: z.ZodType<{ items: T[]; hasMore: boolean }>) {
  const [items, setItems] = useState<T[] | null>(null)
  const [hasMore, setHasMore] = useState(false)
  const [busy, setBusy] = useState(false)
  const [unavailable, setUnavailable] = useState<UnavailableKind | null>(null)
  const request = useRef(0)
  const query = JSON.stringify(filter)

  const load = useCallback(async (offset: number) => {
    const current = ++request.current
    setBusy(true)
    const result = await getJson(
      factoringUrl(path, { ...(JSON.parse(query) as Record<string, string>), offset: String(offset), limit: String(PAGE_SIZE) }), schema,
    )
    if (current !== request.current) return
    setBusy(false)
    if (!result.ok) { setUnavailable(result.kind); return }
    setUnavailable(null)
    setHasMore(result.data.hasMore)
    setItems(previous => (offset === 0 ? result.data.items : [...(previous ?? []), ...result.data.items]))
  }, [path, query, schema])

  useEffect(() => { void load(0) }, [load])

  return { items, hasMore, busy, unavailable, reload: () => load(0), loadMore: () => load(items?.length ?? 0) }
}
