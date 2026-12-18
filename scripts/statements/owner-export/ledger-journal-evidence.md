# Historical Ledger journal evidence

Use this optional, separately authorized owner read for one candidate from
the historical reconciliation dry run. The ordinary planner input and its
existing commands are unchanged. Keep this output as separate Ledger evidence
bound to the owner read receipt. Do not copy it into the planner as if it were a
journal HTTP response or advance a candidate based on this document alone.

Use the Ledger owner's existing managed read-only session, approved for the
referenced tables and columns in the correct Ledger database and schema. The
script does not grant access or change roles. Supply `ledger_schema`, `journal_id`,
`ledger_entry_date`, `account_id` and `currency` from the exact candidate in
a private psql parameter file. Load the parameter file before invoking
`ledger-journal-evidence.sql`. Use the owner-only file and timeout procedure in
the [owner export guide](README.md), and discard outputs from failed,
interrupted or timed-out invocations.

The transaction observes uniqueness by journal ID across attached entry dates,
then checks the supplied accounting date. It reads all matching legs, without
filtering out offset legs or FX, in the same PostgreSQL snapshot. The result
includes both money representations, FX, GL identity/code/type/currency,
original outbound reversal pointers, and observed incoming reversal counts
by both linking fields. A reversal matching both is counted once in the
combined count. With two observed incoming rows, the counts are lower bounds
and more may exist. The script refuses to emit a journal for a missing or
duplicate ID, wrong entry date, incomplete or oversized leg collection, or
an ambiguous customer pocket.

Every relation is qualified with `ledger_schema` and the session search path is
emptied for the transaction, so the read cannot fall through to another schema.
The output records the schema it read. The incoming-reversal count uses the
`reversal_of` index for the journal link, but the transaction link has no index
and scans every attached partition: a reversal recorded under a different entry
date must still be counted. On a large Ledger that scan is the expensive part.
If it exceeds the 10 s statement timeout the script errors and emits nothing,
so a slow database fails closed rather than producing a partial count.

The observation covers the attached Ledger view only. Zero incoming
reversals or one visible journal does not prove absence or uniqueness in
detached partitions or an archive. Exclusions for reversal, FX, imbalance and
journal state, and review for missing origin, apply to the observed journal.
Even `OWNER_REVIEW_REQUIRED` establishes no eligibility or provenance
authority. The operator must independently qualify attached and archival
coverage, authenticated origin, GL and producer facts, current Transaction
absence and retained Statement state. Bind the exact output bytes and their
SHA-256 to the approved read receipt with the source revision, database
snapshot, scoped parameters and coverage. A digest alone establishes no
authority.

The select is read-only. Roll back adoption by ceasing to invoke this
optional export. No database or application migration is required.

The opt-in fixture uses a cached pinned PostgreSQL image without network or
published ports and applies the subset of Ledger migrations whose tables and
columns this contract reads. It omits V44, whose append-only triggers refuse
in-place updates of posted journals, so its mutation cases model rows the query
must classify rather than states a current write path can create. It uses
synthetic records and tests the projection-role denial, exact lines and
provenance fields, both reversal directions and count bounds (including one
deliberately cross-dated reversal), every assessment and incomplete status, and
duplicate partition identities. The 257-partition truncation markers are not
exercised.

```sh
python3 scripts/statements/owner-export/test_ledger_evidence.py
```

## Optional partition and retention observation

Use `ledger-partition-observation.sql` as a separate owner read receipt. It
binds the Ledger parent by namespace and combines native attachment bounds,
pending detach flags, expected yearly relation names and bounded lifecycle
history in one read-only snapshot. This avoids comparing a catalog read and an
audit read taken at different times. Supply `ledger_schema`, `entry_date` and
the independently selected `reversal_through` using the same private
parameter-file procedure. Access to the existing catalog and audit columns
must already be authorized. A missing parent, error or incomplete output
cannot qualify coverage. The truncation markers require separate review.

An attached DEFAULT partition is a routing fallback. It cannot prove the
requested range has an explicit attached partition or complete history.
Observe attachment and the actual date bounds, including across all years
that the reversal search covers. A relation with the expected name may be
detached, replaced or unrelated. The lifecycle audit names the relation but
does not identify its catalog incarnation or archive object. The maintainer
executes DDL and commits it before recording a non-dry audit row in a
separate transaction. Manual DDL can also leave no row. A dry-run row proves
only a proposed action. Even a recorded DETACH or DROP supplies no archive
locator, digest or coverage. An attached partition recreated under the old
name can leave the original rows outside the attached view.

Retain the exact observation bytes with the owner materials. Independently
qualify detached and archived datasets and their immutable evidence across
the full reversal-search scope. The companion writes nothing, makes no
archive-absence claim and has no path into the ordinary planner.
