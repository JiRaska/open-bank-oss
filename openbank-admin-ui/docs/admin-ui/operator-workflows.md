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
3. Ve společné frontě vyberte zdroj a zkontrolujte ID přes
   `admin.approvals.nativeReview`. Dostupný odkaz předvyplní identifikátory.
   Ověřte podklady a vyberte schválit nebo zamítnout. Treasury může schválením
   ihned zaúčtovat obchod. U delegací musí služba výslovně povolit rozhodování.
   Nedostupný zdroj není prázdná fronta.
4. U níže uvedených 13 zdrojů kontrolor hlasuje pouze o konkrétním pozastaveném
   příkazu. Po schválení jej znovu předkládá původní zadavatel se stejnými
   parametry a odkazem na schválení ve zdrojové službě. Nadále platí její
   oprávnění, limity, podpisy a kontrola aktuálního stavu. Zkrácené nebo
   skryté podklady se tímto postupem schválit nedají.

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
- Inspect one inbox item with `admin.approvals.nativeReview`. A visible
  action can carry references to a fresh review. Choose the vote yourself.
  Treasury approval may immediately book a deal. Delegation decisions require
  the reviewed lifecycle capability. A missing source has unknown queue depth.
- For the following 13 sources a positive vote permits the maker to retry
  under native policy. The maker supplies the same request and approval ID.
  A checker can also reject. Incomplete or ambiguous evidence stops review.
  A service must already be creating bound pending items under its own
  four-eyes policy. See #15748 for phased rollout and ADR-0224 D7 for
  channel restrictions. No rollout switch is part of an MCP request.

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
