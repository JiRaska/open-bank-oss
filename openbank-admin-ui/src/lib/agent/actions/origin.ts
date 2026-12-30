// SPDX-License-Identifier: Apache-2.0
import type { NextRequest } from 'next/server'

export function sameOrigin(req: NextRequest) {
  const site = req.headers.get('sec-fetch-site')
  if (site) return site === 'same-origin'
  try {
    return new URL(process.env.NEXTAUTH_URL ?? '').origin === req.headers.get('origin')
  } catch {
    return false
  }
}


// Limit the bytes read even when the request uses chunked transfer encoding.
// The largest typed policy document is 16 KiB before JSON escaping.
export async function boundedBody(req: Request) {
  const maxBytes = 128 * 1024
  if (!req.body || Number(req.headers.get('content-length')) > maxBytes) return null
  const reader = req.body.getReader()
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let size = 0
  let text = ''
  try {
    while (true) {
      const part = await reader.read()
      if (part.done) break
      size += part.value.byteLength
      if (size > maxBytes) {
        void reader.cancel().catch(() => undefined)
        return null
      }
      text += decoder.decode(part.value, { stream: true })
    }
    return JSON.parse(text + decoder.decode())
  } catch {
    return null
  } finally {
    reader.releaseLock()
  }
}
