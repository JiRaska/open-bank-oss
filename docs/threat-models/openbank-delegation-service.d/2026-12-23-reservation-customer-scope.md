- **2026-12-23: reservation writes refuse a customer-edge call that omits the party header (#17843).**
  `SpendReservationResource` previously passed a nullable header into reserve, confirm, and release.
  A null caller skipped the grantee check, so an edge token without `X-Customer-Party-Id` could
  reserve another party's grant. The routes now resolve `CustomerContext` from the verified token.
  - *Elevation:* closed. A customer-acting caller with no header is 403; staff without the header
    stay unscoped.
  - *Spoofing:* unchanged. A present UUID is still trusted as that party, the #17843 contract.
