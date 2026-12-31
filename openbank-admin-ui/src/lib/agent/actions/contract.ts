// SPDX-License-Identifier: Apache-2.0
import type { Permission } from '@/lib/auth/roles'

export type ActionField = {
  type: 'string' | 'integer' | 'boolean' | 'array'
  description: string
  required?: boolean
  enum?: readonly string[]
  format?: 'uuid' | 'date'
  minLength?: number
  maxLength?: number
  minimum?: number
  maximum?: number
  maxItems?: number
  items?: { type: 'string', format?: 'uuid', enum?: readonly string[] }
}

export interface ActionContext {
  request: import('next/server').NextRequest
  userId: string
  roles: string[]
  requestId: string
  signal: AbortSignal
  preparedAt?: number
  reviewed?: Record<string, unknown>
}

export interface OperatorAction {
  name: string
  description: string
  permission: Permission
  path: string
  effect: 'read' | 'propose' | 'decide' | 'bulk' | 'submit'
  fields: Record<string, ActionField>
  allowed?: (roles: string[]) => boolean
  validate?: (args: Record<string, unknown>) => boolean
  // Some native destructive forms require the human to type the target
  // a second time. This value is never an MCP argument.
  retype?: string
  retypeEvidence?: string
  previewOnly?: true
  review?: (args: Record<string, unknown>, ctx: ActionContext) => Promise<Response>
  execute: (args: Record<string, unknown>, ctx: ActionContext) => Promise<Response>
}
