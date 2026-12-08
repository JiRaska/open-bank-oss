# DERIVED from docs/adr/0278-cyber-resilience-act-readiness-secure-sdlc-sbom-and-vulnerability-reporting-duties.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f SECURITY.md && echo SECURITY.md  # coordinated vulnerability-disclosure policy
git grep -n 'CycloneDX' -- .github/workflows  # release SBOM generation
git grep -n -E 'tabletop (exercise )?(held|completed)|exercise (held|completed)' -- SECURITY.md docs/runbooks  # required completed CRA tabletop evidence
