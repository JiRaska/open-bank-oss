# ADR-0356 local fixture owner verification

`adr_0356_verified_fixture.py` and `adr_0356_fixture_edge_observer.py` are a local-only
verification layer for an already-created ADR-0356 k6 fixture. They do not create Parties,
Accounts, or funding, and they do not start a benchmark. They accept the existing immutable
flat v1 manifest plus a separate Party-to-account assignment sidecar, then require normal
authenticated Customer Edge account, owner-access, and Balance reads for every manifest ID.

The observer binds only when each account is ACTIVE, belongs to its declared Party, has exactly
one matching `OWNER` access entry, and has booked and available CZK at or above the manifest
funding amount with zero pending and reserved amounts. The local token provider must issue a
customer token for each declared Party; tokens and account observations are never serialized.
The observer targets explicit loopback HTTP only, does not follow redirects, and has bounded
response and observation sizes.

`fixture-owner-assignments.mjs` deterministically maps account IDs into independent and
contention Party groups from a strict group-count plan. It rejects missing, duplicate, or
under-sized assignments and is covered for multiple Parties in each pool. This is a shape and
coverage check only: callers must obtain the Party plan from the supported local Party/KYC
fixture path, and the Edge observer remains the authority for actual account ownership and
funding.

This helper is not wired into `money-path-write-benchmark.js` or the current `/v1/k6-fixtures`
receiver. That producer currently chooses unrelated random Party IDs while opening accounts, and
the repo has no supported multi-Party fixture-preparation/token-provider handoff. A future
integration must first create and activate synthetic Parties through the supported local Party
and KYC/AML APIs, establish a customer-token provider that is bound to each Party, assign the
created Accounts to those Parties, then require this read-only verification before the k6 setup
returns. Until that producer and token-provider bridge exist, the helper's passing tests do not
qualify a k6 run or prove the benchmark fixture is ready.
