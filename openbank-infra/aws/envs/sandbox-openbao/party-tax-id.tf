# #16898: seals parties.tax_id. The workload can encrypt and decrypt with this one key and nothing else:
# it cannot create, rotate, export or delete it. Deleting it would make every sealed tax id unreadable.
resource "vault_transit_secret_backend_key" "party_tax_id" {
  backend                = local.transit_mount
  name                   = "party-tax-id"
  type                   = "aes256-gcm96"
  derived                = false
  exportable             = false
  allow_plaintext_backup = false
  deletion_allowed       = false
}

resource "vault_policy" "party_tax_id" {
  name = "party-tax-id"
  policy = join("\n", [
    for operation in ["encrypt", "decrypt"] :
    "path \"${local.transit_mount}/${operation}/${vault_transit_secret_backend_key.party_tax_id.name}\" { capabilities = [\"update\"] }"
  ])
}

resource "vault_kubernetes_auth_backend_role" "party_tax_id" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "party-tax-id"
  bound_service_account_names      = ["party-service"]
  bound_service_account_namespaces = ["party"]
  token_policies                   = [vault_policy.party_tax_id.name]
  token_ttl                        = 600
  token_max_ttl                    = 600
}
