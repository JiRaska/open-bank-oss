# 01 — Přehled

Zkušební verze odkupu pohledávek v sandboxu, nad syntetickými daty v CZK. Účtuje do hlavní knihy, ale neposílá peníze.

## Průběh

1. Pracovník založí rámec pro dodavatele a limit pro každého odběratele.
2. Faktura se vloží a ověří. Schválit ji musí jiný člověk.
3. Financování připíše dodavateli zálohu, zaúčtuje poplatek a zbytek drží jako rezervu.
4. Platba odběratele se přiřadí k faktuře. Po úplném zaplacení dostane dodavatel rezervu.
5. Dobropis se hradí z rezervy. Regres vrací nezaplacenou fakturu dodavateli; ve výchozím stavu je vypnutý.

Služba posílá každý účetní zápis na `POST /api/v1/journals/factoring`. Hlavní kniha před zaúčtováním ověří volajícího a označení syntetických dat. Pohledávka se změní, až když existuje záznam v hlavní knize. Odmítnutý záznam pohledávku zablokuje, dokud operátor operaci nezopakuje.

## Čtení pro operátora

Pracovník s oprávněním `factoring:view` otevře pracovní plochu ve správě na `/factoring`. Služba vrací přehled portfolia, rámce, limity odběratelů, pohledávky, přijaté platby, stárnutí a ředění. U pohledávky jde přečíst události a účetní operace. Tato čtení neúčtují a neposílají peníze.

## Čtení pro zákazníka

Zákaznická brána předá ověřenou firmu v hlavičce `X-Customer-Party-Id` a člověka,
který za ni jedná, v `X-Factoring-Actor-Id`. Služba ověří identitu brány a z nezávislého
oprávnění ke čtení určí dodavatele a jeho rámec. Přístup zůstává uzavřený, dokud
banka tuto vazbu nedodá a nepovolí čtení v pravidlech pro bránu.

`GET /api/v1/factoring/customer/receivables` před řazením a stránkováním ověří,
že faktura i její rámec patří danému dodavateli.
`GET /api/v1/factoring/customer/receivables/{id}/estimate` ověří stejnou vazbu
a použije aktuální podmínky rámce a jeho nevyčerpanou část. Orientační výpočet
je dostupný pro podané, ověřené nebo schválené faktury, které čekají na financování.
Výpočet nečerpá společný limit odběratele. Dodavatel dostane rezervu až po úplném
zaplacení faktury odběratelem.

## Podmínky účtování rezervy

Zadržená část kupní ceny je závazkem vůči dodavateli. Před zapnutím účtování ověřte, že má
samostatný schválený závazkový účet v CZK. Při sestavení zápisu služba kontroluje čtyři
různé nenulové identifikátory účtů hlavní knihy. Účetní klasifikaci tato kontrola nedokládá.
Při chybě už může být operace ve frontě. Zastavte odesílání a před opakováním s původními
klíči prověřte čekající i neúspěšné operace.

## Co chybí

Platby, bankovní výpisy, kontrola sankcí a firem a čtení faktur pomocí AI. Koncový bod AI se vždy zdrží.
