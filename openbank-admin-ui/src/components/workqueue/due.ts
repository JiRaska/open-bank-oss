// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

/**
 * Work-queue deadline state, shared by legal, AML and KYC queues.
 *
 * The deadline and the business-day count are SERVER facts: which days count depends on a
 * jurisdiction's holiday calendar, and a browser that guesses one shows a lawyer the wrong
 * statutory deadline. This module therefore never derives business days; it only renders the
 * count it was given, and falls back to calendar time when the server sent none.
 */
export type DueState = 'overdue' | 'due-soon' | 'on-track' | 'invalid'

export type DueInput = {
  /** ISO-8601 instant with an offset, as the server computed it. */
  dueAt: string
  /** Business days left as computed by the server, or null when it did not supply one. */
  businessDaysRemaining?: number | null
  /** Hours before the deadline at which an item counts as due soon (default 24). */
  soonHours?: number
}

const ISO_WITH_OFFSET = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/

export function dueState({ dueAt, businessDaysRemaining, soonHours = 24 }: DueInput, now: Date): DueState {
  if (!ISO_WITH_OFFSET.test(dueAt)) return 'invalid'
  const due = Date.parse(dueAt)
  if (Number.isNaN(due)) return 'invalid'
  const left = due - now.getTime()
  if (left <= 0) return 'overdue'
  if (businessDaysRemaining != null && Number.isInteger(businessDaysRemaining) && businessDaysRemaining >= 0) {
    return businessDaysRemaining <= 1 ? 'due-soon' : 'on-track'
  }
  return left <= soonHours * 3_600_000 ? 'due-soon' : 'on-track'
}

/** Whole calendar units between now and the deadline; negative when overdue. */
export function calendarCountdown(dueAt: string, now: Date): { days: number; hours: number; minutes: number; overdue: boolean } {
  const diff = Date.parse(dueAt) - now.getTime()
  const overdue = diff <= 0
  const abs = Math.abs(diff)
  return {
    overdue,
    days: Math.floor(abs / 86_400_000),
    hours: Math.floor((abs % 86_400_000) / 3_600_000),
    minutes: Math.floor((abs % 3_600_000) / 60_000),
  }
}
