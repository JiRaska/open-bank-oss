// SPDX-License-Identifier: Apache-2.0

// Shapes and bilingual labels for the legal screens, taken from legal-process-service openapi.yaml.

import { z } from 'zod'

type T = (cs: string, en: string) => string

export const LEGAL_BASES = ['COURT_CIVIL_PROCEEDINGS', 'COURT_EXECUTOR', 'INSOLVENCY_ADMINISTRATOR', 'TAX_ADMINISTRATION',
  'CUSTOMS_ADMINISTRATION', 'CRIMINAL_PROCEEDINGS', 'FINANCIAL_INTELLIGENCE_UNIT'] as const
export const DISCLOSURE_FIELDS = ['NO_RECORDS', 'ACCOUNT_EXISTENCE', 'ACCOUNT_HOLDER_IDENTIFICATION', 'ACCOUNT_BALANCE',
  'TRANSACTION_HISTORY', 'AUTHORISED_PERSONS', 'SAFE_DEPOSIT_BOX'] as const

export function basisLabel(t: T, b: string): string {
  const m: Record<string, [string, string]> = {
    COURT_CIVIL_PROCEEDINGS: ['Soud – civilní řízení', 'Court – civil proceedings'],
    COURT_EXECUTOR: ['Soudní exekutor', 'Court executor'],
    INSOLVENCY_ADMINISTRATOR: ['Insolvenční správce', 'Insolvency administrator'],
    TAX_ADMINISTRATION: ['Správce daně', 'Tax administration'],
    CUSTOMS_ADMINISTRATION: ['Celní správa', 'Customs administration'],
    CRIMINAL_PROCEEDINGS: ['Trestní řízení', 'Criminal proceedings'],
    FINANCIAL_INTELLIGENCE_UNIT: ['Finanční analytický úřad', 'Financial intelligence unit'],
  }
  return m[b] ? t(...m[b]) : b
}

export function fieldLabel(t: T, f: string): string {
  const m: Record<string, [string, string]> = {
    NO_RECORDS: ['Žádné záznamy', 'No records'],
    ACCOUNT_EXISTENCE: ['Existence účtu', 'Account existence'],
    ACCOUNT_HOLDER_IDENTIFICATION: ['Identifikace majitele', 'Account holder identification'],
    ACCOUNT_BALANCE: ['Zůstatek', 'Account balance'],
    TRANSACTION_HISTORY: ['Historie transakcí', 'Transaction history'],
    AUTHORISED_PERSONS: ['Disponující osoby', 'Authorised persons'],
    SAFE_DEPOSIT_BOX: ['Bezpečnostní schránka', 'Safe deposit box'],
  }
  return m[f] ? t(...m[f]) : f
}

const instant = z.string()
export const replySchema = z.object({
  replyId: z.uuid(),
  receiptId: z.uuid(),
  version: z.number().int().nonnegative(),
  status: z.enum(['DRAFT', 'APPROVED', 'SENT', 'WITHDRAWN', 'SEND_FAILED']),
  legalBasis: z.string(),
  disclosedFields: z.array(z.string()),
  restricted: z.boolean(),
  recipientBox: z.string(),
  annotation: z.string(),
  contentSha256: z.string().regex(/^[0-9a-f]{64}$/),
  dueDate: z.string(),
  makerSubject: z.string(),
  approverSubject: z.string().nullable(),
  createdAt: instant,
  sentAt: z.string().nullable(),
  attachments: z.array(z.object({ position: z.number().int(), fileName: z.string(), mimeType: z.string(), size: z.number(), sha256: z.string() })),
}).loose()
export type Reply = z.infer<typeof replySchema>

const instrumentRevision = z.object({
  caseId: z.uuid(),
  instrumentId: z.uuid(),
  revision: z.number().int(),
  digest: z.string(),
  actorSubject: z.string(),
  recordedAt: instant,
  snapshot: z.object({ kind: z.string(), jurisdiction: z.string(), authorityReference: z.string(), triggerAt: instant }).loose(),
  verification: z.object({ status: z.string() }).loose(),
}).loose()
export const legalCaseSchema = z.object({
  caseId: z.uuid(),
  reference: z.string(),
  restricted: z.boolean(),
  revision: z.number().int(),
  assignee: z.string().nullable(),
  createdAt: instant,
  instruments: z.array(instrumentRevision),
}).loose()
export type LegalCase = z.infer<typeof legalCaseSchema>
export const timelineSchema = z.object({
  case: legalCaseSchema,
  caseRevisions: z.array(z.object({ revision: z.number(), assignee: z.string().nullable(), actorSubject: z.string(), recordedAt: instant }).loose()),
  instrumentRevisions: z.array(instrumentRevision),
  audit: z.array(z.object({ id: z.number(), actorSubject: z.string(), action: z.string(), recordedAt: instant }).loose()),
})
export type Timeline = z.infer<typeof timelineSchema>

export const protectedRequestSchema = z.object({
  id: z.uuid(),
  partyId: z.uuid(),
  status: z.enum(['AWAITING_COURT_NOTICE', 'READY', 'PENDING_APPROVAL', 'OPENING', 'ESTABLISHED', 'WITHDRAWN']),
  requestedOn: z.string(),
  // Null on a request filed before the filer was recorded: shown as unknown, never left blank.
  requestedBy: z.string().nullish(),
  enforcedAccountId: z.string().nullish(),
  dueBy: z.string(),
  operationalDueBy: z.string(),
  courtNoticeReference: z.string().nullish(),
  courtNoticeReceivedOn: z.string().nullish(),
  courtNoticePayerAccount: z.string().nullish(),
  courtNoticeEnforcedAccount: z.string().nullish(),
  courtNoticeSourceMessageId: z.string().nullish(),
  courtNoticeVerification: z.string().nullish(),
  courtNoticeRecordedBy: z.string().nullish(),
  courtNoticeLate: z.boolean(),
  proposedBy: z.string().nullish(),
  approvedBy: z.string().nullish(),
  lastRejectionReason: z.string().nullish(),
  withdrawalRequestedBy: z.string().nullish(),
  withdrawalPending: z.boolean(),
  accountId: z.string().nullish(),
  establishedLate: z.boolean(),
}).loose()
export type ProtectedRequest = z.infer<typeof protectedRequestSchema>

export const LEGAL_INSTRUMENT_KINDS = ['ENFORCEMENT', 'INFO_REQUEST', 'INSOLVENCY'] as const
const legalInstrumentTime = z.iso.datetime({ offset: true }).regex(/T\d{2}:\d{2}:\d{2}/)
const nonblank = z.string().refine(value => value.trim().length > 0)

const legalInstrumentBase = z.strictObject({
  kind: z.enum(LEGAL_INSTRUMENT_KINDS),
  jurisdiction: z.string().regex(/^[A-Z]{2}$/),
  subjectPartyId: z.uuid(),
  issuedAt: legalInstrumentTime,
  servedAt: legalInstrumentTime.nullish(),
  publishedAt: legalInstrumentTime.nullish(),
  triggerAt: legalInstrumentTime,
  knownAt: legalInstrumentTime,
  authorityReference: nonblank.max(200),
  packRevision: nonblank.max(128),
  reviewData: z.record(nonblank, nonblank).refine(value => Object.keys(value).length > 0),
})

type InstrumentDates = Pick<z.infer<typeof legalInstrumentBase>, 'kind' | 'servedAt' | 'publishedAt'>

function hasInstrumentDate(value: InstrumentDates) {
  return value.kind === 'INSOLVENCY'
    ? Boolean(value.publishedAt) && !value.servedAt
    : Boolean(value.servedAt) && !value.publishedAt
}

export const legalInstrumentSnapshotSchema = legalInstrumentBase.extend({
  evidenceReference: nonblank.max(512),
  evidenceDigest: z.string().regex(/^[0-9a-f]{64}$/),
}).refine(hasInstrumentDate)

export const legalInstrumentInputSchema = z.union([
  legalInstrumentSnapshotSchema,
  legalInstrumentBase.extend({ evidenceReceiptId: z.uuid() }).refine(hasInstrumentDate),
])

export type LegalInstrumentSnapshot = z.infer<typeof legalInstrumentSnapshotSchema>
export type LegalInstrumentInput = z.infer<typeof legalInstrumentInputSchema>
