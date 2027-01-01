// SPDX-License-Identifier: Apache-2.0
import type { ActionField, OperatorAction } from './contract'

const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i
const date = /^\d{4}-\d{2}-\d{2}$/

function validText(value: unknown, field: Partial<ActionField>) {
  if (typeof value !== 'string' || !value.trim() || value.includes('\0') || value.length > (field.maxLength ?? 2048)
    || value.length < (field.minLength ?? 1) || (field.enum && !field.enum.includes(value))) return false
  if (field.format === 'uuid') return uuid.test(value)
  if (field.format === 'date') {
    const at = Date.parse(value)
    return date.test(value) && Number.isFinite(at) && new Date(at).toISOString().slice(0, 10) === value
  }
  return true
}

function validField(field: ActionField, value: unknown) {
  switch (field.type) {
    case 'string': return validText(value, field)
    case 'boolean': return typeof value === 'boolean'
    case 'integer': return typeof value === 'number' && Number.isSafeInteger(value)
      && value >= (field.minimum ?? Number.MIN_SAFE_INTEGER) && value <= (field.maximum ?? Number.MAX_SAFE_INTEGER)
    case 'array': {
      if (!field.items || !Array.isArray(value) || !value.length || value.length > Math.min(field.maxItems ?? 100, 500)) return false
      const seen = new Set<string>()
      for (const item of value) {
        if (!validText(item, field.items)) return false
        const ref = field.items.format === 'uuid' ? item.toLowerCase() : item
        if (seen.has(ref)) return false
        seen.add(ref)
      }
      return true
    }
    default: return false
  }
}

// JSON Schema describes the same closed field set that the dispatcher enforces.
export function actionDefinition(action: OperatorAction) {
  const keys = Object.keys(action.fields)
  const properties = Object.fromEntries(keys.map(key => {
    const field = { ...action.fields[key] }
    delete field.required
    return [key, field.type === 'array' ? { ...field, minItems: 1, uniqueItems: true } : field]
  }))
  const read = action.effect === 'read'
  return {
    name: action.name,
    description: action.description + (read || action.previewOnly ? '' : ' Prepare only. A human must review the exact request in the operator console.'),
    inputSchema: { type: 'object', additionalProperties: false, properties, required: keys.filter(key => action.fields[key].required) },
    annotations: { readOnlyHint: read, destructiveHint: !read, idempotentHint: read },
    _meta: { ...(action.previewOnly ? { previewOnly: true } : {}), ...(action.retype ? { retype: action.retype } : {}), ...(action.retypeEvidence ? { retypeEvidence: action.retypeEvidence } : {}), effect: action.effect, path: action.path },
  }
}

export function checkedArguments(action: OperatorAction, input: unknown): input is Record<string, unknown> {
  if (!input || typeof input !== 'object' || Array.isArray(input)) return false
  if (Object.entries(action.fields).some(([key, field]) => field.required && !Object.hasOwn(input, key))) return false
  return Object.entries(input).every(([key, value]) => Object.hasOwn(action.fields, key) && validField(action.fields[key], value))
}
