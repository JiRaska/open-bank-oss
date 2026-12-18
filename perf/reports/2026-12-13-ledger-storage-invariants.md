# Ledger storage invariant trigger cost

Measured on 2026-12-13 against the ledger migrations at `59bd06df915` using PostgreSQL 18.6.
The benchmark creates two databases from the same migrated synthetic fixture in a disposable
container with no network. The control database disables the eight V44 journal guards.
Both databases commit the same balanced CZK workload with one pgbench client.

From the repository root:

```sh
bash perf/scripts/benchmark-ledger-storage-invariants.sh
```

Each cell reports the two observed mean transaction times, in milliseconds. Each sample contains
25 transactions. The run alternated guards on, off, off, on for each workload. All 300 transactions
committed successfully.

| Journals per transaction | Lines per journal | Guards on, ms | Control, ms |
| ---: | ---: | ---: | ---: |
| 30 | 2 | 128.240, 12.225 | 18.295, 11.930 |
| 10 | 20 | 98.787, 132.178 | 24.296, 35.938 |
| 1 | 500 | 137.966, 143.027 | 26.684, 194.556 |

An earlier run on the same host measured 245–282 ms with guards and 37–72 ms in the control for
the 500-line journal. Builds were concurrent with both measurements. The spread, including the
194.556 ms control sample, precludes a stable production overhead estimate. V44 schedules a
deferred validation per changed line, and each validation scans the whole journal. That repeated
work makes a wide journal the first case to remeasure on a quiet runner.

The benchmark measures direct PostgreSQL writes and commit time. The ledger HTTP path and the
day-end, capitalization and year-end allocation workflows still need end-to-end latency samples
before using these results for a production budget. `LedgerStorageInvariantIT` separately
executed ten tests with zero failures and zero skips against PostgreSQL.

A follow-up against the same migration set passed the HTTP day-close participant tests
(16 cases), the multi-line Treasury posting tests (5 cases) and the SQL journal ownership
tests (8 cases). All used PostgreSQL and completed without skips. The results verify
behavior on those paths with the guards present. The suite durations include fixture
startup and do not provide guard-on versus guard-off latency for those workflows.

Repeating the same script after the local integration runs finished produced 300 more
successful commits. The 500-line guarded means came within 1.15 ms of each other and
exceeded both control means. Additional measurements are still needed to estimate
typical overhead at representative concurrency.

| Journals per transaction | Lines per journal | Guards on, ms | Control, ms |
| ---: | ---: | ---: | ---: |
| 30 | 2 | 39.932, 12.518 | 15.802, 11.000 |
| 10 | 20 | 30.495, 22.374 | 10.403, 8.569 |
| 1 | 500 | 85.322, 84.176 | 36.237, 12.067 |

## Local HTTP comparison

A disposable Quarkus Ledger and PostgreSQL 18.6 processed 192 timed sequential
`POST /api/v1/journals` requests and 40 warm-up requests. Every request returned 201
with the expected number of durable lines. The test reused the same application and
database throughout and toggled the eight V44 triggers only in that disposable database.
Each width ran in alternating guards on, off, off, on batches of 12 timed requests.
Times include the loopback HTTP request and receipt decoding. Access used a test operator
and advisory authorization. Each range spans the two batch medians.

| Lines in each journal | Guards on p50, ms | Control p50, ms |
| ---: | ---: | ---: |
| 2 | 25.3–34.7 | 30.0–30.4 |
| 20 | 29.4–33.4 | 27.9–31.0 |
| 200 | 73.4–101.7 | 56.3–65.6 |
| 500 | 194.4–221.9 | 149.8–159.0 |

The 200- and 500-line guarded medians exceeded both control medians in this run.
The two narrower profiles overlapped. With only 12 observations per batch,
a nearest-rank p95 is that batch's maximum. This run measures the journal HTTP
endpoint and cannot establish the latency budget for day-end, interest capitalization,
or year-end workflows at representative concurrency.

## Local HTTP comparison with four concurrent clients

The same disposable Ledger fixture used four workers against PostgreSQL 18.6,
with up to four HTTP requests in flight. For each width it alternated guards on, off, off, on
with 32 timed requests per batch. All 256 timed requests and 24 warm-up requests
returned 201 and had the expected durable line count. Timing covers each HTTP
request and receipt decoding. Work scheduled ahead of a request in the client
pool and the subsequent database verification are outside that request's measurement.

| Lines in each journal | Guards on p50, ms | Control p50, ms | Guards on p95, ms | Control p95, ms |
| ---: | ---: | ---: | ---: | ---: |
| 200 | 245.2–333.3 | 137.6–147.0 | 343.2–666.0 | 192.4–294.1 |
| 500 | 391.3–432.0 | 288.0–328.2 | 477.3–788.6 | 418.9–505.2 |

The p50 and p95 use nearest rank. Ranges span two batches per configuration.
Both guarded medians exceeded both
control medians at each width. The 500-line p95 ranges overlap. The clients reused
the same two fixture GL accounts, so the workload includes that contention pattern.
Authorization ran in advisory mode. Production budgets still require the approved
workload mix and measurements of the full workflows on representative infrastructure.
