// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod'

const identifier = z.string().min(1).max(256)
const pathIdentifier = identifier.refine(value => value.trim().length > 0 && value !== '.' && value !== '..' && !/[\\/\u0000-\u001f\u007f]/.test(value))
export const scopeSchema = z.object({
  entityId: pathIdentifier,
  establishmentId: pathIdentifier,
  arrangementId: pathIdentifier,
})

const outcomeSchema = z.object({
  regimeId: identifier,
  snapshotId: identifier,
  asOf: z.string().datetime({ offset: true }),
  status: z.enum(['APPLICABLE', 'NOT_APPLICABLE', 'REVIEW_REQUIRED']),
  reason: z.enum(['MATCHED_SCOPE', 'OUTSIDE_SCOPE', 'UNCERTAIN_FACTS', 'NO_ACTIVATION', 'OVERLAPPING_ACTIVATIONS', 'INVALID_ARTIFACT']),
  pack: z.object({ id: identifier, version: z.number().int().positive(), contentHash: z.string().regex(/^[0-9a-f]{64}$/), envelopeHash: z.string().regex(/^[0-9a-f]{64}$/) }).nullable().optional(),
  missingFacts: z.array(identifier),
  conflictingFacts: z.array(identifier),
  sourceRevisionIds: z.array(identifier),
  applicableRequirementIds: z.array(identifier),
  requirementConflicts: z.array(z.object({ requirementId: identifier, conflictingRequirementId: identifier, status: z.literal('REVIEW_REQUIRED') })),
})

export const evaluationSchema = z.object({
    id: z.string().uuid(),
    scope: scopeSchema,
    snapshotId: identifier,
    asOf: z.string().datetime({ offset: true }),
    outcomes: z.array(outcomeSchema),
})

export const evaluationPageSchema = z.object({
  items: z.array(evaluationSchema).max(100),
  nextCursor: z.string().uuid().nullish().transform(value => value ?? null),
})

export type EvaluationPage = z.infer<typeof evaluationPageSchema>
export type Scope = z.infer<typeof scopeSchema>
