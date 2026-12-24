# Reading inbound payment messages

The `pacs.002`, `pacs.004`, `pacs.008` and `pacs.009` readers in `openbank-libs-iso20022` each return
one transaction. They refuse a message, with their own parse exception, when:

- it has no transaction element in the message namespace,
- it has more than one element with the transaction element's name anywhere in the document, including in another
  namespace or inside an extension element,
- its group header declares a transaction count (`NbOfTxs`) other than 1 (`pacs.002` has no such field),
- an amount is not a positive plain decimal of at most 18 digits, 5 of them fraction.

The amount rule is stricter than the XSD, which also permits zero. A caller must treat the exception as a
refusal or an unknown outcome, never as an acknowledgement.
