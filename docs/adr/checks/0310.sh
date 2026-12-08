# DERIVED from docs/adr/0310-growth-lifecycle-referral-qualification-reward-settlement-loyalty-earn-benefit-application.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'ReferralProgram' -- 'openbank-*/src/main/**'  # referral program implementation
git grep -n -E 'ReferralRewardPostingPort|ReferralRewardPosted|BenefitApplied|BenefitApplicationFailed' -- 'openbank-*/src/main/**'  # required reward settlement and benefit outcomes
