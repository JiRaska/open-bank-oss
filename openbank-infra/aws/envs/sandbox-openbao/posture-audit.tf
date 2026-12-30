resource "vault_policy" "posture_audit_reader" {
  name   = "posture-audit-reader"
  policy = <<-HCL
    path "sys/audit" {
      capabilities = ["read", "sudo"]
    }
  HCL
}

resource "vault_kubernetes_auth_backend_role" "posture_audit_reader" {
  backend                          = local.kubernetes_auth_path
  role_name                        = "posture-audit-reader"
  bound_service_account_names      = ["posture-audit-reader"]
  bound_service_account_namespaces = ["vault"]
  token_policies                   = [vault_policy.posture_audit_reader.name]
  token_no_default_policy          = true
  token_ttl                        = 60
  token_max_ttl                    = 60
}
