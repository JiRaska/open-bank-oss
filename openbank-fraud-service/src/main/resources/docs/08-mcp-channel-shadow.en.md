# MCP proposal shadow scoring

ADR-0384 D5 adds an observation-only fraud assessment for customer-approved MCP payment proposals. `POST /api/v1/fraud/score` accepts the MCP proposal origin and records the shadow verdict, score, bounded reason codes and model version with the immutable fraud-score row. The assessment never changes the ordinary fraud verdict and delegation-service never blocks approval on it.

The operator baseline is `GET /api/v1/fraud/mcp-proposals/shadow-summary?windowHours=1..2160`, guarded by `fraud.review.read`. It returns only the window start, total and maps grouped by verdict, reason and model version. Synthetic observations are excluded. Proposal IDs, account IDs, amounts and payee identifiers are not exposed by this endpoint.

The summary SQL groups the three dimensions independently. The repository must create a fresh mutable map for each dimension: sharing one map would mix reason and model keys into verdict counts and inflate `total`. `FraudMcpShadowSummaryIT` covers distinct values in every dimension against real PostgreSQL.

Delegation's outbound URL is declared in its GitOps Deployment environment. The generated fraud-service NetworkPolicy therefore admits the `delegation` namespace on TCP/8133; regenerate `openbank-infra/scripts/gen-network-policies.py` after changing that edge rather than editing the generated YAML.
