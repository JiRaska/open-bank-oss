<!-- SPDX-License-Identifier: Apache-2.0 -->
# Operátorské MCP v Admin UI / Staff workflows

## Česky

V **Systém → Agent → Operace pod mou identitou** načtěte operace dostupné pro
aktuální relaci. Při zápisu zkontrolujte cíl, důkazy a dopad, zadejte požadovanou
hodnotu a potvrďte. Chat může připravit návrh. Potvrzení probíhá osobně v Admin UI.
Schvalovatel pracuje ve své vlastní relaci. Další účet téhož člověka nestačí.

1. Pro blokaci nebo zrušení karty a zmrazení, uvolnění nebo uzavření účtu vyberte
   konkrétní formulář, ověřte stav a zadejte důvod. Výsledkem je ID návrhu.
   Druhá osoba použije `admin.form.card.pending` nebo zdroj account ve schvalovací
   frontě. Zkontroluje důvod i stav a potvrdí vlastní volbu. Změna verze vyžaduje
   nový návrh. Po nejasném výsledku ověřte stav u služby před opakováním.
2. Pro platbu ověřte částku a zvolte tuzemský nebo SEPA příkaz. SEPA vyžaduje
   shodu příjemce. Druhá osoba zadá celý příkaz z nezávislého podkladu.
   Služba porovná obsah s uloženým otiskem. I po schválení příkaz čeká na
   podpis transakce. Převod peněz tímto krokem neproběhne.
3. Otevřete **Schvalování**. U čekající položky zvolte **Ověřit možnost
   nezávislé kontroly**. Panel načte aktuální oprávnění a znovu dohledá návrh
   pomocí `admin.approvals.nativeReview`. ID zůstává uzamčené. Rozhodnutí vyberte
   sami. Pokud kontrola není dostupná, ověřte stav ve zdrojové službě.
   Nedostupný zdroj není prázdná fronta.
   - Treasury může schválením ihned zaúčtovat obchod.
   - U delegací (`admin.approvals.delegationDecision`) zkontrolujte delegaci,
     revizi, operaci a důvod. Doplňte vlastní zdůvodnění a přepište ID návrhu.
     Schválení přímo pozastaví, obnoví nebo odvolá delegaci. Zamítnutí ji ponechá
     beze změny. Návrhy bez ověřeného zadavatele nebo revize lze pouze číst.
     Rozhodnutí vyžaduje jinou osobu a živé potvrzení služby pro nezávislé
     schvalování (`mutationsEnabled` i `reviewedDecision`).
4. U níže uvedených 13 zdrojů kontrolor hlasuje pouze o konkrétním pozastaveném
   příkazu. Po schválení jej znovu předkládá původní zadavatel se stejnými
   parametry a odkazem na schválení ve zdrojové službě. Nadále platí její
   oprávnění, limity, podpisy a kontrola aktuálního stavu. Zkrácené nebo
   skryté podklady se tímto postupem schválit nedají.

Při zmrazení přímo v **Účty → Detail účtu** odpověď HTTP 202 zobrazí ID
návrhu a uzamkne důvod. Vložení návrhu ještě nezmrazí účet. Ponechte stránku
otevřenou. Po ověření souhlasu jiné osoby použijte **Po schválení znovu odeslat
stejnou žádost**. Příkaz odešle původní zadavatel se stejným obsahem a ID
z odpovědi služby. Pokud obdržíte nové ID, čeká na vlastní kontrolu. Po ztrátě
spojení nejprve ověřte stav účtu a návrhu. Zavřením formuláře se návrh ve službě
neruší. Změna operátora, účtu nebo obnovení stránky zahodí místní podklady.

## English

Open **System → Agent → Operations under my identity** and refresh the available
tools. Inspect the target, service evidence and impact, retype the requested
value and confirm in your own console. A chat may prepare a ticket. The console
holds the human review and the owning service authorizes the operation.
A separate account for the same person cannot provide independent review.

- Use the block/cancel card or freeze/unfreeze/close account form to propose
  one change with a reason. Give the proposal reference to an independent
  checker via the protected inbox. Open the card pending list or the account
  queue. Inspect the current revision, then choose a disposition. A stale
  target needs a new review. Reconcile an unknown outcome before retrying.
- After checking the amount, open the matching domestic or SEPA order. SEPA
  requires payee verification. The checker independently enters the exact
  original order and the approval ID. A matching positive vote still requires
  a separate transaction signature. The proposal and vote transfer no funds.
- Open **Approvals** and select **Check eligibility for independent review**
  on a pending item. The panel loads current permissions and checks the proposal
  again with `admin.approvals.nativeReview`. The ID is locked. Choose the vote
  yourself. If review is unavailable, check the owning service. A missing
  source has unknown queue depth.
  - Treasury approval may immediately book a deal.
  - For delegations (`admin.approvals.delegationDecision`), verify the grant,
    revision, operation and proposal reason. Add your rationale and retype the
    approval ID. Approval immediately suspends, reinstates or revokes the grant.
    Rejection leaves it unchanged. Cases lacking a verified maker or revision
    stay read-only. The checker must be a different person. The service must
    report both `mutationsEnabled` and `reviewedDecision` at review and commit.
- For the following 13 sources a positive vote permits the maker to retry
  under native policy. The maker supplies the same request and approval ID.
  A checker can also reject. Incomplete or ambiguous evidence stops review.
  The source service enforces four eyes and binds a pending request to its
  maker and exact command. An MCP request cannot toggle enforcement. Review
  the full evidence and keep the original reference for reconciliation.
  ADR-0224 D7 describes channel restrictions.

For **Accounts → Account detail → Freeze account**, HTTP 202 displays the
proposal ID and locks the reason. The freeze is pending. Keep the page open.
After verifying another person's approval, select **Resubmit the same request
after approval**. The maker sends the same body with the service-issued ID.
A new reference requires its own independent review. After a lost response,
reconcile the account and proposal first. Closing the form leaves the proposal
on the service. Switching operators or accounts or refreshing clears the local
request.

### Ruční opakování / Manual resubmission

Přístup vyžaduje roli operátora nebo administrátora, platnou relaci MCP,
čerstvé silné ověření a oprávnění k původní akci. Schvalovatel musí být jiná
ověřená osoba. Změna účtu téže osoby podmínku nesplní. Pokud vám chybí
původní podklady, ověřte je u vlastníka služby. Částky ani klíče neodhadujte.

Use an operator or administrator session with a live MCP grant, fresh step-up
and the native permission for that command. The reviewer must be a different
verified person, including across logins. Obtain missing inputs from the
original record. Never guess an amount or key.

V **Systém → Agent** zvolte **Znovu předložit po schválení**. Pro každou akci
z tabulky existuje nástroj `admin.form.retry.<akce>`, například
`admin.form.retry.transaction.reverse`. Původní zadavatel zadá `approvalId`
a přesný obsah žádosti z původního podkladu. Zkontroluje údaje, ručně přepíše
ID schválení a potvrdí jedno odeslání. MCP připraví pouze návrh k potvrzení.
Při 403 ověřte oprávnění a silné přihlášení. Při 409 zkontrolujte původní
žádost a výsledek ve službě. Při 202 nebo ztrátě spojení ověřte stav před
dalším krokem. Obsah příkazu nevkládejte do běžného chatu.

In **System → Agent**, choose **Resubmit after approval**. Each action in the
table has a tool named `admin.form.retry.<action>`. Use the original approval ID
and exact inputs from the approved submission. The original maker reviews
the fields, retypes the ID and confirms once in the console. MCP prepares
the review. A 403 requires checking permissions and strong authentication.
For 409, verify approval status and original inputs. Reconcile 202 and lost
responses at the source before acting again. Keep command data out of chat.

| Akce / Action | Původní klíče / Original keys |
|---|---|
| `transaction.reverse` | `originalIdempotencyKey` → body `idempotencyKey` |
| `fx.convert` | `originalIdempotencyKey` → header `Idempotency-Key` |
| `swift.send` | `idempotencyKey`, optional original `orderingPartyId` |
| `consent.grant` | `originalRequestId` → `X-Request-ID`, `tppTransactionId` → body. Preserve each omission independently. Set `originalRedirectUri` to the original HTTPS callback if present. |

| Zdroj / Source | Akce / Action | Nástroj / Tool |
|---|---|---|
| lending | `lending.disburse`, `lending.collateralRegister` | `admin.approvals.lendingDisposition` |
| transaction | `transaction.reverse` | `admin.approvals.transactionDisposition` |
| domestic-payment | `domestic-payment.transitionStatus` | `admin.approvals.domesticPaymentDisposition` |
| clearing | `clearingBatch.settle` | `admin.approvals.clearingDisposition` |
| fx | `fx.convert` | `admin.approvals.fxDisposition` |
| ledger | `ledger.reverse` | `admin.approvals.ledgerDisposition` |
| swift | `swift.send` | `admin.approvals.swiftDisposition` |
| sepa-payment | `sepaPayment.transitionStatus` | `admin.approvals.sepaPaymentDisposition` |
| sepa-instant | `sctInstPayment.recall` | `admin.approvals.sepaInstantDisposition` |
| account | `account.freeze` | `admin.approvals.accountDisposition` |
| consent | `consent.grant`, `consent.revoke` | `admin.approvals.consentDisposition` |
| balance | `balance.credit`, `balance.debit` | `admin.approvals.balanceDisposition` |
| billing | `billing.post`, `billing.reverse` | `admin.approvals.billingDisposition` |


### Kdy lze zkontrolovat storno a odvolání platby

Před zahájením musí správce identit ověřit, že přístupové tokeny obou pracovníků
vydávají pro danou službu spravované jednoznačné údaje `person_id` a `tenant`.
Přiřazení k instituci smí spravovat pouze její správce. Zkontrolujte také token
po delegování, pokud ji daná cesta používá. Klient oba údaje přebírá z ověřené
relace. Nepřidávejte identifikátor instituce do formuláře ani do hlaviček.

- U `transaction.reverse` provádí nezávislé rozhodnutí operátor téže instituce
  jako zadavatel návrhu. Podpora fronty ověřuje instituci uloženou u návrhu.
  Schvalovatel musí být jiná fyzická osoba i při použití dalšího účtu.
- U `sctInstPayment.recall` rozhoduje o příslušnosti instituce záznam původní platby.
  Pro pozitivní zkoušku použijte novou syntetickou platbu zadanou ověřeným
  pracovníkem a počkejte na její vypořádání. U historické platby bez doložené
  vazby má služba odvolání zamítnout.

Chybějící vazbu řešte u správce zdroje údajů. Při změně instituce po podání
se zastavte a ověřte stav návrhu. Při vrácení chyby 403 nevytvářejte nový hlas.
Pro návrh, rozhodnutí i opakování dál platí kontrola oprávnění, silné ověření
a přesná shoda původního příkazu s nezávisle schváleným návrhem.


## Ověření nasazení / Release verification

U 13 zdrojů v tabulce vyžaduje všech 17 příkazů pracovníka nezávislé schválení.
Před povolením příkazů ověřte připojení ke společnému úložišti dané služby,
vynucení přístupové politiky a dostupnost nezávislého schvalovatele. V testovacím
prostředí ověřte odpověď 202 bez změny cíle, zamítnutí druhého účtu stejné osoby,
zamítnutí změněných údajů a právě jedno provedení po návratu zadavatele.
Do logů ani do chatu nekopírujte obsah kontrolovaného příkazu.

Deploy the review APIs and operator console before rolling out the shared
interceptor. The 13 workloads pin `AUTHZ_FOUR_EYES_NATIVE=true` and
`AUTHZ_ENFORCE=true`. Each uses its own Redis approval store. Check readiness
with distinct authorized staff in a non-production environment. Confirm a
pending response, an independent vote and one explicit maker retry. Check
the resulting domain state before repeating an ambiguous write. Monitor
denials, pending age and expired requests. If evidence becomes unavailable,
pause affected commands and reconcile queued work with the owning service.

Apply delegation migration V70 before enabling reviewed writes. Confirm both
capabilities in the staff session. A pending proposal without verified maker
evidence needs a fresh proposal. To suspend new lifecycle writes, set
`OPENBANK_DELEGATION_LIFECYCLE_APPROVALS_MUTATIONS_ENABLED=false` and reconcile
the receipts before resuming.
