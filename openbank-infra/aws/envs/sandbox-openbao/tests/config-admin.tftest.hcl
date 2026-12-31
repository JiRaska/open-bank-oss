# The routine login has to refresh the break-glass definitions and must never be able to change them.
mock_provider "vault" {}

variables {
  operator_subject = "00000000-0000-4000-8000-000000000001"
}

run "config_admin_reads_breakglass_only" {
  command = plan

  assert {
    condition = alltrue([
      for path in ["sys/policies/acl/openbao-breakglass", "auth/oidc/role/openbao-breakglass"] :
      try(regex("(?m)^path \"${path}\" \\{\\s*capabilities = \\[([^]]*)\\]", vault_policy.config_admin.policy)[0], "") == "\"read\""
    ])
    error_message = "openbao-config-admin must hold exactly `read` on the break-glass policy and role."
  }

  assert {
    condition     = length(regexall("(?m)^path \"[^\"]*breakglass[^\"]*\"", vault_policy.config_admin.policy)) == 2
    error_message = "No other break-glass path may be granted to openbao-config-admin."
  }

  assert {
    condition     = length(regexall("(?m)^path \"[^\"]*[*+][^\"]*\"", vault_policy.config_admin.policy)) == 0
    error_message = "openbao-config-admin names its objects; a wildcard path would widen it unseen."
  }
}
