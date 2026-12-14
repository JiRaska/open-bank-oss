// SPDX-License-Identifier: Apache-2.0

import { describe, expect, it } from 'vitest'
import { replyDraftFitsUpload } from '@/lib/legal/reply-upload'

describe('reply draft upload size', () => {
  it('counts UTF-8 bytes for draft metadata and accepts the exact Gateway limit', () => {
    const metadata = { annotation: 'ř'.repeat(13), attachments: [{ contentBase64: '' }] }
    const remaining = 1024 * 1024 - Buffer.byteLength(JSON.stringify(metadata))
    const maximum = Math.floor(remaining / 4) * 3

    expect(remaining).toBe(maximum / 3 * 4)
    expect(replyDraftFitsUpload(metadata, [maximum])).toBe(true)
    expect(replyDraftFitsUpload(metadata, [maximum + 1])).toBe(false)
  })

  it('accounts for base64 padding on each file', () => {
    const metadata = { attachments: [{ contentBase64: '' }, { contentBase64: '' }] }
    const remaining = 1024 * 1024 - Buffer.byteLength(JSON.stringify(metadata))
    const maximum = Math.floor(remaining / 4) * 3

    expect(replyDraftFitsUpload(metadata, [3, maximum - 3])).toBe(true)
    expect(replyDraftFitsUpload(metadata, [1, maximum - 1])).toBe(false)
  })
})
