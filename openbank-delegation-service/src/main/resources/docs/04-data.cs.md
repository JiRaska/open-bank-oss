# Data

Tato stránka zatím popisuje jen životní cyklus outboxu; zbytek datového modelu ještě není sepsán.

## Retence outboxu (řádky SENT)

`delegation_outbox` je doručovací buffer, ne záznam. Řádky, které už dorazily do brokeru (`status = 'SENT'`), se mažou, jakmile je jejich `sent_at` starší než `openbank.outbox.retention.sent-days` (výchozí **7**), sdíleným jobem `OutboxSentRetentionJob` z libs-runtime (ADR-0329, ADR-0327 D8). Repozitář se zapojuje delegací `SentOutboxRetention` na `PanacheOutboxRetention`.

- Běží každou noc (`openbank.outbox.retention.cron`, výchozí `0 17 3 * * ?`) na každé replice; každé mazání je omezené (`batch-size` 5 000, nejvýš `max-batches` 200 za běh), takže dlouho nečištěná tabulka se vyprázdní během několika nocí.
- Řádků PENDING, FAILED, DISPATCHING a DEAD se nikdy nedotkne — DEAD řádky jsou DLQ na straně producenta.
- Replay události starší než okno jde z Kafka topicu nebo z audit-service, ne z této tabulky.
- Signály: `openbank_outbox_purged_total{service,status="SENT"}`, `openbank_outbox_purge_failed_total` a workflow liveness `outbox-sent-retention`.
- Vypnutí: `openbank.outbox.retention.enabled=false` (při startu zaloguje WARN). Nesnižujte `sent-days` pod potřebu kteréhokoli čtenáře SENT řádků.

## Čtení vlastnictví zdroje podle typu (ADR-0375 D5)

Grant je sám o sobě autorita, jakmile si ho produktová služba promítne, takže před vystavením
nabídky se tato služba zeptá služby, která zdroj **vlastní**, jestli ho poskytovatel grantu opravdu
vlastní. Odpověď je fail-closed v obou chybových směrech: `NOT_OWNED` odmítá a `UNVERIFIABLE` taky —
dohledání, které se nepovedlo provést, není povolení.

Odpověď 404 od vlastnící služby je jasná odpověď, ne nepovedené dohledání: neznámý zdroj je
`NOT_OWNED` a neznámý klient v party-service je `DENIED`. Každý jiný chybový stav, timeout nebo
odmítnuté spojení je `UNVERIFIABLE`. Rozhoduje HTTP stav: REST klient vyhazuje pro všechny chybové
stavy stejný typ výjimky, nikdy `NotFoundException` (#19315).

Totéž platí pro další dvě dohledání (#19337). Klient, kterého pid-service nezná, není způsobilý, takže
nabídka pro něj skončí odmítnutím 422. Na SCA challenge, kterou sca-service nezná, se služba zeptá jen
jednou a circuit breaker to nepočítá jako chybu.

| typ zdroje | kdo odpovídá | stav |
|---|---|---|
| `ACCOUNT`, `SAVINGS_GOAL` | account-service (spořicí cíl je klíčovaný vlastnícím účtem, ADR-0153) | vyřešeno |
| `CARD` | card-issuance-service | vyřešeno |
| `DOCUMENT` | document-service `GET /api/v1/documents/{id}/owner`, akce `document.verifyOwnership` | vyřešeno (ADR-0375 D5) |
| `PAYMENT`, `STATEMENT` | nikdo — viz níže | vždy `UNVERIFIABLE`, takže každá taková nabídka je odmítnuta |

Čtení dokumentu používá POJMENOVANÉHO OIDC klienta `m2m`, takže se autentizuje jako
`service-account-openbank-delegation` (jen ROLE_API), ne jako sdílená identita `openbank-services`,
kterou document-service pro tuto akci odmítá. `M2mOidcClientIdentityWiringTest` výběr klienta pojišťuje.

`PAYMENT` a `STATEMENT` jsou odmítané na základě měření, ne proto, že by práce nebyla dokončená.
statement-service je adresovaná `accountId` a nemá objekt výpisu s vlastním id, takže id zdroje typu
`STATEMENT` neodkazuje na nic, co by vlastnící služba uměla dohledat. Id platby se neresolvuje v
žádné jedné službě: platby vlastní šest railů a nic nemapuje id na rail. Ani jeden typ nemá koho se
zeptat, takže oba zůstávají odmítané, dokud ty páry neodejdou z matice capabilities.

### Opravy katalogu presetů jsou dopředné migrace (ADR-0375 D7)

Katalog rolí se seeduje migrací a preset může být špatně způsobem, kterého si nikdo nevšimne,
dokud je špatně i vynucování kolem něj. „Účetní" a „Pokladník" udělují `ACCOUNT_READ_BALANCES` bez
`ACCOUNT_VIEW_DETAILS`; to bylo neviditelné tak dlouho, dokud se čtení detailu účtu na edge ptalo
na capability pro zůstatky. V33 oběma presetům chybějící capability doplňuje.

Sahá to jen na KATALOG. Už vystavené granty jsou neměnné snímky — grant nese to, s čím poskytovatel
v té chvíli souhlasil, a jeho dodatečné rozšíření by znamenalo, že tahle služba edituje někomu
mandát. Stávající držitel těch dvou rolí si nechává zůstatky i transakce a o detail účtu přijde,
dokud mu poskytovatel nesdílí znovu z opraveného presetu.

## Rezervace limitu vypořádané výsledkem platby (dodatek ADR-0249 D3, #16000)

Rezervace limitu tuzemské platby se vypořádá podle toho, jak platba skutečně skončila, ne podle
toho, že ji platební kanál přijal. `DomesticPaymentOutcomeConsumer` čte
`openbank.domestic.payment.events` (skupina `delegation-service-domestic-payment-outcomes`) a
rozhoduje podle hlavičky `ce-type`:

| Událost | Rezervace |
|---|---|
| `domestic.payment.status-changed`, `newStatus` SETTLED | RESERVED → CONFIRMED |
| … REJECTED, CANCELLED; `domestic.delegated-spend.finalized-absent` | RESERVED → RELEASED |
| … RETURNED | RESERVED nebo CONFIRMED → RELEASED (jediná cesta ze stavu CONFIRMED) |
| bez `reservationId`, nekoncový stav, `created`, `held` | beze změny (`ignored`) |
| jiný nebo chybějící `ce-type`, nečitelné tělo | beze změny (`unrecognised`, s alertem) |

Opakovaně doručený výsledek nic nezmění; protichůdný se potvrdí a započítá jako `conflict`. Každý
záznam se počítá v `openbank_delegation_payment_outcome_events_total{outcome}`. Do
`openbank.dlq.delegation.domestic-payment-events-in` jde jen záznam, jehož zápis selhal.

Konzument je vypnutý, dokud není `OPENBANK_DELEGATION_PAYMENT_OUTCOME_CONSUMER_ENABLED=true`;
vypnutý kanál vůbec neexistuje. Pořadí zapnutí: tento konzument, potom vazba rezervace v platebním
kanálu, potom edge přestane potvrzovat na odpověď 2xx.

## Oprávnění pro klienty MCP (ADR-0383 D3)

Grant rozlišuje zákazníka (výchozí typ u starších záznamů) a registrovaného asistenta. V seznamu
i detailu oprávnění označuje `granteeType` druh příjemce. U asistenta obsahuje
`granteeClientId` identifikátor registrovaného klienta OAuth. Pole `granteePartyId` u něj slouží
ke zpětné kompatibilitě a obsahuje UUID odvozené z identifikátoru klienta. Pro zobrazení asistenta
slouží registrovaný identifikátor. Otisk klíče a vazba na konkrétní spojení zůstávají uvnitř služby.

OpenBank aktivuje oprávnění pro účty a operace, které zákazník schválí v aplikaci. Přímý klient
je vázán na svůj klíč, hostovaný klient na schválené spojení. Mezi povolené operace patří čtení
údajů o účtu a příprava návrhu platby. Platbu zákazník schvaluje zvlášť v bankovní aplikaci.

Běžná nabídka a přijetí delegace slouží stranám banky. Publikování událostí o těchto delegacích
vynechává granty pro asistenty, aby na ně odběratelé nepřenesli oprávnění určená zákazníkům.

- **Vyhledání pro mcp-service:** `POST /api/v1/delegations/mcp-client/resolve` vrátí aktivní granty
  `MCP_CLIENT` pro trojici (poskytovatel, ID klienta, otisk klíče DPoP). Volat ho smí jen vlastní
  servisní účet mcp-service (OPA `delegation.mcp-client.resolve` + kontrola v kódu). Odpověď nese
  jen ID grantu, typ a ID zdroje, oprávnění a `validTo`; prázdný seznam znamená odmítnutí.

## Návrhy plateb z hostovaného MCP

Ověřená služba MCP může pro aktivní hostované připojení uložit návrh pouze tehdy, pokud oprávnění pro daný účet zahrnuje návrhy plateb. Opakované požadavky znovu ověřují platnost oprávnění. Zákazník návrh kontroluje a podepisuje v bankovní aplikaci.

U propojení ChatGPT a Claude provozovaných bankou lze při výběru účtů povolit návrhy plateb pouze tehdy, když OAuth žádost výslovně obsahuje oprávnění `mcp:payment:propose`. Pravidlo platí i pro žádosti vázané na klíč DPoP.

### Rozhodnutí o návrzích plateb

Od migrace V46 se původ zaznamená při prvním výběru účtů v aplikaci. Customer Edge ověří
původ podle ADR-0331. Návrh platby ho převezme z vybraného účtu svázaného se stejným
aktivním grantem a připojením. Opakování výběru zachová první klasifikaci. Hlavičky MCP
ji nemohou změnit. U starších a nesvázaných záznamů zůstane původ neznámý a jejich stavy
vykáže `openbank_mcp_customer_proposals_unclassified_total{stage}`. Ve stávající obálce událostí
se syntetický příznak nastaví pouze u ověřeného syntetického původu.

Po potvrzení transakce služba aktualizuje `openbank_mcp_customer_proposals_total` pro vznik
návrhu, nalezenou duplicitu, odmítnutí kvůli limitu, schválení, zamítnutí zákazníkem nebo
expiraci. Opakování stejného požadavku vrací uložený výsledek. Automatické ukončení souhlasu
se do zákaznických zamítnutí nezapočítá. Čas do rozhodnutí měří
`openbank_mcp_customer_proposal_decision_seconds`. Dokladem o průběhu zůstává řádek návrhu
a jeho transakční outbox i při pádu procesu mezi potvrzením transakce a zápisem metriky.

## Pevná platnost souhlasu pro čtení zůstatku

Po zapnutí nezávislého souhlasu může zákazník v aplikaci udělit přístup ke čtení
zůstatků vybraných účtů na 90 dní. Banka při každém novém souhlasu ověřuje vlastnictví
účtů a podpis v aplikaci.

### Souhlas s návrhy plateb

U kombinovaného souhlasu zákazník povolí čtení zůstatků u všech vybraných účtů
a návrhy plateb alespoň u jednoho. Přístup k údajům o účtu a možnost navrhnout
platbu vybírá pro každý účet zvlášť. Každá platba vyžaduje samostatný podpis v aplikaci.

### Obnova obou typů souhlasu

Delegation předá v objektu `grantLifetime` čas aktivace a pevný konec souhlasu za 90 dní.
Nově vydaná připojení vyprší také po 30 dnech bez úspěšné obnovy. Obnova zachovává
původní konec platnosti i po odhlášení z mobilní aplikace. Dříve vydaným souhlasům
pro samotné čtení zůstávají původní platnost a oprávnění. Po odvolání už připojení
nelze obnovit. Zapnutí vyžaduje připravený bankovní adaptér, vydavatele i mobilní aplikaci.

## Aktivní souhlasy pro klientské MCP

Delegation každou minutu počítá platné granty typu `MCP_CLIENT` a klientské aplikace,
které je mají. Zahrnuje hostované klienty i připojení s DPoP. Když zákazník zpřístupní
jedné aplikaci dva účty, jde o dva granty pro jednoho klienta. Každý grant musí být
aktivní v době své platnosti a případné navázané připojení musí být stále platné.

Metrika `openbank_delegation_mcp_active_grants{client}` vrací počty podle schválených
krátkých identifikátorů v `openbank.delegation.mcp-metric-clients`. Ostatní identifikátory
seskupuje pod `unlisted`. Metrika `openbank_delegation_mcp_connected_clients` počítá
různé klientské aplikace v celé množině. Po úspěšném měření může Admin UI zobrazit
nulu. Pokud měření `mcp-grant-projection` chybí nebo je zastaralé, obě hodnoty jsou
nedostupné.

## Hašovaně provázaný audit rozhodnutí o návrzích

Každá změna stavu návrhu platby zapíše ve stejné transakci jako změnu a událost životního cyklu
také hašovaně provázaný auditní záznam (ADR-0323, ADR-0401 D5). Všechny cesty vedou přes jednu
funkci repozitáře, takže ji žádná nemůže vynechat.

- **Vytvoření** se připisuje MCP klientovi (`AI_AGENT`).
- **Schválení a zamítnutí** se připisují zákazníkovi (`HUMAN`).
- **Vypršení, zamítnutí kvůli oprávnění a zaznamenaný výsledek provedení** se připisují
  `delegation-service` (`SYSTEM`). Zamítnutí kvůli oprávnění je
  `payment-proposal.system_rejected`, nikdy zákazníkovo `payment-proposal.rejected`.

Pokud se auditní řádek nezapíše, celá transakce selže. Rozhodnutí, které se vrátí zpět,
nezanechá žádný záznam, a potvrzené rozhodnutí má záznam vždy.

- **Řetězec.** Producent `delegation-service` vede jeden řetězec. Jeho hlava je v
  `delegation_audit_chain_head` a přežije mazání odeslaných řádků.
- **Doručení.** Každý článek je běžný řádek stávajícího `delegation_outbox`, zapsaný ve stejné
  transakci. Dispečer životního cyklu ho podle typu události směruje do
  `openbank.delegation.audit-chain` a posílá kanonický JSON beze změny. audit-service ho uloží a
  deduplikuje podle ID události. Na pořadí doručení se nespoléhá: `AuditChain.verify` přijímá
  články seřazené podle `seq` (řadí volající) a prázdnou sadu nikdy neuzná za neporušenou, a článek, který po omezeném počtu pokusů skončí jako DEAD, zůstane v outboxu a projeví se
  jako chybějící `seq`. Takovou díru počítá `openbank_delegation_audit_chain_dead_links`,
  hlásí ji kritický alert (`DelegationAuditChainLinkDead`) a opraví se podle runbooku.
- **Obsah.** Každý záznam obsahuje ID návrhu, haš instrukce (`payloadSha256`), ID MCP klienta,
  ID oprávnění, revizi a stav. Nikdy neobsahuje příjemce, IBAN, částku ani zprávu, protože ty
  už váže haš.
- **Použití.** Pozici záznamu v řetězci (`producer`, `seq`, `hash`) podepisuje doklad o
  schválení podle ADR-0401.

## Podepsané doklady o schválení

Schválení zapíše ve stejné transakci také řádek `PENDING` do `delegation_approval_receipts`
(Flyway V62, ADR-0401 D3). Řádek nese výrok, který se podepíše:

- ID dokladu, ID návrhu a haš instrukce
- ID MCP klienta a ID oprávnění
- čas schválení
- pozici auditního záznamu schválení v řetězci (`audit_producer`, `audit_seq`, `audit_hash`)

Plánovaný podepisovatel podepíše každý doklad až po potvrzení schválení a převede ho do stavu
`SIGNED`. Tabulka dokladů je sama sobě pracovní frontou: řádky se zapůjčují přes
`FOR UPDATE SKIP LOCKED` a každý řádek má vlastní prodlevu, takže není potřeba žádná outbox tabulka
ani přepnutí dispečera.

- **Formát.** Podpis je ES256 nad `openbank.mcp.proposal.receipt.v1`, bajtem `0x00` a tvarem
  těla podle RFC 8785 JCS. Ukládá se jako JOSE `r || s`. Řádek uchovává přesně podepsané tělo a
  podepisovatel vydá událost `PaymentProposalReceiptSigned`. Před uložením podepisovatel nový
  podpis ověří zveřejněným klíčem. Podepsat lze jen doklad návrhu, který byl schválen. `signed_at`
  pochází z hodin databáze a je provozní údaj, ne důkaz: není součástí podepsaného těla.
- **Selhání.** Selhání podpisu nikdy neovlivní schválení. Zpoždění ukazují
  `openbank_delegation_receipt_oldest_pending_age_seconds` a
  `openbank_delegation_receipt_stuck{reason}`.
- **Podepisovatel.** Volí ho `openbank.delegation.receipt.signer`. `local` je jednorázový klíč
  jen pro vývoj a testy. `kms` je spravovaný klíč a vyžaduje jen `kms-key-id`: `kid` se odvozuje
  z veřejné části klíče a nastavit ho nelze. `none`, výchozí hodnota pro produkci, dokud klíč není
  nastaven, nepodepisuje nic, takže doklady zůstanou `PENDING` s důvodem `signer_unconfigured`.
  Schvalování tím nikdy není blokováno: schválení jen zapíše řádek dokladu.
- **Formát v2 (ADR-0403 D3 krok 2, V67).** `openbank.delegation.receipt.format` volí `v1`
  (výchozí) nebo `v2`. Doklad v2 přidá do podepsaného těla `mlDsaAlg: ML-DSA-87` a `mlDsaKid`
  a oba podpisy pokrývají `openbank.mcp.proposal.receipt.v2`, bajt `0x00` a tělo v JCS, nejvýše
  4096 bajtů. Polovina ML-DSA-87 se ukládá surově (base64url) do `ml_dsa_signature`, která je u
  dokladů v1 `NULL`. S `kms` vyžaduje v2 `ml-dsa-kms-key-id`, spravovaný klíč `ML_DSA_87`
  podepisující `ML_DSA_SHAKE_256` s typem zprávy `RAW`, nikdy `EXTERNAL_MU`. Před přepnutím
  nasměrujte `kms-key-id` na nový klíč ES256, který nikdy nepodepsal v1, a zveřejněte ho
  s `receiptVersion: 2` a `v2CutoverAt`. Obě poloviny se před uložením ověří verifikátorem v2;
  odpověď ML-DSA jiné délky než 4627 bajtů nechá řádek `PENDING` s důvodem `signature_malformed`.
  Klíče se porovnávají podle ARN z KMS, ne podle nastaveného řetězce. Nastavte `v1-kms-key-id` na
  klíč, který podepisoval v1: s `v2` pak start selže, pokud `kms-key-id` vede na tentýž klíč; bez
  něj start zaloguje varování. Postup přepnutí: vytvořit klíče, nastavit `v1-kms-key-id`,
  nasměrovat `kms-key-id` na nový klíč ES256 v2, zveřejnit ho s `receiptVersion: 2`
  a `v2CutoverAt`, nastavit `notAfter` klíče v1 a teprve potom `format: v2`.
- **Přechod.** Doklady vznikají od nasazení V62. Návrh schválený před V62 doklad nemá a zpětně se
  mu nevytvoří, takže „každé schválení má doklad“ platí pro schválení po nasazení.

## Aktivita MCP připojení (V53, #16650)

`mcp_connection_activity` ukládá pro každé připojení pouze název registrovaného nástroje, oprávnění,
výsledek (`ALLOWED`, `DENIED`, `FAILED`, `PROPOSED`), čas a případně grant — žádné argumenty,
výsledky, čísla účtů, IP adresy ani otisky klíčů. Zapisuje ji pouze mcp-service
(`POST /api/v1/delegations/mcp-client/activity`), čte ji customer edge
(`GET …/customer/connections/{connectionId}/activity`, cizí i neznámé připojení = 404).
`mcp_connect_requests` má nově `client_name` (zachycen při aktivaci) a `last_used_at` (zapisován
nejvýše jednou za 5 minut). Retence 90 dní; událost `PARTY_ERASED` aktivitu klienta smaže (kanál
`party-events-in`, zapíná `OPENBANK_DELEGATION_PARTY_ERASURE_CONSUMER_ENABLED`).

## Mandáty k postoupení pohledávky a lhůta pro důkazy (V68–V69)

Návrh uchovává mandát banky, rezervace v pořadí podpisů a odkazy na ověřené doklady.
Migrace nevkládá mandát ani nezapíná zápis. Pokud čekání na zámek mandátu skončí při vypršení
lhůty nebo později, PostgreSQL odmítne vložení (SQLSTATE `23514`) i u včasného podpisu.
Zápis dokladu a posun počtu schválení se vrátí společně. Lhůta se kontroluje při přijetí
důkazu, nikoliv při potvrzení transakce. Před novým podpisovým procesem zachovejte předchozí
důkazy a ověřte stav podepsaného dokumentu. Chyba importu neruší podpis u zdroje.
