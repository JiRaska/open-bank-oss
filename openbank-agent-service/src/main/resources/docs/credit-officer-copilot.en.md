# Credit-officer evidence copilot

The copilot is a read-only drafting workflow, not a credit decision engine. It loads the exact lending dossier selected by the officer, forwards the officer's bearer, calls the governed model activity with **no tools**, validates every citation as an exact pointer/value pair and stores the immutable generated brief separately from append-only `ACCEPT` / `EDIT` / `REJECT` feedback. Brief reads, latest-brief restore and feedback reauthorize the underlying lending application before returning data.

The versioned `credit-officer.v1` prompt comes from the ADR-0148 `openbank-libs` prompt registry. Hosted processing is enabled only for synthetic sandbox dossiers carried by the shared synthetic-taint boundary; self-hosted mode remains the default. Model unavailability fails without persisting a brief. The lending connection uses the shared private-CA mTLS listener in deployed environments.

This synchronous request does not introduce a second Temporal workflow: origination remains owned by lending's existing Temporal workflows (ADR-0031 D6). The copilot cannot approve or decline credit, calculate affordability or pricing, change application state or disburse funds. Temporal retry semantics therefore must not duplicate generation or feedback writes.

Evaluation measures citation precision, unsupported decision claims, open-item recall, failures, latency and officer edits. It does not treat approval rate as a target, and a technical sandbox journey alone does not prove business benefit, fairness or production readiness.
