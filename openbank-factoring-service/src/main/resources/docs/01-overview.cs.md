# 01 — Přehled

Zkušební verze odkupu pohledávek v sandboxu, nad syntetickými daty v CZK. Účtuje do hlavní knihy, ale neposílá peníze.

## Průběh

1. Pracovník založí rámec pro dodavatele a limit pro každého odběratele.
2. Faktura se vloží a ověří. Schválit ji musí jiný člověk.
3. Financování připíše dodavateli zálohu, zaúčtuje poplatek a zbytek drží jako rezervu.
4. Platba odběratele se přiřadí k faktuře. Po úplném zaplacení dostane dodavatel rezervu.
5. Dobropis se hradí z rezervy. Regres vrací nezaplacenou fakturu dodavateli; ve výchozím stavu je vypnutý.

Pohledávka se změní, až když existuje záznam v hlavní knize. Odmítnutý záznam pohledávku zablokuje, dokud operátor operaci nezopakuje.

## Co chybí

Platby, bankovní výpisy, kontrola sankcí a firem, obrazovka pro správu a čtení faktur pomocí AI. Koncový bod AI se vždy zdrží.
