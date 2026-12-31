# ADR-0252: the fixture owner replaces each complete KV v2 entry. External Secrets
# reads the entries separately. Keep the values out of the OpenTofu state.
resource "vault_policy" "sandbox_transfer_owner" {
  name   = "openbank-sandbox-transfer-owner"
  policy = <<-POLICY
    path "openbank/data/synthetic-transfer/service-binding" {
      capabilities = ["create", "update"]
    }
    path "openbank/data/synthetic-transfer/journey" {
      capabilities = ["create", "update"]
    }
  POLICY
}

# Match the sandbox SSO writer's operator binding, MFA step-up and session limit.
resource "vault_jwt_auth_backend_role" "sandbox_transfer_owner" {
  backend               = "oidc"
  role_name             = "openbank-sandbox-transfer-owner"
  role_type             = "oidc"
  user_claim            = "sub"
  bound_subject         = var.operator_subject
  bound_claims_type     = "string"
  bound_claims          = { acr = "mfa" }
  bound_audiences       = ["openbao"]
  oidc_scopes           = ["openid", "profile"]
  allowed_redirect_uris = local.oidc_redirect_uris
  token_policies        = ["default", vault_policy.sandbox_transfer_owner.name]
  token_ttl             = 900
  token_max_ttl         = 900
}
