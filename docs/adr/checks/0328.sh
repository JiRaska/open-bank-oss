# DERIVED from docs/adr/0328-upgrade-self-hosted-langfuse-from-the-unmaintained-v2-line-to-v4.md `## Delivery check` by
# .github/scripts/gen-adr-delivery-checks.py — never hand-edit; edit the ADR and regenerate.
# Each command line's expectation is its trailing `# ...` comment, or the comment line above it.
git grep -n '4.50.0' -- openbank-infra/gitops/components/ai-platform  # Langfuse v4 web and worker
git grep -n -E 'LlmAsJudge|LLMAsJudge|AnnotationQueue' -- openbank-infra/gitops/components/ai-platform 'openbank-*/src/main/**'  # required adopted evaluators and annotation queues
