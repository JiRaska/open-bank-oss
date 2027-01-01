// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { BankPlan } from './scheduledJobs'

// The manifest inventory uses minute schedules and CNPG's zero-seconds prefix.
// Reject unfamiliar expressions instead of manufacturing occurrences.
function values(field: string, maximum: number) {
  const result = new Set<number>()
  for (const part of field.split(',')) {
    const match = /^(\*|\d+)(?:-(\d+))?(?:\/(\d+))?$/.exec(part)
    if (!match) return null
    const first = match[1] === '*' ? 0 : Number(match[1])
    const last = match[2] ? Number(match[2]) : match[1] === '*' || match[3] ? maximum : first
    const step = Number(match[3] ?? 1)
    if (!step || first > last || last > maximum) return null
    for (let n = first; n <= last; n += step) result.add(n)
  }
  return result
}

export function calendarSlots(entry: BankPlan, from: number) {
  if (entry.nextWindow !== undefined) {
    return entry.nextWindow >= from && entry.nextWindow < from + 86400000 ? [entry.nextWindow] : []
  }
  const parts = entry.schedule.trim().split(/\s+/)
  let seconds = 0
  let month = '*'
  let dateOfMonth = '*'
  if (entry.kind === 'Quarkus') {
    if (entry.interval || parts.length !== 6 || !/^\d+$/.test(parts[0])) return null
    seconds = Number(parts.shift())
    if (seconds > 59) return null
    dateOfMonth = parts[2] === '?' ? '*' : parts[2]
    month = parts[3]
    if (![dateOfMonth, month].every(field => field === '*' || /^\d+$/.test(field))) return null
    parts[2] = parts[3] = '*'
    if (parts[4] === '?') parts[4] = '*'
    if (parts[4] !== '*') {
      const weekday = ['SUN', 'MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT'].indexOf(parts[4])
      if (weekday < 0) return null
      parts[4] = String(weekday)
    }
  }
  if (entry.kind === 'ScheduledBackup' && parts.shift() !== '0') return null
  if (parts.length !== 5 || parts[2] !== '*' || parts[3] !== '*') return null
  const minutes = values(parts[0], 59)
  const hours = values(parts[1], 23)
  const days = values(parts[4], 6)
  if (!minutes || !hours || !days) return null
  if (entry.paused) return []
  const slots: number[] = []
  const zone = entry.zone ?? 'UTC'
  const local = zone === 'UTC' || zone === 'Etc/UTC' ? null :
    new Intl.DateTimeFormat('en-GB', { timeZone: zone, weekday: 'short', day: 'numeric', month: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
  for (let i = 0; i < 1440; i++) {
    const time = from + i * 60000 + seconds * 1000
    const date = new Date(time)
    let day = date.getUTCDay()
    let hour = date.getUTCHours()
    let minute = date.getUTCMinutes()
    let dom = date.getUTCDate()
    let mon = date.getUTCMonth() + 1
    if (local) {
      const fields = Object.fromEntries(local.formatToParts(date).map(part => [part.type, part.value]))
      day = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'].indexOf(fields.weekday)
      dom = Number(fields.day)
      mon = Number(fields.month)
      hour = Number(fields.hour)
      minute = Number(fields.minute)
    }
    if ((month !== '*' && Number(month) !== mon) || (dateOfMonth !== '*' && Number(dateOfMonth) !== dom)) continue
    if (days.has(day) && hours.has(hour) && minutes.has(minute)) slots.push(time)
  }
  return slots
}
