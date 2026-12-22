# openbank-sso-writer — the narrow write grant for an operator's Keycloak SSO login.
#
# Exactly the KV entries an operator provisions by hand:
#   - the two realm-import DR artifacts (runbook 0009),
#   - per-service Keycloak M2M client secrets (runbook 0009 batches): keycloak/<service>,
#   - the delegation disclosure client secret (#9237): delegation-disclosure-service,
#   - the dedicated read-only GitOps client credential: gitops-argocd-readonly (write only).
# No delete, no destroy, no metadata write, no sys/*, no auth/*, no policy edits.

# `patch`: the realm JSON is one property of the entry; `bao kv patch` replaces only that property
# server-side instead of a client-side read-modify-write of the whole entry.
path "openbank/data/keycloak-realm-import" {
  capabilities = ["create", "update", "read", "patch"]
}

path "openbank/data/keycloak-customers-realm-import" {
  capabilities = ["create", "update", "read", "patch"]
}

path "openbank/data/keycloak/*" {
  capabilities = ["create", "update", "read"]
}

path "openbank/data/delegation-disclosure-service" {
  capabilities = ["create", "update", "read"]
}

# Langfuse (ADR-0328, #11960): operator-seeded secrets only, e.g. CLICKHOUSE_PASSWORD. `patch`
# adds one property without rewriting the others (NEXTAUTH_SECRET, SALT, ENCRYPTION_KEY, which
# the v2 and v3 deployments must share).
path "openbank/data/langfuse" {
  capabilities = ["create", "update", "read", "patch"]
}

# ADR-0383 synthetic sandbox bootstrap. Keep this list explicit so other
# sandbox data and live realm inputs retain their current access policy.
path "openbank/data/mcp-synthetic-sandbox/sandbox-keycloak-realm-import" {
  capabilities = ["create", "update", "read"]
}
path "openbank/data/mcp-synthetic-sandbox/read-issuer-client-trust" {
  capabilities = ["create", "update", "read"]
}
path "openbank/data/mcp-synthetic/runner" {
  capabilities = ["create", "update", "read"]
}

# Developer-memory workload credentials, projected into its namespace by ESO.
# One explicit KV entry; no wildcard over sibling paths.
path "openbank/data/developer-memory" {
  capabilities = ["create", "update", "read", "patch"]
}

# LiteLLM provider keys: patch a single field, never rewrite the whole entry.
path "openbank/data/litellm" {
  capabilities = ["read", "patch"]
}

# Dedicated GitOps repository credential. Provision or rotate the complete KV entry
# without granting the operator read, patch, delete or sibling-path access. External
# secret delivery uses a separately scoped reader; this writer does not inherit it.
path "openbank/data/gitops-argocd-readonly" {
  capabilities = ["create", "update"]
}
