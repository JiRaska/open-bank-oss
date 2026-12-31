# Staff Domestic transfer proposals

A staff maker posts a single typed CreateDomesticPaymentRequest to `/api/v1/domestic-payments/operator-proposals`.
The service validates the instruction and returns 202 only after the local approval store has parked a PENDING record.
The record references a staff identity and a digest over the typed instruction and the rail-specific operation.
It stores neither account data nor the payment narrative in the approval summary.
The normal approval queue supplies the reference. Reconcile uncertain outcomes there before preparing another request.
Both POST routes require an Idempotency-Key. The staff console sends the verified request ID.
For 24 hours, the same staff identity, key, path and typed body retrieve the original receipt.
A conflicting body or an unresolved reservation returns 409. Reconcile timeouts against the queue
before issuing a different key. A cached receipt reports the original outcome, not the current approval status.
Proposal lifetime is 15 minutes. An operator starting over after an uncertain result can create a second unsigned draft.

A separate checker reads `GET /api/v1/domestic-payments/operator-proposals/{id}`, checks the instruction independently using the original business records,
and posts the full instruction plus their decision to `/api/v1/domestic-payments/operator-proposals/{id}/decision`.
Both parties require a human staff identity, a verified person identifier and multifactor authentication.
The same person under two accounts is ineligible. A changed order, wrong rail, expired or reused approval cannot authorize the decision.

An affirmative disposition records AWAITING_SIGNATURE. Rejection records REJECTED.
The API has no settlement or release transition and every receipt carries `released=false`.
The native customer SCA gate is specific to customers. The bank needs a trusted, single-use transaction signature
bound to the actual payment and the independent review before a separate staff release capability can be enabled.
For SEPA, refresh verification of payee at human review. Neither that evidence nor an amount typed in the console signs a transaction.
