// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Every call goes through the BFF (ADR-0056) with the signed-in person's own token, so the service
// records the real verifier and approver and can compare the two people.
import { useRef } from 'react'
import type { z } from 'zod'
import { svcUrl } from '@/lib/services/bff'

export const PAGE_SIZE = 25

export const factoringUrl = (path: string, query?: Record<string, string>) =>
  svcUrl('factoring-service', `/api/v1/factoring${path}`, query)

export type CommandResult<T> =
  | { ok: true; data: T }
  | { ok: false; kind: 'refused' | 'forbidden' | 'signed_out' | 'unknown' | 'unverified'; message: string | null }

export async function postCommand<T>(
  path: string, body: unknown, schema: z.ZodType<T>, idempotencyKey: string,
): Promise<CommandResult<T>> {
  try {
    const response = await fetch(factoringUrl(path), {
      method: 'POST',
      headers: { 'content-type': 'application/json', 'idempotency-key': idempotencyKey },
      body: JSON.stringify(body ?? {}),
    })
    if (response.ok) {
      const parsed = schema.safeParse(await response.json())
      return parsed.success ? { ok: true, data: parsed.data } : { ok: false, kind: 'unknown', message: null }
    }
    if (response.status === 401) return { ok: false, kind: 'signed_out', message: null }
    if (response.status === 403) return { ok: false, kind: 'forbidden', message: null }
    if ([400, 404, 409, 422].includes(response.status)) {
      const payload = await response.json().catch(() => null) as { message?: unknown } | null
      return { ok: false, kind: 'refused', message: typeof payload?.message === 'string' ? payload.message : null }
    }
    return { ok: false, kind: 'unknown', message: null }
  } catch {
    return { ok: false, kind: 'unknown', message: null }
  }
}

/**
 * Sends one command with one key per intention. When the outcome is unknown the same key is used for
 * the next attempt, so the service answers with the first result instead of booking it twice.
 * [seen] is what the person saw when sending, such as the number of bookings. Once a reload shows the
 * lost command was done, the same amount again is a new intention and gets a new key.
 */
export function useCommand() {
  const keys = useRef(new Map<string, string>())
  return async <T>(path: string, body: unknown, schema: z.ZodType<T>, seen: string | number = ''): Promise<CommandResult<T>> => {
    const intention = `${path} ${seen} ${JSON.stringify(body ?? {})}`
    const key = keys.current.get(intention) ?? globalThis.crypto.randomUUID()
    keys.current.set(intention, key)
    const result = await postCommand(path, body, schema, key)
    if (result.ok || result.kind !== 'unknown') keys.current.delete(intention)
    return result
  }
}
