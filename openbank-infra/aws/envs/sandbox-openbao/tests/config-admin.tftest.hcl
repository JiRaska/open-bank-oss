# The routine login has to refresh these definitions and must never be able to change them.
mock_provider "vault" {}

variables {
  operator_subject = "00000000-0000-4000-8000-000000000001"
}

run "config_admin_only_reads_privileged_definitions" {
  command = plan

  assert {
    condition = alltrue([
      for path in [
        "sys/policies/acl/openbao-breakglass",
        "auth/oidc/role/openbao-breakglass",
        "sys/policies/acl/posture-audit-reader",
        "auth/kubernetes/role/posture-audit-reader",
      ] :
      try(regex("(?m)^path \"${path}\" \\{\\s*capabilities = \\[([^]]*)\\]", vault_policy.config_admin.policy)[0], "") == "\"read\""
    ])
    error_message = "openbao-config-admin must hold exactly `read` on the break-glass and posture audit definitions."
  }

  assert {
    condition     = length(regexall("(?m)^path \"[^\"]*(?:breakglass|posture)[^\"]*\"", vault_policy.config_admin.policy)) == 4
    error_message = "No other break-glass or posture audit path may be granted to openbao-config-admin."
  }

  assert {
    condition     = length(regexall("(?m)^path \"[^\"]*[*+][^\"]*\"", vault_policy.config_admin.policy)) == 0
    error_message = "openbao-config-admin names its objects; a wildcard path would widen it unseen."
  }
}
