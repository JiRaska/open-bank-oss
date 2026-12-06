// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

export type FilterValues<K extends string> = Partial<Record<K, string>>

/** Keeps the rows whose `pick(row, key)` equals every selected value. Empty selection keeps all. */
export function applyQueueFilters<T, K extends string>(rows: readonly T[], values: FilterValues<K>, pick: (row: T, key: K) => string): T[] {
  const active = (Object.entries(values) as [K, string | undefined][]).filter(([, v]) => v)
  return rows.filter(row => active.every(([key, value]) => pick(row, key) === value))
}

