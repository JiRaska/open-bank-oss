# DERIVED from docs/adr/0221-campaign-studio-the-campaign-authoring-operator-experience.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n 'JourneyEditor' -- openbank-admin-ui/src  # campaign journey editor
git grep -n -E 'CampaignOpened|CampaignClicked|campaign[.]opened|campaign[.]clicked' -- 'openbank-*/src/main/**'  # required engagement event stream
