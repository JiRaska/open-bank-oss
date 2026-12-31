// SPDX-License-Identifier: Apache-2.0
import type { ActionField } from './contract'
import type { Permission } from '@/lib/auth/roles'
import type { ReviewedServiceKey } from './pendingDecisions'

export type MakerArgs = Record<string, unknown>
export type MakerBinding = { subject: string; requestId: string }

// These functions construct a typed domain request, never transport or identity options.
export type MakerCommand = {
  action: string
  key: ReviewedServiceKey
  permission: Permission
  roles: readonly string[]
  fields: Record<string, ActionField>
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  endpoint: (args: MakerArgs) => string
  body: (args: MakerArgs, binding: MakerBinding) => Record<string, unknown> | null
  validate?: (args: MakerArgs) => boolean
  description: string
}
