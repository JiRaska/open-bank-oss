# Pohyby opravných položek (F 12.01, F 12.02)

F12.01 ukazuje, jak se od 1. ledna do data výkazu změnily opravné položky k úvěrům podle stupňů IFRS 9. F12.02 ukazuje jistinu úvěrů, které skončily období v jiném stupni. Obě šablony jsou kumulativní za kalendářní rok, stejně jako F02.00.

## Proč se nevykazuje F 12.00

EBA má dvě sady šablon F 12. F 12.00 je pro instituce, které účtují podle národních standardů. F 12.01 a F 12.02 jsou pro instituce, které používají IFRS 9. Platforma tvoří opravné položky k úvěrům podle IFRS 9, proto se F 12.00 nepoužije a služba ji odmítne jako neznámou šablonu.

## Zdroj a sloupce

Údaje pocházejí z `GET /api/v1/lending/reporting/allowance-movements`. Čtení zapíná `OPENBANK_FINREP_LENDING_ENABLED`. Vyplňují se jen řádky „Úvěry a pohledávky“: r0080 (stupeň 1), r0250 (stupeň 2) a r0430 (stupeň 3) ve F12.01 a r0070 ve F12.02.

Šablona vykazuje opravnou položku jako zápornou částku. Každá buňka F12.01 je proto částka z lendingu s opačným znaménkem.

| Sloupec | Obsah |
|---|---|
| c0010, c0100 | Počáteční a konečný stav |
| c0020 | První opravná položka úvěrů poskytnutých v období |
| c0030 | Rozpuštění při splacení, vypořádání, zrušení nebo stornu |
| c0040 | Změna úvěrového rizika včetně přesunů mezi stupni |
| c0080 | Rozpuštění při odpisu |
| c0090 | První opravná položka starších úvěrů, které ji na začátku období neměly zaznamenanou |

Částky ve F12.02 jsou kladné. Každý úvěr se počítá jednou, podle prvního a posledního stupně v období. Úvěry bez ocenění k datu výkazu v údajích nejsou. Pokud k tomuto datu neproběhl cyklus tvorby opravných položek, neuvádí se žádná částka, protože prázdná odpověď pak znamená neznámý údaj, ne nulu.

## Porovnání s hlavní knihou

F12.01 porovnává v každé měně dvě částky s účty opravných položek 1400 (CZK), 1401 (EUR), 1402 (USD) a 1403 (GBP):

- **Konečný stav** se zůstatkem účtu ke konci měsíce: `ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER`. Hlavní kniha uvádí zůstatky jen ke konci měsíce. K jinému datu se toto porovnání vynechá a uvádí to mezera `ALLOWANCE_CLOSING_NOT_COMPARED_WITHIN_MONTH`.
- **Čistý pohyb** s pohyby účtu od 1. ledna do data výkazu: `ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER`.

Rozdíl je datová mezera s oběma částkami. V buňkách zůstávají údaje z lendingu. Zmrazené podklady vyžadují doloženou uzávěrku každého měsíce od ledna, otevřený měsíc proto vrátí 409.

Rozdíl nemusí být chyba. Lending a hlavní kniha mohou stejnou událost datovat různě:

- Zpětně doplněné zápisy mají v hlavní knize datum přechodu.
- Rozpuštění provedené těsně po půlnoci před verzí API lendingu 1.55.0 bylo zaúčtováno o den dříve než ocenění, které ruší.
- Storno doplněných zápisů dokončené druhým požadavkem se v lendingu počítá od data prvního požadavku.

Jako rozdíl se ukáže i zápis, který ještě nebyl doručen. Chyba, která přesune opravnou položku mezi stupni v jedné měně, se neukáže, protože hlavní kniha stupně nevede.

## Datové mezery

Obě šablony mají datové mezery vždy, kontrola před balením je proto zablokuje.

- **Vždy ve F12.01:** vliv změny podmínek (c0050), změna metody odhadu (c0070), výnosy z odepsaných pohledávek a přímé odpisy (c0110, c0120, c0125), sektory, skupinové nebo individuální posouzení a stupně, které hlavní kniha nemůže potvrdit. První dva vlivy jsou součástí c0040 a mezera uvádí počet dotčených úvěrů.
- **Vždy ve F12.02:** časově rozlišený úrok, sektory a chybějící porovnání s hlavní knihou, která stupně nevede.
- **Vždy v obou:** úvěry znehodnocené už při poskytnutí, dluhové cenné papíry a přísliby. F_12.01.b ani součty se neuvádějí.
- **Když to data ukážou:** neúplný cyklus tvorby opravných položek, úvěry bez ocenění, ukončené úvěry bez rozpuštění, demonstrační rizikový model, úvěry v cizí měně a částky ve sloupci c0090.

Chybějící nebo rozporná odpověď lendingu se nikdy nezmění v nulu. Požadavek selže, jak popisuje část „Failed reads“ v README.
