// SPDX-License-Identifier: Apache-2.0
'use client'

import { useSession } from 'next-auth/react'
import { hasPermission, ROLES } from '@/lib/auth/roles'

// Remount the whole reader, including its pending request, when the operator changes.
export function useOperatorScope() {
  const { data, status } = useSession()
  const user = data?.user
  const roles = user?.roles ?? []
  if (status !== 'authenticated' || !user?.id || user.error || roles.includes(ROLES.DEMO)
    || !hasPermission(roles, 'agent:execute')) return null
  return { roles, key: JSON.stringify([user.id, user.authTime, user.acr, [...roles].sort()]) }
}
