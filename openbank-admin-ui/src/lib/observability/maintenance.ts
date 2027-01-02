// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { calendarSlots } from './bankCalendar'
import type { BankPlan } from './scheduledJobs'

export function assessWindow(entries: BankPlan[], from: number, minutes: number, now: number) {
  const until = from + minutes * 60000
  if (!Number.isFinite(from) || !Number.isInteger(minutes) || minutes < 1 || minutes > 720) return null
  // Compare equal windows on a quarter-hour grid within the projected 24 hours.
  const totals = Array<number>(1441).fill(0)
  const rows = entries.map(entry => {
    const slots = calendarSlots(entry, from)
    const observed = entry.runs?.filter(run => run.start < until &&
      (run.start >= from || (run.end ?? (run.active ? now : run.start)) > from)) ?? []
    const active = entry.runs?.some(run => run.active) ?? false
    const paused = entry.livePaused ?? entry.paused
    const projected = (slots ?? []).filter(time =>
      time < now || (!paused && (entry.liveNext === undefined || time > entry.liveNext)))
    if (entry.liveNext !== undefined && entry.liveNext >= from && entry.liveNext < from + 86400000) {
      projected.push(entry.liveNext)
    }
    for (const time of projected) totals[Math.floor((time - from) / 60000)]++
    const starts = projected.filter(time => time < until).sort((a,b) => a - b)
    const uncertain = (!slots || entry.livePaused !== undefined && entry.livePaused !== entry.paused ||
      entry.nextWindow !== undefined && entry.nextWindow < from) && (!paused || from < now)
    const evidence = entry.history?.filter(item => item.at >= from && item.at < until) ?? []
    const failure = observed.some(run => run.failed) || evidence.some(item => ['failedStart', 'failure'].includes(item.signal))
    return { entry, starts, active, uncertain, failure, observed, evidence }
  })
  const impacted = rows.filter(row => row.starts.length || row.observed.length || row.active || row.evidence.length)
    .sort((a,b) => Number(b.failure) - Number(a.failure) || Number(b.active) - Number(a.active) || b.starts.length - a.starts.length)
  let alternative
  if (from >= now) {
    for (let i = 1; i < totals.length; i++) totals[i] += totals[i - 1]
    let best = totals[minutes - 1]
    for (let offset = 15; offset + minutes <= 1440; offset += 15) {
      const count = totals[offset + minutes - 1] - totals[offset - 1]
      if (count < best) {
        best = count
        alternative = { from: from + offset * 60000, starts: best }
      }
    }
  }
  return { alternative, impacted, unknown: rows.filter(row => row.uncertain),
    starts: impacted.reduce((sum, row) => sum + row.starts.length, 0), until }
}
