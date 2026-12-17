# Local k6 fixture handoff

`money-path-write-benchmark.js` can optionally hand its already-created and funded synthetic
account IDs to a separate local harness. It does this only when `FIXTURE_HANDOFF_URL` is set.
The value must be an HTTP loopback origin (`localhost`, `127.0.0.1`, or `[::1]`) with no path,
credentials, query, or fragment. The script posts to `/v1/k6-fixtures`, refuses redirects, and
fails setup unless the receiver returns HTTP 201 or 204. Without the variable, setup behavior is
unchanged.

Before running the export, prepare the requested number of distinct synthetic parties
and an active local CZK current-account product with an effective published domestic
revision. Set `FIXTURE_PRODUCT_ID` to that product's UUID. Account resolves the
revision through the usual opening path. Set `FIXTURE_PARTIES_JSON` to a JSON array
containing one object with `id` and `legalName` per account, using each synthetic party's
actual local fixture UUID and name. The first entries fill the independent pool, followed
by the contention pool. Setup validates the input shape and counts before it makes an
HTTP request. Party names, party IDs and the product ID stay out of the handoff.

Example with four local synthetic parties and a receiver on port 8765:

```sh
FIXTURE_HANDOFF_URL=http://127.0.0.1:8765 \
  FIXTURE_PRODUCT_ID="$LOCAL_FIXTURE_PRODUCT_ID" \
  FIXTURE_PARTIES_JSON="$LOCAL_FIXTURE_PARTIES_JSON" \
  INDEPENDENT_POOL_SIZE=2 CONTENTION_POOL_SIZE=2 \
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

The handoff needs at least two distinct IDs in each pool and is capped at 23 account IDs and
16 KiB. Setup validates the counts before requesting a token. Each local funding transaction
must return HTTP 201 with `status: COMPLETED` before setup can publish a manifest. Use an owned
local stack with synchronous funding, including a working Transaction worker and Ledger.
Asynchronous branch funding can return `PENDING` and aborts setup. The benchmark does not poll
it or retry a funding request. A completed funding response does not itself verify Balance
projection or available cover. An eventual workload should verify both through its local
authentication path before dispatch. It carries no access token, client ID,
client secret, authorization header, party ID, or transaction data. The receiver must treat IDs
as disposable synthetic fixtures and should bind only to loopback. It must not fund accounts or
re-authenticate on behalf of this setup. A later workload driver must obtain its own local test
credentials through its existing auth path; this manifest is fixture identity only. Do not use
this flow against shared clusters or real banking endpoints.
