# Officer dossier

`GET /api/v1/lending/applications/{id}/officer-dossier` supplies immutable, source-addressed evidence for the agent-service credit-officer drafting workflow. It performs `lending.read` authorization against the requested application id and returns the persisted facts, open evidence items and the deterministic engine's unchanged policy outcome. Missing or invalid identity is `401`, a denied caller is `403`, and an unknown application is `404`.

The endpoint has no mutation, model call, affordability recalculation, pricing decision or disbursement capability. It does not bypass the bureau and PD/LGD limitations documented for lending. The agent forwards the acting officer's bearer rather than substituting a broadly privileged service token, so dossier access remains bounded by lending's authorization policy.

Origination commands continue through lending's existing Temporal workflows. The dossier is a synchronous read projection and deliberately has no independent workflow or retrying state machine.
