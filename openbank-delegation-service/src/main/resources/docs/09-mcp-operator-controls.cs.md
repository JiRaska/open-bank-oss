<!-- SPDX-License-Identifier: Apache-2.0 -->
# Operátorské MCP a správa delegací

### Podmínky rozhodnutí o změně delegace

Čtení `GET /api/v1/delegations/approvals/capabilities` vrátí přihlášenému
pracovníkovi údaje o dostupnosti změn a podpoře ověřeného rozhodnutí.
Krok lze nabídnout jen při obou aktivních příznacích a příslušném oprávnění.
Při výpadku, chybějícím či vypnutém příznaku zůstávají seznam a detail
dostupné podle vlastních oprávnění. Stránka detailu v administraci slouží
pouze ke čtení.

Identitu schvalovatele služba vždy získává z přihlášení. Klient při hlasování
předá identifikátor schvalovaného návrhu, přečtené jméno navrhovatele
a jeho zaznamenanou revizi delegace. Služba při zamknutém návrhu ověřuje
obě hodnoty před schválením, zamítnutím i opakováním stejného rozhodnutí.
Žádný hlas nesmí odevzdat sám navrhovatel. Provedení vyžaduje aktuální
revizi delegace, platný přechod a společný zápis změny, výsledku i události
v jediné transakci. Chybějící ověřené podklady vedou při obou rozhodnutích i při opakování ke konfliktu (409).
Hlasování neopravňuje k hromadným zásahům na úrovni klienta. Viz ADR-0224 D7 a ADR-0230 D2.

## Rozhodnutí pracovníka přes MCP (#20857)

Ve frontě pro pracovníky použijte ID návrhu změny životního cyklu. Zkontrolujte delegaci, druh změny, důvod, autora a verzi. Samostatnou volbu druhé osoby povolí služba až při zapnutí změn i podpory rozhodování nad ověřenými podklady. Zápisy jsou ve výchozím nastavení povolené. Před návratem ke starší verzi nastavte `OPENBANK_DELEGATION_LIFECYCLE_APPROVALS_MUTATIONS_ENABLED=false` a restartujte službu. Čtení zůstane dostupné. Oba pracovníci potřebují vlastní interaktivní relaci, příslušné oprávnění, MFA a ověřené `person_id`. Dva účty stejné osoby nestačí ani k zamítnutí. Migrace V70 ukládá vazby na osoby interně. Starý návrh bez `makerVerified: true` zůstává pouze ke čtení. Po nové kontrole delegace vytvořte návrh s novým ID požadavku. Hlasování o akci klienta má vlastní pravidla a identifikátory.
