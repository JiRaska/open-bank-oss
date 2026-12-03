// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// The principal the console compares against maker/checker must equal what Quarkus OIDC records.

import { describe, expect, it } from 'vitest'
import { principalNameFromToken } from '@/lib/auth/principal'

/** An unsigned JWT with a UTF-8 payload, base64url-encoded the way an identity provider does. */
function token(claims: Record<string, unknown>): string {
  const b64url = (text: string) => {
    let binary = ''
    for (const byte of new TextEncoder().encode(text)) binary += String.fromCharCode(byte)
    return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
  }
  return `${b64url(JSON.stringify({ alg: 'none' }))}.${b64url(JSON.stringify(claims))}.x`
}

describe('principalNameFromToken', () => {
  it('decodes a non-ASCII name as UTF-8', () => {
    expect(principalNameFromToken(token({ preferred_username: 'Jiří Šťastný' }))).toBe('Jiří Šťastný')
  })

  it('resolves upn, then preferred_username, then sub', () => {
    expect(principalNameFromToken(token({ upn: 'u', preferred_username: 'p', sub: 's' }))).toBe('u')
    expect(principalNameFromToken(token({ preferred_username: 'p', sub: 's' }))).toBe('p')
    expect(principalNameFromToken(token({ sub: 's' }))).toBe('s')
  })

  it('decodes non-ASCII upn and sub too, and returns values exactly as issued', () => {
    expect(principalNameFromToken(token({ upn: 'žofie@bank.cz', preferred_username: 'p' }))).toBe('žofie@bank.cz')
    expect(principalNameFromToken(token({ sub: 'účet-ř' }))).toBe('účet-ř')
    expect(principalNameFromToken(token({ preferred_username: ' alice ' }))).toBe(' alice ')
    expect(principalNameFromToken(token({ upn: '', preferred_username: 'p' }))).toBe('p')
  })

  it('a missing or malformed token is null', () => {
    expect(principalNameFromToken(null)).toBeNull()
    expect(principalNameFromToken('not-a-jwt')).toBeNull()
    expect(principalNameFromToken('a.%%%.c')).toBeNull()
  })
})
