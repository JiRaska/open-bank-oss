// SPDX-License-Identifier: Apache-2.0

/** Resolve the principal claim used by Quarkus OIDC from a JWT payload. */
export function principalNameFromToken(token: string | null | undefined): string | null {
  if (!token) return null
  const part = token.split('.')[1]
  if (!part) return null
  try {
    const base64 = part.replace(/-/g, '+').replace(/_/g, '/').padEnd(Math.ceil(part.length / 4) * 4, '=')
    // atob yields one char per byte (Latin-1); the JWT payload is UTF-8, so decode the bytes, or a
    // non-ASCII name ("Jiří") would never equal the principal the server records.
    const bytes = Uint8Array.from(atob(base64), c => c.charCodeAt(0))
    const claims = JSON.parse(new TextDecoder().decode(bytes)) as Record<string, unknown>
    // Same claim order as Quarkus OIDC's default principal resolution (upn, preferred_username,
    // sub). The value is returned exactly as issued: no normalisation is claimed to match the server.
    for (const key of ['upn', 'preferred_username', 'sub']) {
      const value = claims[key]
      if (typeof value === 'string' && value.length > 0) return value
    }
    return null
  } catch {
    return null
  }
}
