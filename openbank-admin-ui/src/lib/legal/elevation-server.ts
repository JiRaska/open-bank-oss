// SPDX-License-Identifier: Apache-2.0

// Server-only read of the caller's current elevation from legal-process-service. Used by the
// legal BFF and the route guard to widen an ADMIN's roles while an elevation is live. Any failure
// (service down, 204, malformed body) answers null, so the admin keeps no legal access (fail closed).

import { ROLES } from '@/lib/auth/roles'
import { serverSvcUrl } from '@/lib/services/bff'
import { effectiveRoles, elevationSchema, type Elevation } from '@/lib/legal/elevation'

export const ELEVATION_UPSTREAM = {
  k8sName: 'legal-process-service', namespace: 'legal-process', port: 8191, overrideEnv: 'LEGAL_PROCESS_SERVICE_URL',
} as const

export function elevationUrl(path: string): string {
  const override = process.env[ELEVATION_UPSTREAM.overrideEnv]?.replace(/\/+$/, '')
  return override ? override + path : serverSvcUrl(ELEVATION_UPSTREAM.k8sName, ELEVATION_UPSTREAM.namespace, ELEVATION_UPSTREAM.port, path)
}

export async function fetchCurrentElevation(token: string): Promise<Elevation | null> {
  try {
    const response = await fetch(elevationUrl('/api/v1/admin-elevations/current'), {
      headers: { Authorization: 'Bearer ' + token },
      cache: 'no-store',
      redirect: 'error',
      signal: AbortSignal.timeout(5_000),
    })
    if (response.status !== 200) return null
    const parsed = elevationSchema.safeParse(await response.json())
    return parsed.success ? parsed.data : null
  } catch {
    return null
  }
}

/** Session roles widened by a live elevation; non-admins never trigger an upstream call. */
export async function serverEffectiveRoles(roles: string[], token: string | undefined): Promise<string[]> {
  if (!token || !roles.includes(ROLES.ADMIN)) return roles
  return effectiveRoles(roles, await fetchCurrentElevation(token))
}
