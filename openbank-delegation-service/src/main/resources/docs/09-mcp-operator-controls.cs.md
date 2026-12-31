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
v jediné transakci. Pro dřívější klienty zůstává nový údaj volitelný.
Tato úprava nemění nastavení provozu ani oprávnění k hromadným zásahům
na úrovni klienta. Viz ADR-0224 D7 a ADR-0230 D2.

## Rozhodnutí pracovníka přes MCP (#20857)

Ve frontě pro pracovníky použijte ID návrhu změny životního cyklu. Zkontrolujte delegaci, druh změny, důvod, autora a verzi. Samostatnou volbu druhé osoby povolí služba až při zapnutí změn i podpory rozhodování nad ověřenými podklady. Nasazení vyžaduje samostatné povolení. Hlasování o akci klienta má vlastní pravidla a identifikátory.
