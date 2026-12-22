// SPDX-License-Identifier: Apache-2.0

'use client'

// Holds the signed-in ADMIN's current legal elevation (if any) for the console. Read by useAuth to
// widen permissions while the elevation is live, and by the global banner. Non-admins never fetch.

import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react'
import { useSession } from 'next-auth/react'
import { ROLES } from '@/lib/auth/roles'
import { elevationSchema, isLive, type Elevation } from '@/lib/legal/elevation'

type ElevationState = { elevation: Elevation | null; refresh: () => Promise<void>; now: number }

export const ElevationContext = createContext<ElevationState | null>(null)

const POLL_MS = 30_000

export function ElevationProvider({ children }: { children: ReactNode }) {
  const { data: session } = useSession()
  const isAdmin = (session?.user?.roles ?? []).includes(ROLES.ADMIN)
  const [elevation, setElevation] = useState<Elevation | null>(null)
  const [now, setNow] = useState(() => Date.now())

  const refresh = useCallback(async () => {
    if (!isAdmin) { setElevation(null); return }
    try {
      const response = await fetch('/api/admin-elevation/current', { cache: 'no-store' })
      if (response.status !== 200) { setElevation(null); return }
      const parsed = elevationSchema.safeParse(await response.json())
      setElevation(parsed.success ? parsed.data : null)
    } catch {
      setElevation(null)
    }
  }, [isAdmin])

  useEffect(() => {
    void refresh()
    if (!isAdmin) return
    const poll = setInterval(() => { void refresh() }, POLL_MS)
    return () => clearInterval(poll)
  }, [isAdmin, refresh])

  // One-second tick drives the countdown and drops the widening the instant the expiry passes.
  useEffect(() => {
    if (!elevation) return
    const tick = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(tick)
  }, [elevation])

  const visible = elevation && (elevation.status === 'PENDING_APPROVAL' || isLive(elevation, now)) ? elevation : null
  return <ElevationContext.Provider value={{ elevation: visible, refresh, now }}>{children}</ElevationContext.Provider>
}

export function useElevation(): ElevationState {
  return useContext(ElevationContext) ?? { elevation: null, refresh: async () => {}, now: 0 }
}
