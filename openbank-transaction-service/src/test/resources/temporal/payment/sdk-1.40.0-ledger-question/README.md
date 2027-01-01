# Synthetic payment histories — SDK 1.40.0, ledger question

Captured on 2026-12-31 with `PaymentHistoryExportTest`, using only synthetic activities, fixed UUIDs
and the shared production converter. These histories contain the `ask-ledger-before-compensation`
version marker: after a failed posting the workflow asks the ledger for the journal of the payment.

- Workflow source SHA-256 at capture: `182b8275e90284f843b31ad391c077a018907c83363e39a69e83de29ef7d4688`.
- `journal-answer-lost`: the posting failed for the caller, the ledger holds the journal, the payment completes.
- `journal-failure`: the ledger holds nothing when asked twice, 30 seconds apart; the hold is released.
- `credit-journal-failure`: the same for an incoming credit, which has no hold.

The other scenarios never reach the new step and stay in `sdk-1.40.0/`. Never regenerate committed fixtures.

## SHA-256

- `credit-journal-failure.json`: `19050d332d24c0c90b09aea771ff2b9b5a21591c2810390ade575fb3df38ec43`
- `journal-answer-lost.json`: `f4b189acec35b574159131f4f69546e05624bd973bb2e7842f0baaaa89357e80`
- `journal-failure.json`: `458e48a9bd9aeb7c790b725c8584637449bdb533e18249fc92e58b48b65ab7f6`
