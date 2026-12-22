// SPDX-License-Identifier: Apache-2.0

/** Kinds a client-supplied document can be handed over as (account-service ClientDocumentHandOver.kind). */
export const CLIENT_DOCUMENT_KINDS = ['COURT_LETTER_COPY', 'DEBTOR_REQUEST_COPY', 'IDENTITY_DOCUMENT', 'OTHER'] as const

/** Bilingual name of a kind. A kind this console does not know is shown as received, never hidden. */
export function clientDocumentKindLabel(t: (cs: string, en: string) => string, kind: string): string {
  switch (kind) {
    case 'COURT_LETTER_COPY': return t('Kopie dopisu soudu', 'Copy of a court letter')
    case 'DEBTOR_REQUEST_COPY': return t('Kopie žádosti dlužníka', "Copy of the debtor's request")
    case 'IDENTITY_DOCUMENT': return t('Doklad totožnosti', 'Identity document')
    case 'OTHER': return t('Jiné', 'Other')
    default: return kind
  }
}
