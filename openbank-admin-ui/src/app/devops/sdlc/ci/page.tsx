// SPDX-License-Identifier: Apache-2.0
'use client'

import Link from 'next/link'
import { ArrowRight, Clock3, GitPullRequest, ShieldCheck, TrainFront, Wrench } from 'lucide-react'
import { DocsPageHeader } from '@/components/docs/DocsPageHeader'
import { MergeTrainJourney } from '@/components/devops/MergeTrainJourney'
import { SdlcContext, SdlcGuideNav } from '@/components/devops/SdlcGuideNav'
import { CI_CHECKS } from '@/components/devops/sdlc-content'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import evidence from '../../../../../sdlc-evidence.json'
import styles from '@/components/devops/SdlcGuide.module.css'

// Match the exact agent and CLI output in either language.
const deniedDomain = 'domain not allowed'
const queuedUpload = 'Upload queued for processing complete'

export default function CiGuidePage() {
  const { language, t } = useLanguage()
  const source = (path: string) => `https://github.com/JiRaska/open-bank-oss/blob/${evidence.revision ?? 'main'}/${path}`
  return <div className={styles.page}>
    <DocsPageHeader
      crumbs={<><span>OpenBank</span><span className="breadcrumb-sep">/</span><Link href="/devops/sdlc">SDLC</Link><span className="breadcrumb-sep">/</span><span className="breadcrumb-current">CI</span></>}
      title={t('CI: lví vláčky od změny ke společnému kódu', 'CI: lion trains from change to shared code')}
      subtitle={t('Jak u nás GitHub kontroluje změny, proč je vozíme společně a kdy je výpravčí pustí do hlavní větve.', 'How GitHub checks our changes, why they travel together and when the dispatcher lets them onto the main branch.')}
      icon={<TrainFront size={20} aria-hidden="true" />}
    />
    <SdlcGuideNav current="ci" />
    <SdlcContext current="ci" />
    <div className={styles.intro}><span className={styles.eyebrow}>{t('Nejdřív lidsky', 'In plain language')}</span><h2>{t('Zelené jednotlivě ještě neznamená zelené dohromady.', 'Green separately does not mean green together.')}</h2><p>{t('CI znamená průběžné ověřování změn. Je to naše zkušebna: než spojíme novou práci se společným kódem, stroje ověří, že se dá sestavit, chová se podle testů a splňuje pravidla. Merge-train navíc zkouší, zda si více změn navzájem nepřekáží.', 'CI means continuous integration. It is our test workshop: before new work joins the shared code, machines check that it builds, behaves as tested and meets the rules. The merge train additionally checks that multiple changes do not interfere with one another.')}</p></div>
    <MergeTrainJourney />

    <section className={styles.section} aria-labelledby="ci-checks"><h2 id="ci-checks">{t('Co kontroluje GitHub Actions?', 'What does GitHub Actions check?')}</h2><p className={styles.muted}>{t('GitHub Actions je vykonavatel automatických kontrol. Sada instrukcí se jmenuje workflow a její konkrétní spuštění je běh. U běžného PR se vybírají relevantní služby; sdílené změny rozšiřují záběr. Hlavní větev a pravidelný noční běh ověřují celou flotilu.', 'GitHub Actions executes automated checks. A set of instructions is a workflow; its execution is a run. A normal PR selects relevant services; shared changes broaden the scope. The main branch and scheduled nightly run verify the full fleet.')}</p>
      <div className={styles.grid}>{CI_CHECKS.map(([title, body], i) => <article className={styles.card} key={i}><h3><ShieldCheck size={18} aria-hidden="true" />{title[language]}</h3><p>{body[language]}</p></article>)}</div>
      <p className={styles.note}>{t('Ne každá zelená ikonka říká totéž. Některé kontroly jsou povinné, jiné poradní nebo se podle rozsahu změny nespustí. Odbavení vlaku vyžaduje povinné výsledky a deklarované dodatečné brány; neznámý výsledek potřebné kontroly není povolení.', 'Not every green icon means the same thing. Some checks are required, others advisory or omitted according to the change scope. Settlement needs required results and declared extra gates; an unknown required result is not permission.')}</p>
      <Link href="/devops/sdlc#gate-catalog">{t('Prozkoumat skutečný katalog CI bran →', 'Explore the actual CI gate catalogue →')}</Link>
    </section>

    <section className={styles.section} aria-labelledby="ci-egress">
      <h2 id="ci-egress">{t('Harden-Runner: kam se smí build připojit?', 'Harden-Runner: where can a build connect?')}</h2>
      <p>{t(
        'Na runnerech GitHubu spouští Services CI před checkoutem Harden-Runner v režimu block. Gradle může stahovat závislosti a testovací obrazy jen z povolených cílů. Stejná pravidla používají i vybrané samostatné Gradle joby. Pro npm ci platí vlastní seznam.',
        'On GitHub-hosted runners, Services CI starts Harden-Runner in block mode before checkout. Gradle can fetch dependencies and test images only from approved destinations. Selected standalone Gradle jobs share this policy. npm ci has its own list.',
      )}</p>
      <details className={styles.details}>
        <summary>{t('Jak najít a opravit zablokované spojení', 'How to diagnose and fix a blocked connection')}</summary>
        <p>{t('V logu jobu vyhledejte', 'Search the job log for')} <samp lang="en">{deniedDomain}</samp>. {t(
          'Podle času spojte záznam s konkrétním krokem. Zkontrolujte i přesměrování a náhradní zdroje. Třeba stažení obrazu z Docker Hubu může skrýt blokaci původního zrcadla.',
          'Match the timestamp to the step that made the request. Check redirects and fallbacks. For example, a successful Docker Hub pull can hide a blocked mirror.',
        )}</p>
        <p>{t('Pro společnou závislost upravte', 'For a shared dependency, edit')} <a href={source('.github/workflows/_service-ci-push-lane.yml')}>{t('pravidla Gradlu', 'the Gradle policy')}</a>.
          {' '}{t('Cíl potřebný jen pro jeden nástroj přidejte do', 'For a tool-specific destination, update')} <a href={source('.github/scripts/generate-service-ci-jobs.py')}><code>TOOL_ENDPOINTS</code></a>.
          {' '}{t('Povolte jen ověřený název hostitele a port. Spusťte generátor a zopakujte dotčený job na nové revizi.', 'Allow only the verified hostname and port. Run the generator and repeat the affected job on the new revision.')}</p>
        <code>python3 .github/scripts/generate-service-ci-jobs.py</code>
      </details>
      <details className={styles.details}>
        <summary>{t('Jak ověřit vzdálenou cache Gradlu', 'How to verify the Gradle remote cache')}</summary>
        <p>{t('Proměnná', 'The variable')} <code>GRADLE_CACHE_HOST</code> {t('musí obsahovat jen jméno hostitele z', 'must contain just the hostname from')} <code>GRADLE_CACHE_URL</code>.
          {' '}{t('Bez něj hostovaný build vzdálenou cache vynechá. V kroku Remote build cache ověřte nastavení a v logu Gradlu hledejte', 'Without it, the hosted build skips the remote cache. Check the Remote build cache step and search the Gradle log for')} <code>FROM-CACHE</code>.
          {' '}{t('Výsledek může pocházet i z lokální cache. Přístup ke vzdálené cache ověřte v síťovém logu runneru.', 'A hit can also come from the local cache. Confirm remote access in the runner network log.')}</p>
      </details>
      <details className={styles.details}>
        <summary>{t('Jak ověřit doručení coverage do Codecovu', 'How to verify coverage delivery to Codecov')}</summary>
        <p>{t('U úspěšného buildu s reportem Kover otevřete samostatný job', 'For a successful build with a Kover report, open the separate job')} <a href={source('.github/workflows/_service-ci-codecov.yml')}>Codecov</a>.
          {' '}{t('V logu hledejte', 'Look for')} <samp lang="en">{queuedUpload}</samp>.
          {' '}{t('Pokud job chybí, zkontrolujte, zda artefakt quality-evidence z téhož pokusu obsahuje report.xml. Souhrnný modul bez testů vlastní report nevytvoří.', 'If the job is missing, check the quality-evidence artifact from the same attempt for report.xml. An umbrella module without tests produces no report of its own.')}</p>
      </details>
    </section>

    <section className={styles.section} aria-labelledby="ci-dispatch"><h2 id="ci-dispatch">{t('Kdo sestavuje a odbavuje vlak?', 'Who builds and settles a train?')}</h2>
      <ol className={styles.deliveryPath}>
        <li><GitPullRequest size={22} aria-hidden="true" /><h3>{t('1. Připravit cestující', '1. Prepare passengers')}</h3><p>{t('Otevřený PR nesmí být koncept, musí mít povolené auto-merge, vlastní zelené kontroly a splňovat pravidla přijetí.', 'An open PR must not be a draft, must have auto-merge enabled, pass its own checks and meet admission rules.')}</p></li>
        <li><TrainFront size={22} aria-hidden="true" /><h3>{t('2. Build a publish', '2. Build and publish')}</h3><p>{t('Běžný vlak se složí nad main. Samostatný krok znovu odvodí a ověří obsah a vytvoří ověřovací PR pro společné CI.', 'A normal train is composed over main. A separate step re-derives and verifies its content, then creates a test PR for combined CI.')}</p></li>
        <li><ShieldCheck size={22} aria-hidden="true" /><h3>{t('3. Společná zkouška', '3. Combined checks')}</h3><p>{t('GitHub spustí běžné CI na přesné podobě carrieru. Lokomotiva ověřuje kombinaci, vlastní jízdenky PR zůstávají potřebné.', 'GitHub runs ordinary CI on the exact carrier revision. The engine verifies the combination; each PR still needs its own ticket.')}</p></li>
        <li><ArrowRight size={22} aria-hidden="true" /><h3>{t('4. Settle a sloučení', '4. Settle and merge')}</h3><p>{t('Další průchod bota vyhodnotí výsledek, znovu načte stav a slučuje zdrojové PR v ověřeném pořadí. Carrier se jako celek neslučuje.', 'A later bot pass judges the result, re-reads current state and merges source PRs in verified order. The carrier is not merged as one PR.')}</p></li>
      </ol>
      <details className={styles.details}><summary>{t('Technický detail: velikost vlaků a probouzení výpravčího', 'Technical detail: batch limits and dispatcher wake-ups')}</summary><p>{t(`Běžný vlak má výchozí limit ${evidence.train.batchSize} členů. Přísný carrier má limit ${evidence.train.strictBatchCap}, ale dávkování dovoluje jen úzké množině změn; změny rozhodující o kontrolách jezdí samostatně. Neznamená to, že každý přísný vlak veze více PR.`, `The normal train defaults to ${evidence.train.batchSize} members. The strict carrier cap is ${evidence.train.strictBatchCap}, but batching is allowed only for a narrow set of changes; changes that judge checks ride alone. This does not mean every strict carrier carries multiple PRs.`)}</p><p>{t('Výpravčí reaguje na vybrané události, například dokončení CI carrieru nebo povolení auto-merge. Plánovaný heartbeat je pojistka; harmonogram není záruka přesného času odjezdu.', 'The dispatcher reacts to selected events, such as carrier CI completion or enabling auto-merge. The scheduled heartbeat is a fallback, not a guarantee of exact departure time.')} <code>{evidence.train.heartbeat.join(', ')}</code></p><a href={source(evidence.sources.train)}>{t('Přesná konfigurace merge-train workflow', 'Exact merge-train workflow configuration')}</a></details>
    </section>

    <section className={styles.section} aria-labelledby="ci-waiting"><h2 id="ci-waiting">{t('Proč někdy stojíme na nádraží?', 'Why are we waiting at the station?')}</h2><div className={styles.grid}>
      <article className={styles.card}><h3><Clock3 size={18} aria-hidden="true" />{t('Ještě nejsme připravení', 'Not ready yet')}</h3><p>{t('CI běží nebo čeká na výpočetní kapacitu, PR je koncept, není zapnuté auto-merge či chybí potřebné schválení. Po změně revize se starý výsledek nemusí vztahovat na nový obsah.', 'CI is running or waiting for capacity, the PR is a draft, auto-merge is off or required authorization is missing. After a revision changes, old evidence may not apply to the new content.')}</p></article>
      <article className={styles.card}><h3><TrainFront size={18} aria-hidden="true" />{t('Trať je obsazená', 'The track is occupied')}</h3><p>{t('Přísná kolej může rezervovat main pro ověřovanou kombinaci. Pravidla střídání dávají prostor ostatním kolejím. Přednost, stáří a aktuální stav společně určují pořadí.', 'The strict lane can reserve main for the combination being checked. Fairness rules give the other lanes their turns. Priority, age and current state determine serving order together.')}</p></article>
      <article className={styles.card}><h3><Wrench size={18} aria-hidden="true" />{t('Změny si překážejí', 'Changes conflict')}</h3><p>{t('Konflikt s main potřebuje úpravu zdrojového PR. Při skutečně neúspěšné společné zkoušce se dávka půlí; samostatná vadná změna čeká na opravu.', 'A conflict with main needs the source PR updated. A genuinely failed combined check halves the batch; an isolated failing change waits for a fix.')}</p></article>
      <article className={styles.card}><h3><ShieldCheck size={18} aria-hidden="true" />{t('Rozbitá hlavní trať', 'Main is broken')}</h3><p>{t('Prokázaná oprava červené main má přednost. Nevytváříme nový běžný vlak nad rozbitou main jen proto, aby zopakoval stejnou chybu. Vada převzatá z main se automaticky nepřičítá cestujícímu.', 'A demonstrated fix for red main takes priority. We do not create a normal train over broken main merely to reproduce the same failure. A failure inherited from main is not automatically blamed on a passenger.')}</p></article>
    </div></section>
    <details className={styles.details}><summary>{t('Zelené CI, review a povolení ke sloučení jsou různé věci', 'Green CI, review and merge authorization are different things')}</summary><p>{t('Testy dokládají konkrétní chování, review posuzuje záměr a riziko. Politika žádá nezávislé review a u money-path vyšší nároky, ale nelze tvrdit, že samotný merge-train vynucuje počet lidských schválení. Zapnutí auto-merge vyjadřuje záměr odbavit PR po splnění podmínek; u větví codex/ navíc potřebujeme rozhodnutí vlastníka pro přesnou aktuální revizi.', 'Tests evidence specific behaviour; review assesses intent and risk. Policy asks for independent review and stronger money-path scrutiny, but the merge train itself does not enforce a count of human approvals. Enabling auto-merge expresses intent to settle the PR once its conditions are met; codex/ branches also require the owner’s decision on the exact current revision.')}</p></details>
    <div className={styles.nextChapter}><Link href="/devops/sdlc">← {t('Zpět do celého SDLC', 'Back to the whole SDLC')}</Link><Link href="/devops/sdlc/cd">{t('Dál: jak změnu nasazujeme', 'Next: how we deploy the change')} →</Link></div>
    <footer className={styles.sources}><p>{t('Průvodce vysvětluje proces. Ilustrace nejsou živé výsledky CI.', 'This guide explains the process. Illustrations are not live CI results.')} {t('Revize podkladů sestavení', 'Build evidence revision')}: <code>{evidence.revision?.slice(0, 8) ?? t('nedostupná; odkazy vedou na main', 'unavailable; links point to main')}</code></p><ul><li><a href={source('.github/scripts/merge-train.py')}>Merge-train</a></li><li><a href={source('.github/workflows/services-ci.yml')}>{t('Services CI', 'Services CI')}</a></li><li><a href={source('openbank-libs/governance/rules.yaml')}>{t('Pravidla projektu', 'Project rules')}</a></li><li><a href={source('docs/adr/0343-merge-train-replaces-strict-up-to-date-on-main.md')}>ADR-0343</a></li></ul></footer>
  </div>
}
