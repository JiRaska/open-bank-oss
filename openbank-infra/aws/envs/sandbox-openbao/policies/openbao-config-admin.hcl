# openbao-config-admin — what `tofu apply` in envs/sandbox-openbao needs, and nothing more.
#
# Scoped to the NAMED objects this stack owns. No secret path (openbank/*), no auth-method
# change, no unseal/rekey/root. It may not edit its own policy (read only), so the token cannot
# grant itself more than this file says.
#
# Residual risk, stated rather than hidden: editing openbank-sso-writer is in scope, and any
# identity that can edit a policy another identity holds can widen that identity. That is
# inherent to "administer policies"; the control is that the change is a reviewed PR here and
# the token lives 15 minutes. Adding a policy or role to this stack means adding its path below.

path "sys/policies/acl" {
  capabilities = ["list"]
}

path "sys/policies/acl/openbao-config-admin" {
  capabilities = ["read"]
}

path "sys/policies/acl/openbank-sso-writer" {
  capabilities = ["create", "read", "update"]
}

path "auth/oidc/role" {
  capabilities = ["list"]
}

path "auth/oidc/role/openbao-config-admin" {
  capabilities = ["read"]
}

path "auth/oidc/role/openbank-sso-writer" {
  capabilities = ["create", "read", "update"]
}

# This stack also declares the break-glass policy and role, so a plan has to refresh them. Read only: a
# change to either one stays bootstrap-class (runbook 0027).
path "sys/policies/acl/openbao-breakglass" {
  capabilities = ["read"]
}

path "auth/oidc/role/openbao-breakglass" {
  capabilities = ["read"]
}

# The posture audit reader: refreshed by every plan, changed only with the privileged identity.
path "sys/policies/acl/posture-audit-reader" {
  capabilities = ["read"]
}

path "auth/kubernetes/role/posture-audit-reader" {
  capabilities = ["read"]
}

# Platform review is required to provision or change the transfer owner (runbook 0027).
# Routine plans only refresh the two definitions.
path "sys/policies/acl/openbank-sandbox-transfer-owner" {
  capabilities = ["read"]
}

path "auth/oidc/role/openbank-sandbox-transfer-owner" {
  capabilities = ["read"]
}

# Snapshots (runbook 0044): refreshed by every plan, changed only with the privileged identity.
path "sys/policies/acl/openbao-snapshot" {
  capabilities = ["read"]
}

path "sys/policies/acl/openbao-restore-check" {
  capabilities = ["read"]
}

path "auth/kubernetes/role/openbao-snapshot" {
  capabilities = ["read"]
}

# --- Product-IR signing (ADR-0352) ------------------------------------------------------------
# Bootstrap-class: this block widens the admin's own policy, so the FIRST apply that carries it
# needs a privileged token (runbook 0027, "Product IR signing"). Named objects only.

path "sys/policies/acl/product-ir-sign" {
  capabilities = ["create", "read", "update"]
}

path "sys/policies/acl/product-ir-verify" {
  capabilities = ["create", "read", "update"]
}

# Create + read the key and set its config (exportable/backup/deletion flags). No `delete`:
# deletion_allowed=false is the second lock, this is the first.
path "transit/keys/product-ir-publish" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/product-ir-publish/config" {
  capabilities = ["create", "update"]
}

# ADR-0403 D5: the dual-format keys, same locks as above (no `delete`).
path "transit/keys/product-ir-publish-v2" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/product-ir-publish-v2/config" {
  capabilities = ["create", "update"]
}

path "transit/keys/product-ir-publish-ml-dsa" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/product-ir-publish-ml-dsa/config" {
  capabilities = ["create", "update"]
}

path "auth/kubernetes/role" {
  capabilities = ["list"]
}

path "auth/kubernetes/role/product-catalog-ir-signing" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/billing-ir-verify" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/interest-ir-verify" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/account-ir-verify" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/lending-ir-verify" {
  capabilities = ["create", "read", "update"]
}

# Hosted OAuth administration follows the scoped first apply procedure in runbook 0027.

path "sys/policies/acl/mcp-hosted-oauth" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/mcp-hosted-oauth" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-bank-hosted-chatgpt-assertion" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-bank-hosted-chatgpt-assertion/config" {
  capabilities = ["create", "update"]
}

path "transit/keys/mcp-bank-hosted-chatgpt-dpop" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-bank-hosted-chatgpt-dpop/config" {
  capabilities = ["create", "update"]
}

path "transit/keys/mcp-bank-hosted-claude-assertion" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-bank-hosted-claude-assertion/config" {
  capabilities = ["create", "update"]
}

path "transit/keys/mcp-bank-hosted-claude-dpop" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-bank-hosted-claude-dpop/config" {
  capabilities = ["create", "update"]
}

path "transit/keys/mcp-hosted-oauth-custody" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/mcp-hosted-oauth-custody/config" {
  capabilities = ["create", "update"]
}

# #16898: party tax-id key administration, same locks as above (no `delete`).
path "sys/policies/acl/party-tax-id" {
  capabilities = ["create", "read", "update"]
}

path "auth/kubernetes/role/party-tax-id" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/party-tax-id" {
  capabilities = ["create", "read", "update"]
}

path "transit/keys/party-tax-id/config" {
  capabilities = ["create", "update"]
}
