# DERIVED from docs/adr/0399-staff-step-up-authentication-for-high-impact-actions.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
test -f openbank-admin-ui/src/components/auth/StepUpPrompt.tsx && echo StepUpPrompt.tsx  # passkey challenge UI
git grep -n -E 'StepUpAudited|step_up_(completed|succeeded)' -- openbank-audit-service/src/main openbank-admin-ui/src  # required D4 step-up audit evidence
