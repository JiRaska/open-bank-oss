// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

// ADR-0408: vulnerabilities by distance from the internet. The bar is the top-bar summary, the
// map explains the four zones to a reader who has never seen a CVE. Neither says "attack": the
// animation only walks through the doors.

import Link from 'next/link'
import { useEffect, useRef, useState } from 'react'
import { Globe, HelpCircle, IdCard, Server, Lock, Play, type LucideIcon } from 'lucide-react'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { useLanguage, type Language } from '@/lib/i18n/LanguageContext'
import { ZONE_IDS, type AudienceSplit, type GroupPosture, type ZoneId, type ZoneKey, type ZonePosture, type ZoneSummary } from '@/lib/security/vulnZones'
import styles from './VulnZones.module.css'

type Pair = Bilingual
export const ZONE_TEXT: Record<ZoneKey, { icon: LucideIcon; name: Pair; place: Pair; who: Pair; what: Pair; step: Pair }> = {
  internet: { icon: Globe, name: bi('Veřejné', 'Public'), place: bi('Přepážka', 'Counter'),
    who: bi('Aplikace odpovídá komukoli z internetu, i když pak chce přihlášení.', 'The app answers anyone on the internet, even if it then asks to sign in.'),
    what: bi('Bankovní rozhraní pro zákazníky, společná vstupní brána a naše nástroje, které mají vlastní přihlášení.', 'Customer banking interfaces, the shared front gate, and our tools that have their own sign-in.'),
    step: bi('Přepážka je otevřená všem, proto se opravuje první.', 'The counter is open to everyone, so it is fixed first.') },
  staff: { icon: IdCard, name: bi('Za přihlášením', 'Behind sign-in'), place: bi('Za recepcí', 'Past reception'),
    who: bi('Brána pustí dál jen přihlášeného zaměstnance.', 'The gate only lets a signed-in employee through.'),
    what: bi('Dohledové nástroje. Bez přihlášení se k nim požadavek vůbec nedostane.', 'Monitoring tools. Without signing in, a request never reaches them.'),
    step: bi('Za recepci se dostane jen přihlášený zaměstnanec.', 'Only a signed-in employee gets past reception.') },
  inside: { icon: Server, name: bi('Uvnitř', 'Inside'), place: bi('Zázemí', 'Back office'),
    who: bi('Dostupné až po průniku do jiné služby.', 'Reachable only after another service is broken into.'),
    what: bi('Vnitřní služby a zatím i databáze.', 'Internal services and, for now, databases too.'),
    step: bi('Do zázemí by vedla cesta jen přes chybu v přepážce.', 'The back office is only reachable through a fault at the counter.') },
  vault: { icon: Lock, name: bi('Trezor', 'Vault'), place: bi('Trezor', 'Vault'),
    who: bi('Smí sem jen vyjmenované služby.', 'Only named services may enter.'),
    what: bi('Veřejná služba se sem nepřipojí.', 'A public service cannot connect here.'),
    step: bi('Dveře trezoru veřejné službě neotevřou.', 'The vault door does not open for a public service.') },
  unplaced: { icon: HelpCircle, name: bi('Nezařazeno', 'Not placed'), place: bi('Nezařazeno', 'Not placed'),
    who: bi('Nové služby, u kterých ještě není změřeno, kdo se k nim dostane.', 'New services; who can reach them is not measured yet.'),
    what: bi('Do zóny se zařadí při dalším měření síťových pravidel.', 'They get a zone at the next measurement of the network rules.'),
    step: bi('Zařadí se při dalším měření.', 'Placed at the next measurement.') },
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
    : z.running > 0 && z.scanned === z.running ? 'clean' : 'unchecked'
const bound = (z: GroupPosture) => (z.scanned < z.running ? '≥' : '')

function Numbers({ z, language }: { z: GroupPosture; language: Language }) {
  const state = zoneState(z)
  if (state === 'clean') return <span className={styles.clean}>{language === 'cs' ? 'bez nálezu' : 'no findings'}</span>
  if (state === 'unrated') return <span className={styles.muted}>{language === 'cs' ? `${bound(z)}${z.unrated} bez závažnosti` : `${bound(z)}${z.unrated} unrated`}</span>
  if (state === 'unchecked') return <span className={styles.muted}>{language === 'cs' ? `? nic v ${z.scanned} z ${z.running}` : `? none in ${z.scanned} of ${z.running}`}</span>
  const ge = bound(z)
  return <>
    <span className={styles.c}>C&nbsp;{ge}{z.counts.critical}</span>{' '}
    <span className={styles.h}>H&nbsp;{ge}{z.counts.high}</span>{' '}
    <span className={styles.m}>M&nbsp;{ge}{z.counts.medium}</span>{' '}
    {z.kev !== null && z.kev > 0 && <span className={styles.k}>KEV&nbsp;{ge}{z.kev}</span>}
  </>
}

function describe(z: ZonePosture, language: Language): string {
  const i = language, x = ZONE_TEXT[z.id], ge = bound(z)
  const extra = language === 'cs'
    ? `\nJen přibalené (předběžně): ${z.bundled} · Bez závažnosti: ${z.unrated}`
    : `\nOnly bundled (preliminary): ${z.bundled} · Unrated: ${z.unrated}`
  return `${x.name[i]}: ${x.who[i]}\n` + ((language === 'cs'
    ? `${ge}${z.counts.critical} kritických, ${ge}${z.counts.high} vysokých, ${ge}${z.counts.medium} středních, KEV ${z.kev === null ? 'neznámé' : `${ge}${z.kev}`} (opravit přednostně)\nZkontrolováno ${z.scanned} z ${z.running} kontejnerů`
    : `${ge}${z.counts.critical} critical, ${ge}${z.counts.high} high, ${ge}${z.counts.medium} medium, KEV ${z.kev === null ? 'unknown' : `${ge}${z.kev}`} (fix first)\nChecked ${z.scanned} of ${z.running} containers`) + extra)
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

const STOP: Record<ZoneId, number> = { internet: 149, staff: 218, inside: 449, vault: 518 }

export function VulnZoneMap({ summary, act, selected, onSelect }: {
  summary: ZoneSummary; act: Record<ZoneKey, number> | null; selected: ZoneKey | null; onSelect: (z: ZoneKey | null) => void
}) {
  const { language } = useLanguage()
  const [at, setAt] = useState<ZoneId | null>(null)
  const timers = useRef<ReturnType<typeof setTimeout>[]>([])
  useEffect(() => () => timers.current.forEach(clearTimeout), [])
  const play = () => {
    timers.current.forEach(clearTimeout)
    setAt(null)
    timers.current = ZONE_IDS.map((z, n) => setTimeout(() => setAt(z), 150 + n * 2600))
  }
  const shown = at ?? selected
  const zone = shownZones(summary).find(z => z.id === selected)
  return <section aria-label={language === 'cs' ? 'Zóny podle vzdálenosti od internetu' : 'Zones by distance from the internet'} data-testid="vuln-zone-map" className={styles.map}>
    <h2 className={styles.title}>{language === 'cs' ? 'Jak daleko je to od ulice' : 'How far it is from the street'}</h2>
    <p className={styles.lead}>{language === 'cs'
      ? 'Každá zóna ukazuje vše, co v ní běží. Jedna chyba může být ve více zónách, proto se čísla zón nesčítají.'
      : 'Each zone shows everything that runs in it. One issue can be in several zones, so do not add the zones up.'}</p>
    <svg viewBox="0 0 680 152" className={styles.svg} role="img" aria-label={language === 'cs'
      ? 'Cesta od ulice přes přepážku, recepci a zázemí až k trezoru' : 'The way from the street past the counter, reception and back office to the vault'}>
      {ZONE_IDS.map((id, n) => {
        const x = 80 + n * 150
        return <g key={id} className={shown === id ? styles.roomOn : styles.room}>
          <rect x={x} y={8} width={138} height={112} rx={6} />
          <text x={x + 69} y={36} textAnchor="middle" className={styles.place}>{ZONE_TEXT[id].place[language]}</text>
          <text x={x + 69} y={142} textAnchor="middle" className={styles.caption}>{ZONE_TEXT[id].name[language]}</text>
          <line x1={x} x2={x} y1={84} y2={116} className={n === 0 ? styles.open : styles.door} />
        </g>
      })}
      <text x={36} y={142} textAnchor="middle" className={styles.caption}>{language === 'cs' ? 'Ulice' : 'Street'}</text>
      <circle cx={0} cy={100} r={8} className={styles.walker} style={{ transform: `translateX(${at ? STOP[at] : 36}px)` }} />
    </svg>
    <div className={styles.play}>
      <button type="button" className="btn btn-secondary" onClick={play}><Play size={14} aria-hidden="true" /> {language === 'cs' ? 'Ukázat cestu' : 'Show the way'}</button>
      <span aria-live="polite">{at ? ZONE_TEXT[at].step[language] : language === 'cs' ? 'Čím dál od ulice, tím víc dveří je v cestě.' : 'The further from the street, the more doors are in the way.'}</span>
    </div>
    <div className={styles.cards}>{shownZones(summary).map(z => {
      const { icon: Icon, name, who } = ZONE_TEXT[z.id]
      return <button type="button" key={z.id} data-zone={z.id} aria-pressed={selected === z.id} className={styles.card} onClick={() => onSelect(selected === z.id ? null : z.id)}>
        <span className={styles.name}><Icon size={15} aria-hidden="true" />{name[language]}</span>
        <span className={styles.who}>{who[language]}</span>
        <span className={styles.nums}><Numbers z={z} language={language} /></span>
        {zoneState(z) === 'findings' && <span className={styles.who}>{language === 'cs'
          ? `Z toho jen přibalené: ${z.bundled}${z.unrated ? ` · navíc bez závažnosti: ${z.unrated}` : ''}`
          : `Of these, only bundled: ${z.bundled}${z.unrated ? ` · plus unrated: ${z.unrated}` : ''}`}</span>}
        <span className={styles.who}>{language === 'cs' ? `Zkontrolováno ${z.scanned} z ${z.running}` : `Checked ${z.scanned} of ${z.running}`}</span>
        <span className={styles.track} aria-hidden="true"><span style={{ width: `${z.running ? Math.round(z.scanned / z.running * 100) : 0}%` }} /></span>
      </button>
    })}</div>
    {zone && <div className={styles.detail} role="status">
      <strong>{ZONE_TEXT[zone.id].name[language]}</strong>: {ZONE_TEXT[zone.id].what[language]}{' '}
      {describe(zone, language).split('\n')[1]}.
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
