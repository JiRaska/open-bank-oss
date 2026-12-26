#!/usr/bin/env python3
"""Read-only list of protected-account requests left in progress on a merged party (#19284).

party-service refuses such a merge now. This finds requests stranded before that, or filed for a
party that was already merged. The two services own separate databases, so both are asked and the
answers are joined here. Use separate, read-only libpq service definitions.

Output carries request ids only: who the debtor is stays in the databases.
Exit codes: 0 nothing stranded, 1 found something, 2 could not tell.
"""

import argparse
import re
import subprocess
import sys
import uuid

SERVICE_NAME = re.compile(r"[A-Za-z0-9_-]+\Z")
BATCH = 500

# Everything but the two final states, so a status added later is looked at and not skipped.
REQUESTS_SQL = """
BEGIN READ ONLY;
SET LOCAL statement_timeout TO '30s';
SELECT id, party_id, status FROM protected_account_requests
WHERE status NOT IN ('ESTABLISHED', 'WITHDRAWN') ORDER BY due_by, id;
COMMIT;
"""

PARTIES_SQL = """
BEGIN READ ONLY;
SET LOCAL statement_timeout TO '30s';
SELECT party_id, status FROM parties WHERE party_id IN (/* IDS */);
COMMIT;
"""


def fetch(service: str, sql: str, columns: int) -> list[list[str]]:
    if not SERVICE_NAME.fullmatch(service):
        raise ValueError("libpq service name must contain only letters, digits, _ or -")
    result = subprocess.run(
        ["psql", f"service={service}", "-X", "-q", "-A", "-t", "-F", "\t", "-v", "ON_ERROR_STOP=1"],
        input=sql,
        text=True,
        capture_output=True,
        check=True,
    )
    rows = [line.split("\t") for line in result.stdout.splitlines()]
    if any(len(row) != columns for row in rows):
        raise ValueError("unexpected database result shape")
    return rows


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--account-service", required=True, help="read-only libpq service name")
    parser.add_argument("--party-service", required=True, help="read-only libpq service name")
    args = parser.parse_args()
    try:
        requests = fetch(args.account_service, REQUESTS_SQL, 3)
        # Canonicalised before interpolation: only a UUID reaches the second query.
        party_ids = sorted({str(uuid.UUID(party)) for _, party, _ in requests})
        parties: dict[str, str] = {}
        for offset in range(0, len(party_ids), BATCH):
            values = ", ".join(f"'{party}'::uuid" for party in party_ids[offset : offset + BATCH])
            parties.update(fetch(args.party_service, PARTIES_SQL.replace("/* IDS */", values), 2))
    except (ValueError, FileNotFoundError, subprocess.CalledProcessError) as error:
        print(f"check unavailable: {type(error).__name__}", file=sys.stderr)
        return 2
    stranded = [row for row in requests if parties.get(row[1]) == "MERGED"]
    unknown = [row for row in requests if row[1] not in parties]
    for label, rows in (("STRANDED", stranded), ("UNKNOWN-PARTY", unknown)):
        for request, _, status in rows:
            print(f"{label} request={request} status={status}")
    print(f"in_progress={len(requests)} stranded={len(stranded)} unknown_party={len(unknown)}")
    return 1 if stranded or unknown else 0


if __name__ == "__main__":
    sys.exit(main())
