# Historical Ledger journal evidence

Use this optional, separately authorized owner read for one candidate from
the historical reconciliation dry run. The ordinary planner input and its
existing commands are unchanged. Keep this output as separate Ledger evidence
bound to the owner read receipt. Do not copy it into the planner as if it were a
journal HTTP response or advance a candidate based on this document alone.

Use the Ledger owner's existing managed read-only session, approved for the
referenced tables and columns in the correct Ledger database and schema. The
script does not grant access or change roles. Supply `journal_id`,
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
published ports and applies the Ledger table migrations needed by this
contract. It uses synthetic records and tests the projection-role denial,
exact lines and provenance fields, both reversal directions and count
bounds, FX, date and pocket mismatch, and duplicate partition identities.

```sh
python3 scripts/statements/owner-export/test_ledger_evidence.py
```
