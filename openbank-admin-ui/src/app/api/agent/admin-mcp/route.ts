// SPDX-License-Identifier: Apache-2.0
import { NextRequest, NextResponse } from 'next/server'
import { auth } from '@/auth'
import { hasPermission } from '@/lib/auth/roles'
import { callNavigationTool, navigationTools, recordTools } from '@/lib/navigation/operatorMcp'
import { callWorkflowTool, workflowTools } from '@/lib/agent/operatorWorkflows'
import { POST as relay } from '../obo-mcp/route'

import { delegationDecision, delegationDecisionEnabled } from '@/lib/agent/actions/delegationDecision'
import { actionTools, visibleActions, dispatchAction, ActionError } from '@/lib/agent/actions/dispatcher'
import { operatorCeiling } from '@/lib/agent/actions/delegation'
import { boundedBody, sameOrigin } from '@/lib/agent/actions/origin'

export const dynamic = 'force-dynamic'

// Embedded profile only. The admin.* namespace is reserved for the BFF. Every
// service call uses the original OBO relay and its independent live policy checks.
export async function POST(req: NextRequest) {
  let id: string | number | null = null
  const headers = { 'Cache-Control': 'private, no-store' }
  const fail = (status: number, code: number, message: string) =>
    NextResponse.json({ jsonrpc: '2.0', id, error: { code, message } }, { status, headers })
  const ok = (result: unknown) => NextResponse.json({ jsonrpc: '2.0', id, result }, { headers })

  if (process.env.OBO_MCP_ENABLED !== 'true') return fail(404, -32601, 'not_found')
  if (!sameOrigin(req)) return fail(403, -32001, 'forbidden')
  if (req.headers.get('content-type')?.split(';')[0].trim() !== 'application/json') {
    return fail(415, -32600, 'invalid_content_type')
  }

  try {
    const user = (await auth())?.user
    if (!user?.accessToken || user.error) return fail(401, -32001, 'unauthenticated')
    const roles = user.roles ?? []
    if (!hasPermission(roles, 'agent:view') || roles.includes('ROLE_DEMO')) return fail(403, -32001, 'forbidden')
    const body = await boundedBody(req.clone())
    if (body?.jsonrpc !== '2.0' || typeof body.method !== 'string') return fail(400, -32600, 'invalid_request')
    if (body.method === 'notifications/initialized') return relay(req)
    if (typeof body.id !== 'string' && !Number.isSafeInteger(body.id)) return fail(400, -32600, 'invalid_request')
    id = body.id
    if (body.method === 'initialize' || body.method === 'ping') return relay(req)
    if (body.method === 'tools/list') {
      const response = await relay(req)
      if (!response.ok) return response
      const rpc = await response.json()
      if (rpc.error) return NextResponse.json(rpc, { headers })
      const tools = rpc?.result?.tools
      if (rpc?.jsonrpc !== '2.0' || rpc.id !== id || !Array.isArray(tools)
        || tools.some(tool => typeof tool?.name !== 'string' || tool.name.startsWith('admin.'))) {
        return fail(502, -32603, 'invalid_catalog')
      }
      if (!hasPermission(roles, 'agent:execute')) return ok({ ...rpc.result, tools: [] })
      const identity = user.id && tools.length && visibleActions(roles).length
        ? await operatorCeiling(user.accessToken, user.id, roles, AbortSignal.timeout(10000)) : null
      const actions = identity ? actionTools(identity.roles) : []
      const canDecideLifecycle = actions.some(tool => tool.name === delegationDecision.name)
        && await delegationDecisionEnabled(user.accessToken, AbortSignal.timeout(6000))
      return ok({ ...rpc.result, tools: [
        ...tools, ...navigationTools, ...recordTools(roles), ...workflowTools(roles),
        ...actions.filter(tool => tool.name !== delegationDecision.name || canDecideLifecycle),
      ] })
    }
    if (body.method !== 'tools/call') return fail(400, -32601, 'unknown_method')
    if (!hasPermission(roles, 'agent:execute')) return fail(403, -32001, 'forbidden')
    const name = body.params?.name
    const args = body.params?.arguments
    if (typeof name !== 'string' || !name.trim()) return fail(400, -32602, 'invalid_params')
    if (!name.startsWith('admin.')) return relay(req)
    if (!args || typeof args !== 'object' || Array.isArray(args)) return fail(400, -32602, 'invalid_params')
    if (user.id && visibleActions(roles).some(tool => tool.name === name)) {
      const structuredContent = await dispatchAction(req, {
        ...user, id: user.id, accessToken: user.accessToken, roles,
      }, { name, arguments: args }, 'prepare')
      return ok({ content: [{ type: 'text', text: JSON.stringify(structuredContent) }], structuredContent })
    }
    const content = callNavigationTool(name, args, roles)
    if (content) return ok({ content: [{ type: 'text', text: JSON.stringify(content) }], structuredContent: content })
    if (workflowTools(roles).some(tool => tool.name === name)) {
      const result = await callWorkflowTool(name, args, roles)
      if (result) return ok(result)
    }
    return fail(400, -32602, 'unavailable_or_invalid')
  } catch (error) {
    if (error instanceof ActionError) return fail(error.status, -32003, error.message)
    return fail(502, -32603, 'operator_channel_unavailable')
  }
}
