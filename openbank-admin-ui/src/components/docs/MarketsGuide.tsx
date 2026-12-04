// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
'use client'

// "Markets and distribution" guide (#16327). Sources: ADR-0380 (accepted), ADR-0394 (PROPOSED,
// labelled as such wherever it is the only source), ADR-0152, ADR-0337, ADR-0352, ADR-0031.
// Enums, refusal signals and ADR statuses are read from `facts` (markets.json), never re-typed.

import Link from 'next/link'
import { Globe } from 'lucide-react'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { DocsPageHeader } from '@/components/docs/DocsPageHeader'
import { MarketsAsk } from '@/components/docs/MarketsAsk'
import { Mermaid } from '@/components/docs/Mermaid'
import { bi, type Bilingual } from '@/lib/i18n/bilingual'
import { deliveryPhase, type DeliveryPhase, type MarketsFacts } from '@/lib/docs/marketsFacts'

type T = (cs: string, en: string) => string

const ADMISSION_CHART = `flowchart LR
  E["Licensed entity scope"] --> I{"Intersection"}
  G["Active grant for exact key"] --> I
  P["Partner and programme (proposed ADR-0394)"] --> I
  C["Verified customer facts"] --> I
  K["Signed pack-set digest"] --> I
  I -->|"all hold"| A["Single-use permit consumed"]
  I -->|"any missing"| R["Refused, stable reason"]
  subgraph Layers["Pack layers: only narrow"]
    L1["1 Platform invariants"] --> L2["2 EU and home country"] --> L3["3 Host country"] --> L4["4 Operating model"] --> L5["5 Distribution"] --> L6["6 Programme"]
  end
  L6 --> K`

export function MarketsGuide({ facts }: { facts: MarketsFacts | null }) {
  const { t } = useLanguage()
  const proposed = t('navrženo (ADR-0394)', 'proposed (ADR-0394)')

  return (
    <div className="docs-printable">
      <DocsPageHeader
        crumbs={<>
          <span>OpenBank</span><span className="breadcrumb-sep">/</span>
          <Link href="/docs" style={{ color: 'inherit', textDecoration: 'none' }}>{t('Dokumentace', 'Docs')}</Link>
          <span className="breadcrumb-sep">/</span>
          <span className="breadcrumb-current">{t('Trhy a distribuce', 'Markets and distribution')}</span>
        </>}
        title={t('Trhy a distribuce', 'Markets and distribution')}
        subtitle={t(
          'Jak banka nabízí produkty v jiných zemích EU, kdo je regulovaným poskytovatelem a co smí AI. Vychází z ADR-0380 (přijato) a ADR-0394 (zatím jen návrh).',
          'How the bank offers products in other EU states, who is the regulated provider, and what AI may do. Based on ADR-0380 (accepted) and ADR-0394 (still a proposal).',
        )}
        icon={<Globe aria-hidden="true" size={18} style={{ color: 'var(--accent)' }} />}
      />

      <MarketsAsk />

      <Delivery facts={facts} t={t} />

      <Section title={t('Provozní modely', 'Operating models')}>
        <table className="table" data-testid="operating-models">
          <thead><tr><th>{t('Model', 'Model')}</th><th>{t('Význam', 'Meaning')}</th><th>{t('Stav', 'Status')}</th></tr></thead>
          <tbody>
            <tr><td><code>HOME</code></td><td>{t('Banka působí ve své domovské zemi podle vlastní licence.', 'The bank operates in its home country under its own licence.')}</td><td>{proposed}</td></tr>
            <tr><td><code>FOS</code></td><td>{t('Volné poskytování služeb do hostitelské země bez provozovny; účtuje se domovskou cestou.', 'Freedom to provide services into a host state without an establishment; booked on the home route.')}</td><td>{t('ADR-0380, v kontraktu', 'ADR-0380, in the contract')}</td></tr>
            <tr><td><code>BRANCH</code></td><td>{t('Pobočka jako provozovna téže banky; účtuje se cestou pobočky.', 'A branch as an establishment of the same bank; booked on the branch route.')}</td><td>{t('ADR-0380, v kontraktu', 'ADR-0380, in the contract')}</td></tr>
          </tbody>
        </table>
        <p>{t(
          'Dnešní kontrakt katalogu a knihovna openbank-libs-market znají jen FOS a BRANCH a hostitelská země nesmí být CZ. HOME jako hodnota modelu je zatím jen návrh ADR-0394.',
          'Today the catalogue contract and openbank-libs-market know only FOS and BRANCH, and the host country may not be CZ. HOME as a model value is only proposed by ADR-0394.',
        )}</p>
      </Section>

      <Section title={t('Dceřiná společnost a core-as-a-service', 'Subsidiary and core-as-a-service')}>
        <p>{t(
          'Dceřiná banka není provozní model, ale samostatná licencovaná entita, která působí jako HOME ve své zemi. Klientská instituce v režimu core-as-a-service je také samostatný regulovaný poskytovatel; platforma je jejím poskytovatelem ICT služeb.',
          'A subsidiary bank is not an operating model but a separate licensed entity operating HOME in its own country. A client institution using core-as-a-service is likewise its own regulated provider; the platform is its ICT service provider.',
        )} <em>({proposed})</em></p>
        <p>{t(
          'Každá licencovaná entita má vlastní nasazení: vlastní databáze, klíče, OPA bundle a realm. Žádný tenant_id ve schématu. To je platný invariant ADR-0152 a ADR-0337 jej uplatňuje pro účetní knihy další entity.',
          'Each licensed entity has its own deployment: its own databases, keys, OPA bundle and realm. No tenant_id in any schema. That is the in-force ADR-0152 invariant, which ADR-0337 applies to a further entity\'s books.',
        )}</p>
      </Section>

      <Section title={t('Distribuční uspořádání', 'Distribution arrangements')}>
        <p>{t(
          'Navržené hodnoty: DIRECT, TIED_AGENT, CREDIT_INTERMEDIARY, EMBEDDED_PARTNER, WHITE_LABEL. Partner (BaaS) distribuuje produkty banky pod svou značkou v rámci programu, který patří právě jedné licencované entitě. Program je dimenze uvnitř entity, ne tenant; zákazník patří entitě, ne partnerovi.',
          'Proposed values: DIRECT, TIED_AGENT, CREDIT_INTERMEDIARY, EMBEDDED_PARTNER, WHITE_LABEL. A BaaS partner distributes the bank\'s products under its own brand within a programme belonging to exactly one licensed entity. A programme is a dimension inside the entity, not a tenant; the customer belongs to the entity, not the partner.',
        )} <em>({proposed})</em></p>
      </Section>

      <Section title={t('Kdo je regulovaný poskytovatel a kdo nese povinnosti', 'Who is the regulated provider and who holds the duties')}>
        <table className="table" data-testid="duty-table">
          <thead><tr>
            <th>{t('Uspořádání', 'Arrangement')}</th><th>{t('Regulovaný poskytovatel', 'Regulated provider')}</th>
            <th>AML/CFT</th><th>{t('Pojištění vkladů', 'Deposit guarantee')}</th><th>{t('Jednání a stížnosti', 'Conduct and complaints')}</th>
          </tr></thead>
          <tbody>
            <tr><td>{t('Přímo, FOS, pobočka', 'Direct, FOS, branch')}</td><td>{t('Licencovaná banka', 'The licensed bank')}</td><td>{t('Banka', 'The bank')}</td><td>{t('Domovský systém banky, jeden limit napříč FOS a pobočkami', 'The bank\'s home scheme, one limit across FOS and branches')}</td><td>{t('Banka', 'The bank')}</td></tr>
            <tr><td>{t('BaaS partner', 'BaaS partner')} ({proposed})</td><td>{t('Licencovaná entita, ne partner', 'The licensed entity, not the partner')}</td><td>{t('Entita; partner smí provést CDD jako outsourcing, výsledek je tvrzení k ověření', 'The entity; the partner may perform CDD as outsourcing, its result is a claim to verify')}</td><td>{t('Entita; značka partnera nesmí naznačovat další limit', 'The entity; a partner brand must not suggest an extra limit')}</td><td>{t('Entita schvaluje komunikaci a přijímá stížnosti', 'The entity approves communications and receives complaints')}</td></tr>
            <tr><td>{t('Dceřiná banka, SaaS klient', 'Subsidiary, SaaS client')} ({proposed})</td><td>{t('Ta entita sama', 'That entity itself')}</td><td>{t('Ta entita', 'That entity')}</td><td>{t('Systém té entity', 'That entity\'s scheme')}</td><td>{t('Ta entita', 'That entity')}</td></tr>
          </tbody>
        </table>
        <p>{t('Právní klasifikace je vstup od právníků, software ji neodvozuje.', 'The legal classification is an input from legal, never inferred by software.')}</p>
      </Section>

      <Section title={t('Přijetí jako průnik', 'Admission as an intersection')}>
        <p>{t(
          'Závazek je přijat, jen když platí všechny podmínky zároveň; chybějící vstup znamená odmítnutí. Vrstvy balíčků smí pravidla jen zužovat. Partner, program a šest vrstev jsou návrh ADR-0394; jednorázový permit a jeho spotřeba jsou ADR-0380.',
          'A commitment is admitted only when every condition holds at once; a missing input refuses. Pack layers may only narrow. Partner, programme and the six layers are proposed by ADR-0394; the single-use permit and its consumption are ADR-0380.',
        )}</p>
        <Mermaid chart={ADMISSION_CHART} />
      </Section>

      <Section title={t('Životní cyklus grantu', 'Grant lifecycle')}>
        <p>
          <strong>{t('Dnes v kódu: ', 'Today in code: ')}</strong>
          <span data-testid="grant-states">{facts ? facts.grantStates.join(' → ') : t('nedostupné v tomto buildu', 'not available in this build')}</span>
          {'. '}{t('Navrhovatel a schvalovatel musí být různé osoby s ověřenou autoritou.', 'Proposer and approver must be different people with verified authority.')}
        </p>
        <p>
          <strong>{t('Plánováno (ADR-0380 D6): ', 'Planned (ADR-0380 D6): ')}</strong>
          DRAFT → REVIEWED → READY → ACTIVE, SUSPENDED_FOR_NEW_BUSINESS, RETIRED.{' '}
          {t('ACTIVE vyžaduje skutečné splnění podmínek pasportu a podpisy právního, compliance a provozního útvaru.', 'ACTIVE needs real passport start conditions and legal, compliance and operations sign-off.')}
        </p>
      </Section>

      <Section title={t('Trh jako kód', 'Market as Code')}>
        <p>{t(
          'Vrstvy trhu jako podepsané JSON artefakty v gitu na mechanismu Product as Code (ADR-0352): kanonický hash, podpis při publikaci, manifest trhu jako soupis podepsaných závislostí, dvě schválení a aktivace grantu stále jako samostatný krok.',
          'Market layers as signed JSON artefacts in git on the Product as Code machinery (ADR-0352): canonical hash, signature on publication, the market manifest as a bill of signed dependencies, two approvals, and grant activation still a separate step.',
        )} <em>({proposed}, D7)</em></p>
      </Section>

      <Section title={t('Co smí AI', 'What AI may do')}>
        <ul>
          <li>{t('Smí: vysvětlit, navrhnout koncept, podat návrh ke schválení.', 'May: explain, draft, submit a proposal for approval.')}</li>
          <li>{t('Nesmí: certifikovat použitelnost, schválit ani aktivovat trh, podat výkaz. MCP nemá žádný nástroj pro podpis, schválení či aktivaci.', 'May not: certify applicability, approve or activate a market, submit a filing. MCP has no sign, approve or activate tool.')}</li>
        </ul>
        <p>{t('Zdroje: ADR-0380 D6, ADR-0031.', 'Sources: ADR-0380 D6, ADR-0031.')}</p>
      </Section>

      <Glossary facts={facts} t={t} />
    </div>
  )
}

const PHASE: Record<DeliveryPhase, Bilingual> = {
  'not-merged': bi('návrh, není v main', 'proposal, not merged'),
  proposed: bi('navrženo', 'proposed'),
  planned: bi('přijato, plánováno', 'accepted, planned'),
  partial: bi('přijato, částečně dodáno', 'accepted, partially delivered'),
  shipped: bi('dodáno', 'delivered'),
  invariant: bi('platný invariant', 'invariant in force'),
  unknown: bi('neznámý stav', 'unknown status'),
}

function Delivery({ facts, t }: { facts: MarketsFacts | null; t: T }) {
  return (
    <Section title={t('Co je dodáno dnes a co je plánováno', 'What is delivered today vs planned')}>
      {facts ? (
        <ul data-testid="delivery">
          {facts.adrs.map(adr => {
            const phase = deliveryPhase(adr)
            return (
              <li key={adr.number} data-adr={adr.number} data-phase={phase}>
                <strong>ADR-{adr.number}</strong>{adr.title ? ` ${adr.title}` : ''}: {t(PHASE[phase].cs, PHASE[phase].en)}
              </li>
            )
          })}
        </ul>
      ) : <p>{t('Odvozená data nejsou v tomto buildu k dispozici.', 'Derived data is not available in this build.')}</p>}
      <p style={{ fontSize: 12 }}>{t('Odvozeno z docs/adr/index.json při buildu.', 'Derived from docs/adr/index.json at build time.')}</p>
    </Section>
  )
}

function Glossary({ facts, t }: { facts: MarketsFacts | null; t: T }) {
  return (
    <Section title={t('Slovník a kódy odmítnutí', 'Glossary and refusal codes')}>
      {!facts ? <p>{t('Odvozená data nejsou v tomto buildu k dispozici.', 'Derived data is not available in this build.')}</p> : (
        <div data-testid="markets-glossary">
          <dl>
            <dt>{t('Režimy pasportu', 'Passport modes')}</dt><dd>{facts.operatingModes.map(m => <code key={m} style={{ marginRight: 6 }}>{m}</code>)}</dd>
            <dt>{t('Stavy grantu', 'Grant states')}</dt><dd>{facts.grantStates.map(s => <code key={s} style={{ marginRight: 6 }}>{s}</code>)}</dd>
            {facts.admissionOperations.map(op => (
              <div key={op.schema}>
                <dt>{t('Operace přijetí', 'Admission operations')} ({op.scope})</dt>
                <dd>{op.operations.map(o => <code key={o} style={{ marginRight: 6 }}>{o}</code>)}</dd>
              </div>
            ))}
          </dl>
          <table className="table">
            <thead><tr><th>{t('Operace', 'Operation')}</th><th>{t('Odmítnutí', 'Refusal')}</th><th>{t('Hlavička', 'Header')}</th></tr></thead>
            <tbody>
              {facts.refusals.map(r => (
                <tr key={r.operationId}>
                  <td><code>{r.operationId}</code></td>
                  <td>{r.status} {r.description}</td>
                  <td>{r.headers.map(h => `${h.name}: ${h.values.join('|')}`).join(', ')}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {facts.reasonCodeEnum === null && (
            <p data-testid="no-reason-enum">{t(
              'Kontrakt zatím nedeklaruje výčet kódů důvodů odmítnutí; stabilní důvod požaduje ADR-0380 D2.',
              'The contract does not yet declare a refusal reason-code enum; ADR-0380 D2 requires a stable reason.',
            )}</p>
          )}
          <p style={{ fontSize: 12 }}>{t('Zdroje: ', 'Sources: ')}{facts.sources.map(s => <code key={s} style={{ marginRight: 6 }}>{s}</code>)}</p>
        </div>
      )}
    </Section>
  )
}

function Section({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="card" style={{ padding: 20, marginBottom: 16 }}>
      <h2 style={{ fontSize: 15, fontWeight: 700, color: 'var(--text-primary)', margin: '0 0 12px' }}>{title}</h2>
      {children}
    </section>
  )
}
