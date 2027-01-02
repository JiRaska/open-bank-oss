# 01 — Přehled

Zkušební verze odkupu pohledávek v sandboxu, nad syntetickými daty v CZK. Účtuje do hlavní knihy, ale neposílá peníze.

## Průběh

1. Pracovník založí rámec pro dodavatele. Limit odběratele navrhne jeden pracovník a schválí ho druhý.
2. Faktura se vloží a ověří. Schválit ji musí jiný člověk.
3. Financování připíše dodavateli zálohu, zaúčtuje poplatek a zbytek drží jako rezervu.
4. Platba odběratele se přiřadí k faktuře. Po úplném zaplacení dostane dodavatel rezervu.
5. Dobropis se hradí z rezervy. Regres vrací nezaplacenou fakturu dodavateli; ve výchozím stavu je vypnutý.

Služba posílá každý účetní zápis na `POST /api/v1/journals/factoring`. Hlavní kniha před zaúčtováním ověří volajícího a označení syntetických dat. Pohledávka se změní, až když existuje záznam v hlavní knize. Odmítnutý záznam pohledávku zablokuje, dokud operátor operaci nezopakuje.

## Čtení pro operátora

Pracovník s oprávněním `factoring:view` otevře pracovní plochu ve správě na `/factoring`. Služba vrací přehled portfolia, rámce, limity odběratelů, pohledávky, přijaté platby, stárnutí a ředění. U pohledávky jde přečíst události a účetní operace. Tato čtení neúčtují a neposílají peníze.

## Návrh a schválení limitu odběratele

Následující cesty začínají `/api/v1/factoring`. Limit platí pro odběratele napříč všemi dodavateli.
Do schválení platí dosavadní limit. Založení dodavatelského rámce je samostatný krok.

1. Operátor nebo administrátor pošle `POST /debtor-limits` s IČO v `debtorIco`, kladným limitem
   v CZK v `creditLimit` a hlavičkou `Idempotency-Key`. Odpověď 202 potvrzuje příjem návrhu.
   Uschovejte jeho `id`.
2. `GET /debtor-limit-reviews` vrátí nejvýše 100 nejstarších čekajících návrhů.
   Přes `GET /debtor-limit-reviews/{id}` zjistíte také výsledek rozhodnutí nebo vypršení platnosti.
   Ověřte IČO, původní limit a verzi, navrženou částku, aktuální čerpání a dobu platnosti.
   Původní limit `null` s verzí nula znamená, že odběratel dosud nemá schválený limit.
3. Pracovník úvěrového rizika nebo administrátor se přihlásí s vícefaktorovým ověřením.
   Na `POST /debtor-limit-reviews/{id}/decision` pošle vlastní klíč, pole `decision`
   s hodnotou `APPROVE` nebo `REJECT` a neprázdné zdůvodnění `reason` (1 až 500 znaků bez řídicích znaků).
   Oba pracovníci potřebují ověřený účet a jeden údaj `person_id`. Musí se lišit účet i člověk.

Návrh platí 24 hodin. Před schválením služba pod zámkem odběratele znovu ověří čas, verzi
schváleného limitu a čerpání. Zamítnutí ponechá limit v platnosti. Pokud odpověď nepřijde,
opakujte požadavek se stejnou identitou, tělem a klíčem. Při odpovědi 409 načtěte stav podle ID.
Po změně původního limitu nebo vypršení platnosti je nutný nový návrh i nové nezávislé rozhodnutí.
Pokud čerpání přesahuje návrh, nejdřív zkontrolujte otevřené pohledávky. Při odpovědi 403
ověřte údaje o pracovníkovi v tokenu, druhý faktor při rozhodování a pravidla faktoringu.
Změna klíče chybějící oprávnění nevyřeší.

## Ověření firmy při čtení pro pracovníky banky

`GET /api/v1/factoring/companies/{partyId}` přijímá UUID z adresáře. Konzole vyžaduje oprávnění
k detailu subjektu i ke čtení faktoringu. Služba při každém čtení ověří firmu u KYB.
Odběratele určí podle ověřeného českého IČO včetně úvodních nul. U dodavatele musí navíc
existovat platná nezávisle ověřená vazba na rámec pro tentýž případ a verzi. Název dodavatele
k přiřazení nestačí. Hodnota `null` u vztahu znamená neznámou expozici. Při odpovědi 503
zkontrolujte [postup ověření v KYB](../../../../../openbank-kyb-service/src/main/resources/docs/09-factoring-identity.cs.md)
a čtení zopakujte. Starší částku do odpovědi nepřebírejte.

Před přijímáním návrhů aplikujte V9 a poté V10 a odstavte původní přímý zápis. Při výpadku
mapování identity, pravidel schvalování nebo spojení s KYB pozastavte dotčené příkazy či skryjte
přehled firmy. Při návratu verze zachovejte číslování revizí, rozhodnutí i doklady o vazbách.

## Uchovat rozhodnutí banky o jednom postoupení

V12 ukládá jedno bankovní posouzení pro jeden uchovaný dokument, rámec, ceremonii a seřazený
seznam podepisujících. Navrhující osoba, její další účty a uvedení podepisující totéž posouzení
rozhodnout nesmějí. Pozdější čtení znovu ověří zastoupení a přesnou verzi dokladu. Změna vazby
na subjekt nebo stažení ukončí způsobilost. Registr zapisuje rozhodnutí jen pro delegaci.
Financování a podání klientem vyžadují samostatné kontroly.

Tato změna nemá obsluhu požadavku ani nasazené pravidlo postoupení. Před zapnutím zápisu ověřte
ověřené zdroje pracovníků a případů, aktuální zastoupení, čerstvost adresáře, databázová práva,
uchování a přístup k auditu. Databáze zapisuje každý návrh, rozhodnutí a stažení do
`factoring_events` v téže transakci. Identifikátory osob pracovníků a subjektů podepisujících
zatím nejsou propojené, takže pracovník, který je zároveň podepisujícím, se nerozpozná.
Aplikujte V10 před V12. Při návratu zastavte zápis a ponechte historii posouzení i stažení.
Chybějící řádek nikdy neberte jako oprávnění.

## Čtení pro zákazníka

Zákaznická brána předá ověřenou firmu v hlavičce `X-Customer-Party-Id` a člověka,
který za ni jedná, v `X-Factoring-Actor-Id`. Služba ověří identitu brány a z nezávislého
oprávnění ke čtení určí dodavatele a jeho rámec. Přístup zůstává uzavřený, dokud
banka tuto vazbu nedodá.

Banka ji dodá v `FACTORING_CUSTOMER_READ_GRANTS`. Každý člověk a firma mají jeden záznam ve tvaru
`actor:business:facility:kybCase`, záznamy se oddělují čárkou. Hodnotu uložte do Secretu, protože
identifikuje zákazníky. Brána potřebuje vlastní záznam `actor:business` ve `FACTORING_READ_GRANTS`.
Při každém čtení musí KYB dál potvrzovat stejnou firmu ve stejném případu, takže zaniklá, sloučená nebo
znovu přijatá firma přijde o přístup hned. Jediný chybný záznam uzavře všechna čtení a zapíše chybu do
logu. Přístup odeberete tak, že záznam odstraníte z obou Secretů a restartujete pody.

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

Faktury profinancované dříve, než měla rezerva vlastní účet, ji mají na kontrolním účtu vkladů.
Dobropis a regres se u nich odmítnou a automatické uvolnění rezervy se zastaví pro operátora,
dokud účetní neschválí přeúčtování. Inkasa pokračují.

## Co chybí

Platby, bankovní výpisy, vlastní kontrola sankcí a firem v rejstříku a čtení faktur pomocí AI. Koncový bod AI se vždy zdrží.
