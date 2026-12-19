// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

"use client"
import { useSession, signIn, signOut } from "next-auth/react"
import { useContext } from "react"
import { hasPermission, hasRole, hasAnyRole, Permission, Role } from "./roles"
import { ElevationContext } from "@/lib/legal/ElevationContext"
import { effectiveRoles } from "@/lib/legal/elevation"

export function useAuth() {
  const { data: session, status } = useSession()

  const elevation = useContext(ElevationContext)
  // A live admin legal elevation widens the roles the console gates on; the service still decides.
  const roles: string[] = effectiveRoles(session?.user?.roles ?? [], elevation?.elevation, elevation?.now)
  const isAuthenticated = status === "authenticated"
  const isLoading = status === "loading"
  const user = session?.user

  return {
    user,
    roles,
    isAuthenticated,
    isLoading,
    accessToken: session?.user?.accessToken,
    hasPermission: (p: Permission) => hasPermission(roles, p),
    hasRole: (r: Role) => hasRole(roles, r),
    hasAnyRole: (...r: Role[]) => hasAnyRole(roles, ...r),
    signIn: () => signIn("keycloak"),
    signOut: () => signOut({ callbackUrl: "/auth/login" }),
  }
}
