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
re-authenticate on behalf of this setup. A later workload driver must obtain its own local test
credentials through its existing auth path; this manifest is fixture identity only. Do not use
this flow against shared clusters or real banking endpoints.
