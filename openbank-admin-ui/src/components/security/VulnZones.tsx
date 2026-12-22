// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408: vulnerabilities by distance from the internet. The bar is the top-bar summary.
// The map is an access-boundary diagram: a hole is an open finding on that boundary.
// The figure outside the door is the attacker class that could exploit it. Neither says an attack is underway.

import Link from 'next/link'
import { type KeyboardEvent } from 'react'
import { Globe, HelpCircle, IdCard, Server, Lock, type LucideIcon } from 'lucide-react'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { useLanguage, type Language } from '@/lib/i18n/LanguageContext'
import { ZONE_IDS, type AudienceSplit, type GroupPosture, type ZoneKey, type ZonePosture, type ZoneSummary } from '@/lib/security/vulnZones'
import { HOLE_CAP, HOLE_SLOTS, ZONE_ATTACKER, hiddenHoles, holePlan, sceneState, type Hole } from '@/lib/security/vulnZoneScene'
import styles from './VulnZones.module.css'

type Pair = Bilingual
export const ZONE_TEXT: Record<ZoneKey, { icon: LucideIcon; name: Pair; place: Pair; who: Pair; what: Pair }> = {
  internet: { icon: Globe, name: bi('Veřejné', 'Public'), place: bi('z internetu', 'from the internet'),
    who: bi('Workload odpovídá z internetu, i když pak vyžaduje přihlášení.', 'The workload answers from the internet, even if it then requires sign-in.'),
    what: bi('Zákaznická rozhraní, společná vstupní brána a nástroje s vlastním přihlášením.', 'Customer interfaces, the shared front gate, and tools with their own sign-in.') },
  staff: { icon: IdCard, name: bi('Za přihlášením', 'Behind sign-in'), place: bi('jen po ověření', 'authenticated only'),
    who: bi('Požadavek projde jen s ověřenou relací zaměstnance.', 'A request proceeds only with an authenticated staff session.'),
    what: bi('Dohledové nástroje. Bez ověření se k nim požadavek nedostane.', 'Monitoring tools. Without authentication, a request does not reach them.') },
  inside: { icon: Server, name: bi('Uvnitř', 'Inside'), place: bi('jen z jiné služby', 'from another service'),
    who: bi('Dosažitelné až po kompromitaci jiné služby.', 'Reachable only after another service is compromised.'),
    what: bi('Interní služby a zatím i databáze.', 'Internal services and, for now, databases too.') },
  vault: { icon: Lock, name: bi('Trezor', 'Vault'), place: bi('jen vyjmenované', 'named services only'),
    who: bi('Připojit se smí jen vyjmenované služby.', 'Only named services may connect.'),
    what: bi('Veřejná služba se k těmto workloadům nepřipojí.', 'A public service cannot connect to these workloads.') },
  unplaced: { icon: HelpCircle, name: bi('Nezařazeno', 'Not placed'), place: bi('dosah nezměřen', 'reach unknown'),
    who: bi('Nové služby, u kterých ještě není změřená síťová dosažitelnost.', 'New services whose network reachability is not measured yet.'),
    what: bi('Do zóny se zařadí při dalším měření síťových pravidel.', 'They get a zone at the next measurement of the network rules.') },
}

const AUDIENCE_TEXT: Record<AudienceSplit['id'], Pair> = {
  customer: bi('Služby pro zákazníky', 'Customer services'), tool: bi('Naše nástroje', 'Our own tools'), edge: bi('Společná vstupní brána', 'Shared front gate'),
  unassigned: bi('Zatím nerozdělené', 'Not assigned yet'),
}

const isCount = (n: unknown): n is number => Number.isInteger(n) && (n as number) >= 0

/** Anything but four well-formed zones in order means "no zones", so the badge shows totals. */
export function zoneBarView(raw: unknown): ZoneSummary | null {
  const s = raw as ZoneSummary | null
  if (!s || typeof s !== 'object' || !Array.isArray(s.zones) || s.zones.length !== ZONE_IDS.length) return null
  const wellFormed = (z: GroupPosture | null | undefined) => !!z?.counts
    && [z.counts.critical, z.counts.high, z.counts.medium, z.running, z.scanned, z.bundled, z.unrated].every(isCount)
    && (z.kev === null || isCount(z.kev)) && z.scanned <= z.running
    && (z.fullScanComplete === undefined || typeof z.fullScanComplete === 'boolean')
  const ok = s.zones.every((z, i) => z?.id === ZONE_IDS[i] && wellFormed(z))
    && (s.unplaced === null || wellFormed(s.unplaced))
    && Array.isArray(s.audiences) && s.audiences.every(a => a.id in AUDIENCE_TEXT && wellFormed(a))
  return ok ? s : null
}

/** The zones plus the workloads the map does not know: nothing that was counted is left out. */
const shownZones = (s: ZoneSummary): ZonePosture[] => [...s.zones, ...(s.unplaced ? [s.unplaced] : [])]
const total = (z: GroupPosture) => z.counts.critical + z.counts.high + z.counts.medium
/** Zero findings is only good news when every container of the zone was scanned. */
export const zoneState = (z: GroupPosture): 'findings' | 'unrated' | 'clean' | 'unchecked' =>
  total(z) > 0 ? 'findings' : z.unrated > 0 ? 'unrated'
    : z.fullScanComplete === true && z.running > 0 && z.scanned === z.running ? 'clean' : 'unchecked'
const bound = (z: GroupPosture) => (z.fullScanComplete !== true || z.scanned < z.running ? '≥' : '')
const uncheckedLabel = (z: GroupPosture, language: Language) =>
  z.fullScanComplete !== true && z.running > 0 && z.scanned === z.running
    ? (language === 'cs' ? '? úplný sken' : '? full scan')
    : (language === 'cs' ? `? ${z.scanned} z ${z.running}` : `? ${z.scanned} of ${z.running}`)

function Numbers({ z, language }: { z: GroupPosture; language: Language }) {
  const state = zoneState(z)
  if (state === 'clean') return <span className={styles.clean}>{language === 'cs' ? 'bez nálezu' : 'no findings'}</span>
  if (state === 'unrated') return <>
    <span className={styles.muted}>{language === 'cs' ? `${bound(z)}${z.unrated} bez závažnosti` : `${bound(z)}${z.unrated} unrated`}</span>
    {z.kev !== null && z.kev > 0 && <>{' '}<span className={styles.k}>KEV&nbsp;{bound(z)}{z.kev}</span></>}
  </>
  if (state === 'unchecked') return <span className={styles.muted}>{uncheckedLabel(z, language)}</span>
  const ge = bound(z)
  return <>
    <span className={styles.c}>C&nbsp;{ge}{z.counts.critical}</span>{' '}
    <span className={styles.h}>H&nbsp;{ge}{z.counts.high}</span>{' '}
    <span className={styles.m}>M&nbsp;{ge}{z.counts.medium}</span>{' '}
    {z.kev !== null && z.kev > 0 && <span className={styles.k}>KEV&nbsp;{ge}{z.kev}</span>}
    {z.unrated > 0 && <>{' '}<span className={styles.muted}>{language === 'cs' ? `${ge}${z.unrated} bez záv.` : `${ge}${z.unrated} unrated`}</span></>}
  </>
}

function describe(z: ZonePosture, language: Language): string {
  const i = language, x = ZONE_TEXT[z.id], ge = bound(z)
  const extra = language === 'cs'
    ? `\nJen přibalené (předběžně): ${ge}${z.bundled} · Bez závažnosti: ${ge}${z.unrated}`
    : `\nOnly bundled (preliminary): ${ge}${z.bundled} · Unrated: ${ge}${z.unrated}`
  const scope = z.fullScanComplete === true ? '' : (language === 'cs' ? '\nÚplné pokrytí clusteru nedoloženo' : '\nFull cluster scan coverage not evidenced')
  return `${x.name[i]}: ${x.who[i]}\n` + ((language === 'cs'
    ? `${ge}${z.counts.critical} kritických, ${ge}${z.counts.high} vysokých, ${ge}${z.counts.medium} středních, KEV ${z.kev === null ? 'neznámé' : `${ge}${z.kev}`} (opravit přednostně)\nZkontrolováno ${z.scanned} z ${z.running} kontejnerů`
    : `${ge}${z.counts.critical} critical, ${ge}${z.counts.high} high, ${ge}${z.counts.medium} medium, KEV ${z.kev === null ? 'unknown' : `${ge}${z.kev}`} (fix first)\nChecked ${z.scanned} of ${z.running} containers`) + extra + scope)
}

export function VulnZoneBar({ summary, canOpenDetail, observedAt }: { summary: ZoneSummary; canOpenDetail: boolean; observedAt: string | null }) {
  const { language } = useLanguage()
  return <nav className={styles.bar} aria-label={language === 'cs' ? 'Zranitelnosti podle zóny' : 'Vulnerabilities by zone'} data-testid="vuln-zone-bar">
    {shownZones(summary).map(z => {
      const { icon: Icon, name } = ZONE_TEXT[z.id]
      const body = <>
        <span className={styles.name}><Icon size={12} aria-hidden="true" /><span className={styles.label}>{name[language]}</span></span>{' '}
        <span className={styles.nums}><Numbers z={z} language={language} /></span>
      </>
      const common = { className: styles.seg, 'data-zone': z.id, 'data-state': zoneState(z),
        title: describe(z, language) + (observedAt ? `\n${language === 'cs' ? 'Sken' : 'Scan'}: ${new Date(observedAt).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')}` : '') }
      return canOpenDetail
        ? <Link key={z.id} href={`/security/vulnerabilities?zone=${z.id}`} {...common}>{body}</Link>
        : <span key={z.id} {...common}>{body}</span>
    })}
  </nav>
}

export const HOLE_BUDGET = HOLE_CAP
export function planHoles(z: GroupPosture) {
  return { holes: holePlan(z), hidden: hiddenHoles(z) }
}

const STREET = { x: 8, w: 84 }
const APPROACH = 84
const DOOR = { y: 96, w: 118, h: 160 }
const VAULT = { w: 118 }
const doorX = (n: number) => STREET.x + STREET.w + 10 + n * (APPROACH + DOOR.w + 10) + APPROACH
const approachX = (n: number) => doorX(n) - APPROACH
const vaultX = () => doorX(ZONE_IDS.length - 1) + DOOR.w + 10
const BOARD_W = vaultX() + VAULT.w + 8
const UNPLACED_Y = 284
const DOOR_NAME: Record<ZoneKey, Bilingual> = {
  internet: bi('Veřejné', 'Public'),
  staff: bi('Za přihlášením', 'Behind sign-in'),
  inside: bi('Uvnitř', 'Inside'),
  vault: bi('Dveře trezoru', 'Vault door'),
  unplaced: bi('Nezařazeno', 'Unplaced'),
}

function activate(e: KeyboardEvent, fn: () => void) {
  if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fn() }
}

function attackerLine(z: ZonePosture, language: Language): string {
  const a = ZONE_ATTACKER[z.id]
  const state = sceneState(z)
  if (state === 'unchecked') return language === 'cs'
    ? 'Po neúplném skenu chybějící otvor neznamená, že je hranice bez nálezu.'
    : 'After an incomplete scan, a door with no hole is not evidence that the boundary is clean.'
  return (state === 'findings' || state === 'unrated' ? a.try : a.blocked)[language]
}

function HoleMark({ hole, x, y }: { hole: Hole; x: number; y: number }) {
  const r = hole.kind === 'critical' ? 9 : hole.kind === 'high' ? 7.5 : 6
  return <g data-kind={hole.kind} data-kev={hole.kev || undefined} aria-hidden="true">
    {hole.kev && <circle cx={x} cy={y} r={r + 4} className={styles.holeKev} />}
    <circle cx={x} cy={y} r={r + 2.2} className={styles.holeRim} />
    <circle cx={x} cy={y} r={r} className={styles.holeWell} />
    <circle cx={x} cy={y} r={r * 0.38} className={styles.holeCore} />
  </g>
}

function holeAt(id: ZoneKey, i: number, x: number, y: number, w: number, h: number): [number, number] {
  const [sx, sy] = HOLE_SLOTS[i]
  if (id !== 'vault') return [x + sx * w, y + sy * h]
  const cx = x + w / 2, cy = y + h / 2
  return [cx + (sx - 0.5) * w * 0.62, cy + (sy - 0.5) * h * 0.62]
}

function DoorFace({ id, x, y, w, h, state }: { id: ZoneKey; x: number; y: number; w: number; h: number; state: ReturnType<typeof sceneState> }) {
  const vault = id === 'vault'
  const cx = x + w / 2, cy = y + h / 2, r = Math.min(w, h) / 2 - 6
  return <g aria-hidden="true">
    <rect x={x} y={y} width={w} height={h} rx={vault ? 18 : 7} className={styles.doorFrame} />
    {vault ? <>
      <circle cx={cx} cy={cy} r={r} className={styles.vaultDoor} />
      <circle cx={cx} cy={cy} r="16" className={styles.vaultHub} />
      <line x1={cx - 28} x2={cx + 28} y1={cy} y2={cy} className={styles.vaultSpoke} />
      <line x1={cx} x2={cx} y1={cy - 28} y2={cy + 28} className={styles.vaultSpoke} />
    </> : <>
      <rect x={x + 8} y={y + 8} width={w - 16} height={h - 16} rx="3" className={id === 'internet' ? styles.doorGlass : styles.doorLeaf} />
      {id === 'internet' && <line x1={cx} x2={cx} y1={y + 14} y2={y + h - 14} className={styles.doorMullion} />}
      {id !== 'unplaced' && <rect x={x + w - 16} y={cy - 8} width="4" height="16" rx="2" className={styles.doorKnob} />}
    </>}
    {state === 'unchecked' && (vault
      ? <circle cx={cx} cy={cy} r={r} className={styles.boards} />
      : <rect x={x + 8} y={y + 8} width={w - 16} height={h - 16} rx="3" className={styles.boards} />)}
  </g>
}

function RoomFigure({ href, x, y, w, h, wait }: { href: string; x: number; y: number; w: number; h: number; wait?: boolean }) {
  return <image href={href} x={x} y={y} width={w} height={h} preserveAspectRatio="xMidYMax meet"
    className={wait ? styles.figureWait : styles.figure} aria-hidden="true" />
}

function RoomCounts({ z, x, y, language, compact }: { z: GroupPosture; x: number; y: number; language: Language; compact?: boolean }) {
  const state = sceneState(z)
  const ge = bound(z)
  if (state === 'clean') return <text x={x} y={y} textAnchor="middle" className={styles.countClean}>{language === 'cs' ? 'bez nálezu' : 'no findings'}</text>
  if (state === 'unchecked') return <text x={x} y={y} textAnchor="middle" className={styles.countMuted}>{uncheckedLabel(z, language)}</text>
  if (state === 'unrated') return <>
    <text x={x} y={y} textAnchor="middle" className={styles.countMuted}>{language === 'cs' ? `${ge}${z.unrated} bez závažnosti` : `${ge}${z.unrated} unrated`}</text>
    {z.kev !== null && z.kev > 0 && <text x={x} y={y + 14} textAnchor="middle" className={styles.countK}>KEV {ge}{z.kev}</text>}
  </>
  const kev = z.kev !== null && z.kev > 0
  return <>
    <text x={x} y={y} textAnchor="middle" className={styles.counts}>
      <tspan className={styles.countC}>C {ge}{z.counts.critical}</tspan>
      <tspan dx="6" className={styles.countH}>H {ge}{z.counts.high}</tspan>
      <tspan dx="6" className={styles.countM}>M {ge}{z.counts.medium}</tspan>
      {!compact && kev && <tspan dx="6" className={styles.countK}>KEV {ge}{z.kev}</tspan>}
      {!compact && z.unrated > 0 && <tspan dx="6" className={styles.countMuted}>{ge}{z.unrated} {language === 'cs' ? 'bez záv.' : 'unrated'}</tspan>}
    </text>
    {compact && kev && <text x={x} y={y + 14} textAnchor="middle" className={styles.countK}>KEV {ge}{z.kev}</text>}
  </>
}

function UnplacedRoom({ z, selected, language, onSelect }: { z: ZonePosture; selected: boolean; language: Language; onSelect: () => void }) {
  const drawn = holePlan(z, 6)
  const state = sceneState(z)
  const hidden = hiddenHoles(z, 6)
  const ge = bound(z)
  const figure = ZONE_ATTACKER.unplaced
  const pressing = state === 'findings' || state === 'unrated'
  return <g role="button" tabIndex={0} aria-pressed={selected} data-zone="unplaced" data-state={state} data-holes={drawn.length} data-attacker="unplaced"
    aria-label={`${ZONE_TEXT.unplaced.name[language]}: ${describe(z, language).replaceAll('\n', '. ')}. ${figure.name[language]}`}
    className={selected ? styles.roomOn : styles.room} onClick={onSelect} onKeyDown={e => activate(e, onSelect)}>
    <rect x={doorX(0)} y={UNPLACED_Y} width="72" height="78" rx="7" />
    <DoorFace id="unplaced" x={doorX(0)} y={UNPLACED_Y} w={72} h={78} state={state} />
    <rect x={STREET.x} y={UNPLACED_Y} width={APPROACH - 6} height="78" rx="8" className={styles.approach} />
    <g data-attacker-figure="unplaced">
      <RoomFigure href={figure.src} x={STREET.x + 8} y={UNPLACED_Y + 8} w={42} h={36} wait={!pressing} />
    </g>
    <text x={STREET.x + (APPROACH - 6) / 2} y={UNPLACED_Y + 70} textAnchor="middle" className={styles.approachName}>{figure.short[language]}</text>
    <text x={doorX(0) + 88} y={UNPLACED_Y + 24} className={styles.place}>{DOOR_NAME.unplaced[language]}</text>
    <text x={doorX(0) + 88} y={UNPLACED_Y + 42} className={styles.caption}>{ZONE_TEXT.unplaced.place[language]}</text>
    <text x={doorX(0) + 88} y={UNPLACED_Y + 60} className={styles.caption}>{language === 'cs' ? 'Dosažitelnost nezměřena' : 'Reachability not measured'}</text>
    <RoomCounts z={z} x={doorX(0) + 280} y={UNPLACED_Y + 40} language={language} />
    {drawn.map((hole, i) => {
      const [hx, hy] = holeAt('unplaced', i, doorX(0), UNPLACED_Y, 72, 78)
      return <HoleMark key={i} hole={hole} x={hx} y={hy} />
    })}
    {hidden > 0 && <text x={BOARD_W - 24} y={UNPLACED_Y + 40} textAnchor="end" className={styles.more}>+{ge}{hidden}</text>}
  </g>
}

export function VulnZoneMap({ summary, act, selected, onSelect }: {
  summary: ZoneSummary; act: Record<ZoneKey, number> | null; selected: ZoneKey | null; onSelect: (z: ZoneKey | null) => void
}) {
  const { language, t } = useLanguage()
  const zone = shownZones(summary).find(z => z.id === selected)
  const boardH = summary.unplaced ? UNPLACED_Y + 90 : 280

  return <section aria-label={language === 'cs' ? 'Zóny podle vzdálenosti od internetu' : 'Zones by distance from the internet'} data-testid="vuln-zone-map" className={styles.map}>
    <h2 className={styles.title}>{language === 'cs' ? 'Zranitelnosti podle dosažitelnosti' : 'Findings by reachability'}</h2>
    <p className={styles.lead}>{t(
      'Každý panel je hranice přístupu: veřejný perimetr, zóna za přihlášením, interní služby a dveře trezoru. Otvor ve dveřích je otevřený nález v workloadu za touto hranicí. Barva je závažnost. Značka před dveřmi ukazuje třídu útočníka, která by nález mohla zneužít, a zůstává mimo zónu. Mapa nepředstavuje probíhající incident. Jedna CVE může být ve více zónách, proto se počty zón nesčítají.',
      'Each panel is an access boundary: the public perimeter, the zone behind sign-in, internal services, and the vault door. A hole in a door is an open finding in a workload behind that boundary. Colour is severity. The mark in front of the door is the attacker class that could exploit the finding, and it stays outside the zone. The map does not represent an incident in progress. One CVE can appear in several zones, so zone counts are not added together.')}</p>
    <p className={styles.hint}>{t('Na úzké obrazovce posuňte schéma do stran.', 'On a narrow screen, scroll the diagram sideways.')}</p>
    <div className={styles.board}>
      <svg viewBox={`0 0 ${BOARD_W} ${boardH}`} className={styles.svg} role="group" data-testid="vuln-zone-scene"
        aria-label={t('Hranice přístupu od internetu přes přihlášení a interní služby k trezoru', 'Access boundaries from the internet through sign-in and internal services to the vault')}>
        <rect x={STREET.x} y="16" width={STREET.w} height="248" rx="12" className={styles.street} />
        <text x={STREET.x + STREET.w / 2} y="42" textAnchor="middle" className={styles.place}>{t('Internet', 'Internet')}</text>
        <text x={STREET.x + STREET.w / 2} y="60" textAnchor="middle" className={styles.caption}>{t('veřejná síť', 'public network')}</text>
        <text x={STREET.x + STREET.w / 2} y="148" textAnchor="middle" className={styles.caption}>{t('neověřený', 'unauthenticated')}</text>
        <text x={STREET.x + STREET.w / 2} y="164" textAnchor="middle" className={styles.caption}>{t('zdroj', 'source')}</text>

        {ZONE_IDS.map((id, n) => {
          const z = summary.zones[n]
          const x = doorX(n)
          const state = sceneState(z)
          const holes = holePlan(z)
          const figure = ZONE_ATTACKER[id]
          const pressing = state === 'findings' || state === 'unrated'
          return <g key={id} role="button" tabIndex={0} aria-pressed={selected === id}
            aria-label={`${DOOR_NAME[id][language]}: ${describe(z, language).replaceAll('\n', '. ')}. ${figure.name[language]} ${language === 'cs' ? 'mimo zónu' : 'outside the zone'}`}
            className={selected === id ? styles.roomOn : styles.room} data-zone={id} data-state={state} data-holes={holes.length} data-attacker={id} data-stance={pressing ? 'try' : 'wait'} data-door={id}
            onClick={() => onSelect(selected === id ? null : id)} onKeyDown={e => activate(e, () => onSelect(selected === id ? null : id))}>
            <rect x={x} y={DOOR.y} width={DOOR.w} height={DOOR.h} rx={id === 'vault' ? 18 : 7} />
            <DoorFace id={id} x={x} y={DOOR.y} w={DOOR.w} h={DOOR.h} state={state} />
            <rect x={approachX(n)} y={DOOR.y} width={APPROACH - 6} height={DOOR.h} rx="8" className={styles.approach} />
            {pressing && <line x1={approachX(n) + 62} y1={168} x2={x + 8} y2={168} className={styles.reach} />}
            <text x={x + DOOR.w / 2} y={28} textAnchor="middle" className={styles.place}>{DOOR_NAME[id][language]}</text>
            <text x={x + DOOR.w / 2} y={44} textAnchor="middle" className={styles.caption}>{ZONE_TEXT[id].place[language]}</text>
            <RoomCounts z={z} x={x + DOOR.w / 2} y={60} language={language} compact />
            <text x={x + DOOR.w / 2} y={(z.kev || (state === 'findings' && z.unrated > 0) || (state === 'unrated' && z.kev)) ? 88 : 76} textAnchor="middle" className={styles.caption}>{language === 'cs'
              ? `pokrytí ${z.scanned}/${z.running}${state === 'findings' && z.unrated > 0 ? ` · ${bound(z)}${z.unrated} bez záv.` : ''}`
              : `coverage ${z.scanned}/${z.running}${state === 'findings' && z.unrated > 0 ? ` · ${bound(z)}${z.unrated} unrated` : ''}`}</text>
            {holes.map((hole, i) => {
              const [hx, hy] = holeAt(id, i, x, DOOR.y, DOOR.w, DOOR.h)
              return <HoleMark key={`${id}-${i}`} hole={hole} x={hx} y={hy} />
            })}
            <g data-attacker-figure={id}>
              <RoomFigure href={figure.src} wait={!pressing}
                x={approachX(n) + 14} y={pressing ? 118 : 128} w={46} h={68} />
            </g>
            <text x={approachX(n) + (APPROACH - 6) / 2} y={206} textAnchor="middle" className={styles.approachName}>{figure.short[language]}</text>
            <text x={approachX(n) + (APPROACH - 6) / 2} y={220} textAnchor="middle" className={styles.outside}>{pressing
              ? t('zneužitelné', 'exploitable')
              : state === 'unchecked' ? t('neověřeno', 'unverified') : t('bez nálezu', 'no finding')}</text>
            {hiddenHoles(z) > 0 && <text x={x + DOOR.w / 2} y={268} textAnchor="middle" className={styles.more}>+{bound(z)}{hiddenHoles(z)}</text>}
            {state === 'clean' && <text x={x + DOOR.w / 2} y={268} textAnchor="middle" className={styles.intact}>{t('úplný sken', 'full scan')}</text>}
            {state === 'unchecked' && <text x={x + DOOR.w / 2} y={268} textAnchor="middle" className={styles.unknown}>{t('sken neúplný', 'scan incomplete')}</text>}
          </g>
        })}

        <rect x={vaultX()} y={DOOR.y} width={VAULT.w} height={DOOR.h} rx="12" className={styles.vaultRoom} />
        <text x={vaultX() + VAULT.w / 2} y={DOOR.y + 78} textAnchor="middle" className={styles.place}>{t('Trezor', 'Vault')}</text>
        <text x={vaultX() + VAULT.w / 2} y={DOOR.y + 98} textAnchor="middle" className={styles.caption}>{t('chráněné služby', 'protected services')}</text>

        {summary.unplaced && <UnplacedRoom z={summary.unplaced} selected={selected === 'unplaced'} language={language}
          onSelect={() => onSelect(selected === 'unplaced' ? null : 'unplaced')} />}
      </svg>
      <ul className={styles.legend}>
        <li><i className={styles.swatch} data-kind="critical" />{t('Kritická', 'Critical')}</li>
        <li><i className={styles.swatch} data-kind="high" />{t('Vysoká', 'High')}</li>
        <li><i className={styles.swatch} data-kind="medium" />{t('Střední', 'Medium')}</li>
        <li><i className={styles.swatch} data-kind="unrated" />{t('Bez závažnosti', 'Unrated')}</li>
        <li>{t('KEV je počet u dveří. Otvor sám neříká, který nález se už zneužívá.', 'KEV is the count beside the door. A hole does not say which finding is already exploited.')}</li>
      </ul>
    </div>
    <p className={styles.who}>{t(
      'Dokud se otvory vejdou na dveře, každý je jeden nález. Při vyšším počtu ukazují poměr závažností a počet zůstává v číslech; při neúplném skenu je označený jako ≥. Dveře bez otvoru jsou bez nálezu jen po úplném skenu.',
      'While the holes fit on the door, each one is a finding. Past that, the holes show the severity mix and the counts stay beside the door; a partial scan marks them as lower bounds. A door with no hole is free of findings only after a complete scan.')}</p>
    <div className={styles.cards}>{shownZones(summary).map(z => {
      const { icon: Icon, name, who } = ZONE_TEXT[z.id]
      return <button type="button" key={z.id} data-zone={z.id} aria-pressed={selected === z.id} className={styles.card} onClick={() => onSelect(selected === z.id ? null : z.id)}>
        <span className={styles.name}><Icon size={15} aria-hidden="true" />{name[language]}</span>
        <span className={styles.who}>{who[language]}</span>
        <span className={styles.who}>{language === 'cs'
          ? `Model hrozby: ${ZONE_ATTACKER[z.id].name.cs}`
          : `Threat model: ${ZONE_ATTACKER[z.id].name.en}`}</span>
        <span className={styles.nums}><Numbers z={z} language={language} /></span>
        {zoneState(z) === 'findings' && <span className={styles.who}>{language === 'cs'
          ? `Z toho jen přibalené: ${bound(z)}${z.bundled}${z.unrated ? ` · navíc bez závažnosti: ${bound(z)}${z.unrated}` : ''}`
          : `Of these, only bundled: ${bound(z)}${z.bundled}${z.unrated ? ` · plus unrated: ${bound(z)}${z.unrated}` : ''}`}</span>}
        <span className={styles.who}>{language === 'cs' ? `Zkontrolováno ${z.scanned} z ${z.running}` : `Checked ${z.scanned} of ${z.running}`}</span>
        <span className={styles.track} aria-hidden="true"><span style={{ width: `${z.running ? Math.round(z.scanned / z.running * 100) : 0}%` }} /></span>
      </button>
    })}</div>
    {zone && <div className={styles.detail} role="status">
      <strong>{ZONE_TEXT[zone.id].name[language]}</strong>: {ZONE_TEXT[zone.id].what[language]}{' '}
      {describe(zone, language).split('\n').slice(1).join(' · ')}.
      {' '}{attackerLine(zone, language)}
      {act && <> {language === 'cs' ? 'Z toho řešit hned' : 'Of these, act now'}: <strong>{bound(zone)}{act[zone.id]}</strong>.</>}
      {zone.id === 'internet' && summary.audiences.length > 0 && <ul className={styles.split}>{summary.audiences.map(a => <li key={a.id}>
        {AUDIENCE_TEXT[a.id][language]}:{' '}<span className={styles.nums}><Numbers z={a} language={language} /></span>
      </li>)}</ul>}
    </div>}
    <p className={styles.who}>{language === 'cs'
      ? 'Jen přibalené = součást je v obrazu služby, ale při jednorázovém měření ji žádný běžící program neměl načtenou. Předběžný údaj, celkové počty nesnižuje. Položky KEV se sem nikdy nepočítají.'
      : 'Only bundled = the component is in the service image, but no running program had it loaded in a one-off measurement. Preliminary; it does not lower the totals. KEV items never count here.'}</p>
    <p className={styles.who}>
      {language === 'cs' ? 'Síťová pravidla změřena' : 'Network rules measured'}: {new Date(summary.measuredAt).toLocaleString(language === 'cs' ? 'cs-CZ' : 'en-GB')}
    </p>
  </section>
}
