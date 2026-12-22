// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// The zone map draws a bounded sample of holes. The numbers beside them stay the
// real counts: a room with 40 findings still says 40, even when only nine wells fit.

import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import type { GroupPosture, ZoneKey } from '@/lib/security/vulnZones'

export const HOLE_CAP = 9

export type HoleKind = 'critical' | 'high' | 'medium' | 'unrated'
export interface Hole { kind: HoleKind; kev: boolean }

export type ZoneState = 'findings' | 'unrated' | 'clean' | 'unchecked'

const total = (z: GroupPosture) => z.counts.critical + z.counts.high + z.counts.medium

/** Same honesty rule as the zone cards: zero is clean only after a complete scan. */
export const sceneState = (z: GroupPosture): ZoneState =>
  total(z) > 0 ? 'findings' : z.unrated > 0 ? 'unrated'
    : z.fullScanComplete === true && z.running > 0 && z.scanned === z.running ? 'clean' : 'unchecked'

/** Attacker class that could exploit a finding on this boundary. The figure stays outside; this is not an incident. */
export const ZONE_ATTACKER: Record<ZoneKey, { src: string; name: Bilingual; short: Bilingual; try: Bilingual; blocked: Bilingual }> = {
  internet: {
    src: '/brand/security/pickpocket.webp',
    name: bi('Neověřený klient', 'Unauthenticated'),
    short: bi('Bez ověření', 'No auth'),
    try: bi('Na veřejném perimetru je otevřený nález. Neověřený klient z internetu by ho mohl zneužít. Mapa neříká, že hranici někdo překročil.', 'The public perimeter has an open finding. An unauthenticated client on the internet could exploit it. The map does not say anyone has crossed the boundary.'),
    blocked: bi('Veřejný perimetr po úplném skenu nemá otevřený nález. To není důkaz, že služba je bez rizika mimo tento sken.', 'The public perimeter has no open finding after a complete scan. That is not proof the service is free of risk outside this scan.'),
  },
  staff: {
    src: '/brand/security/thief.webp',
    name: bi('Platná relace', 'Valid session'),
    short: bi('Relace', 'Session'),
    try: bi('Za přihlášením je otevřený nález. Útočník s platnou relací by ho mohl zneužít. Nález není důkaz, že se někdo dostal dál.', 'Behind sign-in there is an open finding. An attacker with a valid session could exploit it. A finding is not proof that anyone got further.'),
    blocked: bi('Zóna za přihlášením po úplném skenu nemá otevřený nález.', 'The zone behind sign-in has no open finding after a complete scan.'),
  },
  inside: {
    src: '/lion-quest/game_vamp_f01.webp',
    name: bi('Laterální pohyb', 'Lateral move'),
    short: bi('Laterál', 'Lateral'),
    try: bi('V interní zóně je otevřený nález. Po průniku do jiné služby by šel zneužít k laterálnímu pohybu.', 'The internal zone has an open finding. After a compromise of another service, it could be used for lateral movement.'),
    blocked: bi('Interní zóna po úplném skenu nemá otevřený nález.', 'The internal zone has no open finding after a complete scan.'),
  },
  vault: {
    src: '/lion-quest/game_boss_f01.webp',
    name: bi('Cíl trezoru', 'Vault target'),
    short: bi('Cíl', 'Target'),
    try: bi('Na dveřích trezoru je otevřený nález. Šlo by jím k chráněným službám, které mají zůstat oddělené.', 'The vault door has an open finding. It would be a path to protected services that must stay isolated.'),
    blocked: bi('Dveře trezoru po úplném skenu nemají otevřený nález.', 'The vault door has no open finding after a complete scan.'),
  },
  unplaced: {
    src: '/lion-quest/game_crow_f01.webp',
    name: bi('Neznámý dosah', 'Unknown reach'),
    short: bi('Neznámý', 'Unknown'),
    try: bi('U nezařazené služby není změřená dosažitelnost, proto ji bereme jako dosažitelnou zvenku.', 'Reachability of an unplaced service is not measured, so it is treated as reachable from outside.'),
    blocked: bi('Nezařazená služba ještě nemá změřenou vzdálenost od internetu.', 'An unplaced service does not yet have a measured distance from the internet.'),
  },
}

function take(kind: HoleKind, n: number, into: Hole[]) {
  for (let i = 0; i < n && into.length < HOLE_CAP; i++) into.push({ kind, kev: false })
}

/**
 * Holes drawn in a room. Clean and unchecked rooms draw none: an empty floor after a
 * partial scan is not a safe floor, and a clean floor is not decorated with fake wells.
 */
export function holePlan(z: GroupPosture, cap = HOLE_CAP): Hole[] {
  const state = sceneState(z)
  if (state === 'clean' || state === 'unchecked') return []
  const counts = { ...z.counts, unrated: z.unrated }
  // Aggregate counts cannot say which hole is the KEV finding, so no sampled hole is marked.
  // The door keeps the KEV count; a ring on the wrong hole would name the wrong finding.
  return sampleKinds(counts, cap)
}

function sampleKinds(counts: Record<HoleKind, number>, cap: number): Hole[] {
  const kinds = (['critical', 'high', 'medium', 'unrated'] as const).filter(k => counts[k] > 0)
  const sum = kinds.reduce((n, k) => n + counts[k], 0)
  const holes: Hole[] = []
  if (sum === 0) return holes
  if (sum <= cap) {
    for (const k of kinds) take(k, counts[k], holes)
    return holes
  }
  const alloc = Object.fromEntries(kinds.map(k => [k, 1])) as Record<HoleKind, number>
  let left = cap - kinds.length
  const weight = kinds.reduce((n, k) => n + counts[k], 0)
  for (const k of kinds) {
    if (left <= 0) break
    const extra = Math.min(counts[k] - 1, left, Math.round((counts[k] / weight) * (cap - kinds.length)))
    alloc[k] += extra
    left -= extra
  }
  for (const k of kinds) {
    while (left > 0 && alloc[k] < counts[k]) { alloc[k]++; left-- }
  }
  for (const k of kinds) take(k, alloc[k], holes)
  return holes
}

export function hiddenHoles(z: GroupPosture, cap = HOLE_CAP): number {
  const drawn = holePlan(z, cap).length
  const real = sceneState(z) === 'unrated' ? z.unrated : total(z) + z.unrated
  return Math.max(0, real - drawn)
}

/** Hole slots on a door leaf. Relative 0–1 of the door box. A hole is a way through that door. */
export const HOLE_SLOTS: ReadonlyArray<readonly [number, number]> = [
  [0.28, 0.28], [0.50, 0.24], [0.68, 0.30],
  [0.26, 0.50], [0.48, 0.48], [0.66, 0.52],
  [0.28, 0.72], [0.50, 0.74], [0.66, 0.70],
]
