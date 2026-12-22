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

The opt-in integration in `money-path-write-benchmark.js` accepts an exact Party-group plan for
already prepared local Parties. It assigns each newly opened fixture account to its planned
Party, funds the account through the existing local setup path, binds the unchanged flat
manifest, then sends a separate assignment sidecar to the verifier. The verifier loads customer
bearers from a separate private local token file and checks each account through authenticated
Customer Edge routes. If any account fails the owner or funding checks, `setup()` fails before
the transfer scenarios begin. The manifest contains no Party IDs or bearer tokens; the
assignment sidecar contains Party/account IDs but no credentials.

Use this only with an owned loopback stack. Prepare actual synthetic Parties through the
supported Party/KYC/AML APIs, then provide real local customer bearer tokens issued for those
Parties in a private `0600`/`0400` JSON file. The observer lets Customer Edge enforce issuer,
audience, party binding, and access policy; it does not mint or synthesize tokens. Example token
file shape (values are placeholders and must not be committed):

```json
{
  "schema_version": 1,
  "party_tokens": {
    "11111111-1111-4111-8111-111111111111": "<locally-issued bearer>"
  }
}
```

Start the manifest receiver and owner verifier with the same run ID and private artifact root.
The owner verifier waits for the manifest binding to be written before accepting the assignment
sidecar:

```sh
python3 perf/scripts/adr_0356_fixture_handoff.py \
  --run-id "$FIXTURE_RUN_ID" --artifact-root "$FIXTURE_ARTIFACT_ROOT" --port 8765
python3 perf/scripts/adr_0356_fixture_edge_observer.py \
  --run-id "$FIXTURE_RUN_ID" --artifact-root "$FIXTURE_ARTIFACT_ROOT" \
  --port 8766 --edge-origin http://127.0.0.1:8081 \
  --required-funding 1000000.00 --owner-token-file "$FIXTURE_OWNER_TOKEN_FILE"
```

Run the producer with `FIXTURE_HANDOFF_URL=http://127.0.0.1:8765`,
`FIXTURE_OWNER_VERIFICATION_URL=http://127.0.0.1:8766`, and `FIXTURE_OWNER_GROUP_PLAN` set
to schema version 1 with `independent_parties` and `contention_parties` arrays of
`{party_id, account_count}`. Every Party must have at least two accounts in each pool where it
appears, and each pool's counts must equal the configured k6 pool size.
`FIXTURE_OWNER_PREFLIGHT_ONLY=true` performs authenticated ownership verification, then exits
without dispatching transfer scenarios. Without `FIXTURE_PREPARED_MANIFEST_FILE`, its existing
setup path still creates and funds accounts. With that variable set to a private exact v1 manifest
from an already completed owned fixture run, setup skips token minting, account creation and
funding; the unchanged owner observer must still confirm each account's owner and funded balance.
This consumes previously prepared fixtures and is not a capacity run or a qualification.
