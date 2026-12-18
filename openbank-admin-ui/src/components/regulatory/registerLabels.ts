// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/*
 * Human names for the codes the regulatory services answer with. A code with no name here is shown
 * as it is: a new backend state must stay visible, never be renamed to something it is not.
 */

export type Bilingual = { cs: string; en: string }

const STATUS: Record<string, Bilingual> = {
  OPEN: { cs: 'Otevřeno', en: 'Open' },
  DRAFT: { cs: 'Koncept', en: 'Draft' },
  ASSEMBLED: { cs: 'Sestaveno, čeká na schválení', en: 'Assembled, awaiting approval' },
  PACKAGED: { cs: 'Zabaleno, čeká na schválení', en: 'Packaged, awaiting approval' },
  VALIDATION_FAILED: { cs: 'Neprošlo kontrolou', en: 'Validation failed' },
  APPROVED: { cs: 'Schváleno', en: 'Approved' },
  SUBMITTING: { cs: 'Odesílá se', en: 'Submitting' },
  SUBMITTED: { cs: 'Podáno', en: 'Filed' },
  FILED: { cs: 'Podáno', en: 'Filed' },
  ACKNOWLEDGED: { cs: 'Přijato regulátorem', en: 'Accepted by the regulator' },
  REJECTED: { cs: 'Zamítnuto regulátorem', en: 'Rejected by the regulator' },
  OUTCOME_UNKNOWN: { cs: 'Výsledek nejistý', en: 'Outcome uncertain' },
  WITHDRAWN: { cs: 'Staženo', en: 'Withdrawn' },
}

/** Audit-trail steps that are not also states, or that read differently as a step. */
const STEP: Record<string, Bilingual> = {
  OPENED: { cs: 'Založeno', en: 'Opened' },
  DRAFTED: { cs: 'Koncept připraven', en: 'Drafted' },
  ASSEMBLED: { cs: 'Sestaveno', en: 'Assembled' },
  PACKAGED: { cs: 'Zabaleno', en: 'Packaged' },
  ATTEMPT_SUBMITTED: { cs: 'Pokus o odeslání: odesláno', en: 'Submission attempt: sent' },
  ATTEMPT_DRY_RUN: { cs: 'Zkouška odeslání nanečisto', en: 'Dry-run submission' },
  ATTEMPT_REJECTED: { cs: 'Pokus o odeslání: zamítnuto', en: 'Submission attempt: rejected' },
  ATTEMPT_FAILED: { cs: 'Pokus o odeslání: selhal', en: 'Submission attempt: failed' },
  ATTEMPT_UNKNOWN: { cs: 'Pokus o odeslání: výsledek nejistý', en: 'Submission attempt: outcome uncertain' },
}

const BREACH: Record<string, Bilingual> = {
  NOT_ASSEMBLED: { cs: 'zatím nesestaveno', en: 'not assembled yet' },
  NOT_SUBMITTED: { cs: 'nepodáno', en: 'not filed' },
}

const CATALOGUE: Record<string, Bilingual> = {
  'cz-pension-cnb': { cs: 'Výkazy penzijní společnosti (ČNB)', en: 'Pension company returns (CNB)' },
  'cz-tax-information-exchange': { cs: 'Mezinárodní výměna daňových informací (FS)', en: 'Tax information exchange (Financial Administration)' },
  'cz-ceu': { cs: 'Centrální evidence účtů (ČNB)', en: 'Central register of accounts (CNB)' },
  'cz-gsft': { cs: 'Pojištění vkladů (GSFT)', en: 'Deposit insurance (GSFT)' },
}

/** The reporting entity's configured id (`openbank.statutory-returns.company-id`) and the FINREP subject. */
const SUBJECT: Record<string, Bilingual> = {
  company: { cs: 'Společnost', en: 'Company' },
  bank: { cs: 'Banka', en: 'Bank' },
}

const named = (map: Record<string, Bilingual>, code: string): Bilingual =>
  Object.hasOwn(map, code) ? map[code] : { cs: code, en: code }

export const statusLabel = (status: string) => named(STATUS, status)
export const stepLabel = (kind: string) => (Object.hasOwn(STEP, kind) ? STEP[kind] : named(STATUS, kind))
export const breachLabel = (kind: string) => named(BREACH, kind)
export const catalogueLabel = (id: string) => named(CATALOGUE, id)
export const subjectLabel = (id: string) => named(SUBJECT, id)
