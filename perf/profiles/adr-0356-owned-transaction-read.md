# ADR-0356 owned Transaction read pilot

This manual-only workflow samples the existing customer-owned Transaction history route at one
arrival per second for 30 seconds with one VU. It makes at most two setup requests and 30
measured requests. All requests are GETs, each has a five-second timeout, and the runner
follows no redirects or retries. Any unexpected status, invalid response, owner mismatch,
or change to the expected history row aborts the run. The summary describes the fixed,
existing sandbox only.

Before enabling the repository variable `ADR0356_OWNED_TXN_READ_ENABLED`, the fixture owner
must configure the protected GitHub environment `adr-0356-owned-transaction-read` with
required reviewers, no self-approval, and deployment restricted to `main`. Store the destination,
fixture configuration and credential in that environment. Keep the token secret out of
repository-level secrets. Use the following environment configuration.

- `ADR0356_OWNED_READ_EDGE_URL` as the owner-approved canonical sandbox Edge HTTPS origin,
  without a path, credentials or trailing slash.
- `ADR0356_OWNED_READ_CLIENT_ID` as the dedicated synthetic customer service account's client ID.
- `ADR0356_OWNED_READ_PARTY_ID` and `ADR0356_OWNED_READ_ACCOUNT_ID` as the existing verified active
  synthetic owner's UUID and its active CZK account's UUID.
- `ADR0356_OWNED_READ_TRANSFER_ID` as the account's latest expected completed synthetic CZK
  transfer UUID, verified independently with the restricted Ledger proof reader.
- `ADR0356_OWNED_READ_TOKEN` as a short-lived access token for that customer service account,
  verified in the sandbox issuer as the owner with no staff roles or delegated subject. Leave
  at least 60 seconds of token lifetime after runner startup and prepare it before approval.

Before enabling the job, approve and commit the lowercase SHA-256 of the exact HTTPS
origin string, with no trailing slash or newline in the hashed bytes, in
`perf/profiles/adr-0356-owned-transaction-edge-origin.sha256`. Keep the hostname in the
protected environment. The runner reads the pin from the checked-out commit and stops
before starting k6 if the pin is missing, malformed or does not match. The pilot ships
without a pin until the fixture destination is independently approved.

Record the passive baseline, availability of the sanctioned actor, exact account ownership and
Ledger taint proof, approval time and run-specific stop thresholds before dispatch. Record
external queue, database and resource stop signals independently of k6. The Edge response does
not expose Ledger taint, so matching the history UUID is a check against the owner's
pre-approved Ledger evidence. The JWT claim inspection only binds the configured identity; the
Edge verifies token authenticity and authorization.

No resources are created, resized or deployed by this workflow. This workflow does not provision
a fixture, execute a write scenario or generate a five-million-client qualification.
