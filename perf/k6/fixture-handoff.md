# Local k6 fixture handoff

`money-path-write-benchmark.js` can optionally hand its already-created and funded synthetic
account IDs to a separate local harness. It does this only when `FIXTURE_HANDOFF_URL` is set.
The value must be an HTTP loopback origin (`localhost`, `127.0.0.1`, or `[::1]`) with no path,
credentials, query, or fragment. The script posts to `/v1/k6-fixtures`, refuses redirects, and
fails setup unless the receiver returns HTTP 201 or 204. Without the variable, setup behavior is
unchanged.

Example for a receiver listening on a local port:

```sh
FIXTURE_HANDOFF_URL=http://127.0.0.1:8765 \
  k6 run perf/k6/money-path-write-benchmark.js
```

The receiver gets a version 1 JSON object with exactly these fields:

```json
{
  "schema_version": 1,
  "source": "open-bank-oss/perf/k6/money-path-write-benchmark",
  "currency": "CZK",
  "funding_amount": "1000000.00",
  "independent_account_ids": ["..."],
  "contention_account_ids": ["..."]
}
```

The handoff requires at least two IDs in each pool, and is capped at 23 account IDs and 16 KiB. It carries no access token, client ID,
client secret, authorization header, party ID, or transaction data. The receiver must treat IDs
as disposable synthetic fixtures and should bind only to loopback. It must not fund accounts or
re-authenticate on behalf of this setup. This manifest alone does not prove ownership or funding.

For the opt-in owner preflight, set `FIXTURE_OWNER_VERIFICATION_URL` and
`FIXTURE_OWNER_GROUP_PLAN` as well. The producer uses the prepared Party IDs to open accounts,
posts the same local setup funding, persists the unchanged manifest, then sends a separate
Party/account assignment sidecar to the verifier. That sidecar contains no bearer token. The
verifier must return HTTP 204 after authenticated Customer Edge account, owner-access, and
Balance reads pass for every account; any other response fails k6 `setup()` before transfer
scenarios start. The verifier obtains its Party-specific bearers from a separate private local
token file. See [the full owner-verification contract](../profiles/adr-0356-fixture-owner-verification.md).

Set `FIXTURE_OWNER_PREFLIGHT_ONLY=true` to stop after the owner check without running the
benchmark's transfer scenarios. Setup still creates and funds synthetic accounts, so this
remains an owned-loopback-only workflow; it is not a capacity run or qualification. Never use
this flow against shared clusters or real banking endpoints.

To consume an already prepared and funded local fixture, set `FIXTURE_PREPARED_MANIFEST_FILE` to
its private exact v1 manifest file and keep `FIXTURE_OWNER_PREFLIGHT_ONLY=true`. This mode reads
the bounded manifest, skips Keycloak token minting and all account/funding calls, binds the same
manifest to the local run receiver, and requires the existing authenticated Edge owner/funding
verification before exiting. It still does not dispatch transfer scenarios. The owner plan and
private Party-token file remain required; the manifest is not treated as proof of ownership or
funding.

For a single normal-route write smoke, additionally set:

- `FIXTURE_CUSTOMER_EDGE_WRITE_MODE=true`
- `FIXTURE_CUSTOMER_EDGE_WRITE_SMOKE=true`
- `FIXTURE_CUSTOMER_EDGE_URL=http://127.0.0.1:<port>`
- `FIXTURE_CUSTOMER_TOKENS_FILE` to a private local JSON file

This mode requires the prepared manifest, owner plan, fixture handoff, and successful read-only
owner/funding verification. It sends exactly one `POST /customer/v1/transfers` through the
Customer Edge using a per-Party bearer and a fresh `Idempotency-Key`; each selected source and
target comes from the same verified Party group. The private token file has this shape and must
contain exactly one locally issued customer token for each Party in the owner plan:

```json
{
  "schema_version": 1,
  "party_tokens": {
    "<party UUID>": "<locally issued customer bearer>"
  }
}
```

The bearer file must stay outside the repository and fixture handoff. The script refuses only a
relative path, which would resolve inside the repository; k6 cannot see where the repository is,
so keeping an absolute path out of it is the operator's responsibility. Never run this mode with `--http-debug`, which prints request headers and so the
bearer. CLI execution overrides (`--iterations`, `--vus`, `--duration`) are refused in setup.
Neither check proves the target is disposable. A port-forward to a shared environment is also
loopback, and owner verification only proves the prepared synthetic Party accounts exist on the
Edge being written to, which is true of any environment once prepared with that fixture. The
operator must confirm the target is a disposable local stack before running this mode. Customer Edge still
enforces its normal `ROLE_CUSTOMER`, OPA, party ownership, and Transaction path; setup does not
mint, copy, or forward these credentials. The origin must be literal `http://127.0.0.1:<port>`
and redirects are refused. This one-request smoke is not a capacity measurement or qualification.
