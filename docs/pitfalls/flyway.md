# Flyway: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## FW-01

- **An UNTRUSTED extension cannot be created by the role Flyway connects as — the migration is green
  on every laptop and crashloops in the cluster.** Postgres splits extensions into trusted
  (`uuid-ossp`, `pgcrypto`, `pg_trgm`, `unaccent` — a database OWNER may create them) and untrusted
  (`vector`, `postgis`, `postgres_fdw`, `plpython3u` — SUPERUSER only). Every local path connects as
  superuser (Dev Services, `PostgreSQLContainer`, compose); CNPG hands the deployed app a
  non-superuser role. Measured against the fleet's own image
  (`ghcr.io/cloudnative-pg/postgresql:18.1`, pgvector 0.8.1 already bundled): as owner
  `ERROR: permission denied to create extension "vector"`, as superuser `CREATE EXTENSION`, and as
  owner against an already-installed one `NOTICE: … already exists, skipping`. That last line is why
  the two halves compose — a CNPG `Database` resource (`spec.extensions[]`, applied by the operator
  over its superuser connection) creates it, and `CREATE EXTENSION IF NOT EXISTS` in the migration
  short-circuits before the permission check, which is what keeps local dev working. Both are
  load-bearing: drop the resource and the deployed migration dies at line 1; drop the migration line
  and every developer's database breaks. Enforced by `check-untrusted-pg-extension.py`
  (`rules.yaml: postgres_extensions`).

## FW-03

- **Committing migrations does not run them: `migrate-at-start` defaults to FALSE.**
  security-scanner shipped `db/migration/V2`+`V3` with `quarkus-flyway` on the classpath and the
  switch set nowhere — not in `application.yaml`, not in its gitops env — so the deployed database
  held **zero tables and no `flyway_schema_history` at all**, and every write answered
  `relation "security_outbox" does not exist (42P01)` as a 500. Invisible from every angle you would
  normally check: the pod is Ready (health probes never touch the schema) and the migrations *are*
  present in the repo (#3350). `check-flyway-default-datasource.py` now enforces both directions —
  migrations ⇒ something runs them (the config key, or `QUARKUS_FLYWAY_MIGRATE_AT_START` in that
  service's own gitops manifest, which is psd2's deliberate shape), and `migrate-at-start` ⇒ a
  literal `quarkus.datasource.jdbc.url` in the file, since Flyway migrates the DEFAULT (Agroal/JDBC)
  datasource and a service that only boots because the env supplied one cannot start from this repo
  alone (#3080).

## FW-04

- **Two branches can claim the SAME migration version and git will never say so.** The version is
  the *filename prefix*, so `V10__delegated_action_index.sql` on a branch and `V10__hash_version.sql`
  on main are different files: the merge is textually clean, nothing conflicts, and the service then
  refuses to boot with `FlywayException: Found more than one migration with version 10`. Renumber to
  the next free version — safe only while the migration has never been applied, since after that the
  checksum rule above forbids touching it. The trap is what the failure HIDES: Quarkus cannot start,
  so every `@QuarkusTest` integration test in the module reports as **SKIPPED**, and the module reads
  `73 tests / 10 skipped / 0 failures` — which scans as a pass, because the number anyone looks at is
  the failure count. After the fix it was `73 / 0 / 0`: ten integration tests had silently stopped
  running. Generalize past Flyway: **after merging main into a branch, build and test the merged
  result and read the SKIPPED count, not just failures.** The collisions to expect are shared
  *namespaces* rather than shared lines — migration versions, enum and `@Id` values, JSON/YAML map
  keys, and the constructor or field shape of any class a test instantiates by hand (a `lateinit`
  added upstream fails every such test at once). Sibling of the multi-agent note that a clean merge
  can silently DELETE a list entry: same cause, git merges text and not meaning, opposite direction.
