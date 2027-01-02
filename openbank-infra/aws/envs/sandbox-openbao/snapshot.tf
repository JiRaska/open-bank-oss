# Daily snapshot (runbook 0044). The job may download a snapshot, which the barrier encrypts, and nothing
# else: no secret path, no restore.
resource "vault_policy" "openbao_snapshot" {
  name   = "openbao-snapshot"
  policy = <<-HCL
    path "sys/storage/raft/snapshot" {
      capabilities = ["read"]
    }
  HCL
}

resource "vault_kubernetes_auth_backend_role" "openbao_snapshot" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "openbao-snapshot"
  bound_service_account_names      = ["openbao-snapshot"]
  bound_service_account_namespaces = ["vault"]
  token_policies                   = [vault_policy.openbao_snapshot.name]
  token_no_default_policy          = true
  token_ttl                        = 300
  token_max_ttl                    = 300
}

# For the restore test only. No role carries it: the operator mints one short-lived token before the
# snapshot, and that token is then valid in the restored copy, so the test needs no root token.
resource "vault_policy" "openbao_restore_check" {
  name   = "openbao-restore-check"
  policy = <<-HCL
    path "${local.transit_mount}/encrypt/party-tax-id" {
      capabilities = ["update"]
    }
    path "${local.transit_mount}/decrypt/party-tax-id" {
      capabilities = ["update"]
    }
    path "openbank/data/party-tax-id" {
      capabilities = ["read"]
    }
  HCL
}
