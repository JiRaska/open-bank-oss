# DERIVED from docs/adr/0353-financial-crime-vocabulary-one-customer-risk-rating-one-aml-case-severity-shared-rail-screening-types.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n -E 'enum class (AmlCaseSeverity|ScreeningRole|ScreeningMatchStatus|ScreeningDecision|ScreeningPolicy|FraudVerdict)' -- openbank-libs-fincrime/src/main  # shared financial-crime vocabulary
git grep -n -E 'enum class (AmlCaseRiskLevel|FraudVerdict|ScreeningDecision|ScreeningMatchStatus|ScreeningRole)([^A-Za-z0-9_]|$)' -- 'openbank-*/src/main/**' | grep -v '^openbank-libs-fincrime/'  # prints nothing when duplicate rail enums are removed
grep -E '#1343(5|9)' .github/scripts/enum-reference-data-baseline.txt  # prints nothing when the old baseline entries are drained
git grep -n 'POTENTIAL_HIT_BLOCK_THRESHOLD = ' -- 'openbank-*/src/main/**/*.kt'  # one shared screening threshold
git grep -n 'amlRiskScore = AmlRiskScore.LOW' -- openbank-pid-service/src/main  # prints nothing when PID stops assigning a risk rating
