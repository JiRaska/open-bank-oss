# Product-IR signing (ADR-0352): the Transit key that signs an IR-bearing product revision's
# canonical hash, and the identities allowed to use it.
#
#   product-catalog  (accounts) — sign   (role product-catalog-ir-signing)
#   billing-service  (billing)  — verify (role billing-ir-verify)
#   interest-service (interest) — verify (role interest-ir-verify)
#   account-service  (accounts) — verify (role account-ir-verify)
#   lending-service  (lending)  — verify (role lending-ir-verify)
#
# The role names are the services' application defaults; the ServiceAccounts are the dedicated
# ones in each service's gitops manifest. NOBODY gets create/update on transit/keys/* — the key
# exists only because this stack declares it, so it cannot be rotated, exported or deleted by a
# workload.
#
# The `transit` mount itself is deliberately NOT managed here: it may already exist (other
# Transit keys live on it), and a tofu-managed mount would either fail to create or, worse, be
# destroyed with this stack. The apply procedure enables it idempotently first (runbook 0027).

locals {
  transit_mount  = "transit"
  product_ir_key = "product-ir-publish"
  # ADR-0403 D5: the dual format's FRESH classical key (the dual-required key marker) and its
  # ML-DSA-87 partner. Created inert: nothing signs with them until product-catalog's
  # openbank.catalog.ir-signing.format is flipped to `dual`.
  product_ir_key_v2     = "product-ir-publish-v2"
  product_ir_ml_dsa_key = "product-ir-publish-ml-dsa"
  kubernetes_auth_path  = "kubernetes"
}

resource "vault_transit_secret_backend_key" "product_ir_publish" {
  backend                = local.transit_mount
  name                   = local.product_ir_key
  type                   = "ed25519"
  exportable             = false
  allow_plaintext_backup = false
  deletion_allowed       = false
}

resource "vault_transit_secret_backend_key" "product_ir_publish_v2" {
  backend                = local.transit_mount
  name                   = local.product_ir_key_v2
  type                   = "ed25519"
  exportable             = false
  allow_plaintext_backup = false
  deletion_allowed       = false
}

# OpenBao 2.7.0+ Transit key type `mldsa-87` (pure FIPS 204 ML-DSA-87). The provider passes `type`
# through unvalidated; the HashiCorp Vault spelling (`ml-dsa` + `parameter_set`) is NOT accepted by
# OpenBao. Verification is local, against the public key pinned in product-catalog's config, so no
# workload is granted transit/verify on this key.
resource "vault_transit_secret_backend_key" "product_ir_publish_ml_dsa" {
  backend                = local.transit_mount
  name                   = local.product_ir_ml_dsa_key
  type                   = "mldsa-87"
  exportable             = false
  allow_plaintext_backup = false
  deletion_allowed       = false
}

resource "vault_policy" "product_ir_sign" {
  name   = "product-ir-sign"
  policy = file("${path.module}/policies/product-ir-sign.hcl")
}

resource "vault_policy" "product_ir_verify" {
  name   = "product-ir-verify"
  policy = file("${path.module}/policies/product-ir-verify.hcl")
}

resource "vault_kubernetes_auth_backend_role" "product_catalog_ir_signing" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "product-catalog-ir-signing"
  bound_service_account_names      = ["product-catalog"]
  bound_service_account_namespaces = ["accounts"]
  token_policies                   = [vault_policy.product_ir_sign.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}

resource "vault_kubernetes_auth_backend_role" "billing_ir_verify" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "billing-ir-verify"
  bound_service_account_names      = ["billing-service"]
  bound_service_account_namespaces = ["billing"]
  token_policies                   = [vault_policy.product_ir_verify.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}

resource "vault_kubernetes_auth_backend_role" "interest_ir_verify" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "interest-ir-verify"
  bound_service_account_names      = ["interest-service"]
  bound_service_account_namespaces = ["interest"]
  token_policies                   = [vault_policy.product_ir_verify.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}

resource "vault_kubernetes_auth_backend_role" "account_ir_verify" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "account-ir-verify"
  bound_service_account_names      = ["account-service"]
  bound_service_account_namespaces = ["accounts"]
  token_policies                   = [vault_policy.product_ir_verify.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}

resource "vault_kubernetes_auth_backend_role" "lending_ir_verify" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "lending-ir-verify"
  bound_service_account_names      = ["lending-service"]
  bound_service_account_namespaces = ["lending"]
  token_policies                   = [vault_policy.product_ir_verify.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}
