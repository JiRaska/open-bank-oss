# PR #18551 recovery report

## Recovery

- Source preserved unchanged: `/private/tmp/ob-w1-mldsa-89145`.
- Working copy: `.worktrees/receipt-v2-recovery`, branch `agent/receipt-v2-mldsa-verify`.
- `cp -a` + `git worktree repair` completed; all four dirty files preserved.
- Baseline local HEAD: `2a5c4883e2`; reviewed PR head: `0e070058cfc60f5f01c923c9c7bffbe0d39eec3f`.
- Review requirements loaded from re1, re2 and combined handoff.

## TDD and verification

- Preserved byte-cap work was committed externally on the shared branch as `f7cff7aaf3bc91e90e1cb85e514b27f4e1d125b3` (signature `G`), followed by signed test isolation commit `c207ef6cc8c962bb415efe45f8b5d4b0d2224d34`.
- Python RED: fresh dual-signed bodies missing receiptId/proposalId/payloadSha256/mcpClientId/grantId/auditRef returned VERIFIED (0) and PARTIALLY VERIFIED (3); direct v1 surrogate escaped as UnicodeEncodeError.
- Python GREEN: `/tmp/receipt-verifier-venv/bin/python -I .github/scripts/verify-approval-receipt.py --self-test` -> 94/94 subjects OK, including real 1100-level nesting.
- Required gate GREEN: `python3 .github/scripts/run-gates.py --only approval-receipt-offline-verifier` -> PASS, SUBJECTS=94; the declared floor matches the real 94-subject count.
- `python3 -m py_compile .github/scripts/verify-approval-receipt.py` and `git diff --check` -> PASS.
- Kotlin RED on JDK 25 through the serial wrapper: 17 tests, 2 expected failures (required v1 fields; dual-signed UTC offset accepted).
- Kotlin focused GREEN before detekt refactor: JUnit XML tests=17 skipped=0 failures=0 errors=0.
- Detekt initially found complexity; validation was decomposed without suppressions. Final focused test, detekt, ktlint and quarkusBuild checks passed.
- First full run completed 820 JUnit tests: 4 skipped, 1 failure, 0 errors. The sole failure was unrelated `DomesticSubmissionModeIT` recency assertion at line 71 (database timestamp 33 ms before `beforeClaim`); its isolated rerun passed 13/13.
- Final full `:openbank-delegation-service:build :detekt :koverVerify` -> BUILD SUCCESSFUL in 39m 46s. Aggregated JUnit XML: 156 suites, 820 tests, 4 skipped, 0 failures, 0 errors; focused `ApprovalReceiptsV2Test`: 17 tests, 0 skipped, 0 failures, 0 errors.
