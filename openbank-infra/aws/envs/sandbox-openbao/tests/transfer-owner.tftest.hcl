# A local plan exercises the actual sandbox module, without a live OpenBao login.
mock_provider "vault" {}

variables {
  operator_subject = "00000000-0000-4000-8000-000000000001"
}

run "synthetic_transfer_owner" {
  command = plan

  assert {
    condition = (
      vault_policy.sandbox_transfer_owner.name == "openbank-sandbox-transfer-owner" &&
      trimspace(vault_policy.sandbox_transfer_owner.policy) == trimspace(<<-EXPECTED
        path "openbank/data/synthetic-transfer/service-binding" {
          capabilities = ["create", "update"]
        }
        path "openbank/data/synthetic-transfer/journey" {
          capabilities = ["create", "update"]
        }
      EXPECTED
      )
    )
    error_message = "The transfer owner may only create and update the two dedicated KV v2 entries."
  }

  assert {
    condition = (
      vault_jwt_auth_backend_role.sandbox_transfer_owner.role_name == vault_policy.sandbox_transfer_owner.name &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.backend == "oidc" &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.role_type == "oidc" &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.user_claim == "sub" &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.bound_subject == var.operator_subject &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.bound_claims_type == "string" &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.bound_claims == tomap({ acr = "mfa" }) &&
      toset(vault_jwt_auth_backend_role.sandbox_transfer_owner.bound_audiences) == toset(["openbao"]) &&
      toset(vault_jwt_auth_backend_role.sandbox_transfer_owner.allowed_redirect_uris) == toset(local.oidc_redirect_uris) &&
      toset(vault_jwt_auth_backend_role.sandbox_transfer_owner.oidc_scopes) == toset(["openid", "profile"]) &&
      toset(vault_jwt_auth_backend_role.sandbox_transfer_owner.token_policies) == toset(["default", vault_policy.sandbox_transfer_owner.name]) &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.token_ttl == 900 &&
      vault_jwt_auth_backend_role.sandbox_transfer_owner.token_max_ttl == 900
    )
    error_message = "Require the sandbox operator, MFA, approved OIDC client and only the 15-minute transfer owner grant."
  }

  assert {
    condition = strcontains(vault_policy.config_admin.policy, trimspace(<<-EXPECTED
      path "sys/policies/acl/openbank-sandbox-transfer-owner" {
        capabilities = ["read"]
      }

      path "auth/oidc/role/openbank-sandbox-transfer-owner" {
        capabilities = ["read"]
      }
    EXPECTED
    ))
    error_message = "Routine plans must be able to refresh both transfer owner definitions with read-only access."
  }

  # Pin the consumers independently of the ACL. Moving a consumer must prompt review.
  assert {
    condition = (
      yamldecode(file("${path.module}/../../../gitops/components/external-secrets/clustersecretstore.yaml")).spec.provider.vault.path == "openbank" &&
      yamldecode(file("${path.module}/../../../gitops/components/external-secrets/clustersecretstore.yaml")).spec.provider.vault.version == "v2" &&
      yamldecode(file("${path.module}/../../../gitops/components/external-secrets/clustersecretstore.yaml")).metadata.name == "vault-kv" &&
      toset([
        for doc in split("\n---", file("${path.module}/../../../gitops/components/sandbox-synthetic-transfer/service-bindings-externalsecrets.yaml")) :
        yamldecode(doc).metadata.namespace
      ]) == toset(["customer-edge", "ledger", "accounts"]) &&
      alltrue([
        for doc in split("\n---", file("${path.module}/../../../gitops/components/sandbox-synthetic-transfer/service-bindings-externalsecrets.yaml")) :
        yamldecode(doc).spec.secretStoreRef.name == "vault-kv" &&
        toset([for row in yamldecode(doc).spec.data : row.remoteRef.key]) == toset(["synthetic-transfer/service-binding"])
      ]) &&
      yamldecode(file("${path.module}/../../../gitops/components/sandbox-synthetic-transfer/externalsecret.yaml")).spec.secretStoreRef.name == "vault-kv" &&
      toset([for row in yamldecode(file("${path.module}/../../../gitops/components/sandbox-synthetic-transfer/externalsecret.yaml")).spec.data : row.remoteRef.key]) == toset(["keycloak/synthetic-transfer", "synthetic-transfer/journey"])
    )
    error_message = "Check the KV v2 mount and transfer consumers. The identity entry belongs to a separate owner."
  }
}
