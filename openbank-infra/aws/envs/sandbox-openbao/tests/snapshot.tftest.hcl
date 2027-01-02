mock_provider "vault" {}

variables {
  operator_subject = "00000000-0000-4000-8000-000000000001"
}

run "snapshot_login_is_narrow" {
  command = plan

  assert {
    condition = trimspace(vault_policy.openbao_snapshot.policy) == trimspace(<<-EXPECTED
      path "sys/storage/raft/snapshot" {
        capabilities = ["read"]
      }
    EXPECTED
    )
    error_message = "The snapshot login may read a snapshot and nothing else; update would allow a restore."
  }

  assert {
    condition = (
      toset(vault_kubernetes_auth_backend_role.openbao_snapshot.bound_service_account_names) == toset(["openbao-snapshot"]) &&
      toset(vault_kubernetes_auth_backend_role.openbao_snapshot.bound_service_account_namespaces) == toset(["vault"]) &&
      toset(vault_kubernetes_auth_backend_role.openbao_snapshot.token_policies) == toset(["openbao-snapshot"]) &&
      vault_kubernetes_auth_backend_role.openbao_snapshot.token_no_default_policy &&
      vault_kubernetes_auth_backend_role.openbao_snapshot.token_max_ttl == 300
    )
    error_message = "Bind the snapshot login to its own service account, without the default policy, for five minutes."
  }
}
