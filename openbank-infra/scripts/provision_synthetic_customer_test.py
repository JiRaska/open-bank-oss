# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

import base64
import json
import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "openbank-infra/scripts/provision-synthetic-customer.sh"
TEMPLATE = ROOT / "openbank-infra/gitops/components/keycloak/customers-realm-template.json"
PERSONA_TEMPLATE = ROOT / "openbank-infra/sandbox/synthetic-transfer/customer-persona.json"
PARTY_ID = "94444444-5555-4666-8777-888888888888"
TRANSFER = "openbank-synthetic-transfer"


class SyntheticTransferCustomerTest(unittest.TestCase):
    def test_standalone_identity_is_disabled_and_shared_realm_has_no_dependency(self):
        shared = json.loads(TEMPLATE.read_text())
        self.assertNotIn(TRANSFER, [c["clientId"] for c in shared["clients"]])
        self.assertNotIn(TRANSFER, [u.get("serviceAccountClientId") for u in shared["users"]])
        self.assertNotIn(TRANSFER, [s.get("client") for s in shared["scopeMappings"]])
        realm = json.loads(PERSONA_TEMPLATE.read_text())
        transfer, = [c for c in realm["clients"] if c["clientId"] == TRANSFER]
        retail, = [c for c in shared["clients"] if c["clientId"] == "openbank-synthetic-retail"]
        user, = [u for u in realm["users"] if u["serviceAccountClientId"] == TRANSFER]
        scope, = [s for s in realm["scopeMappings"] if s.get("client") == TRANSFER]
        self.assertIs(transfer["enabled"], False)
        self.assertIs(retail["enabled"], True)
        self.assertNotIn("secret", transfer)
        self.assertEqual(transfer["defaultClientScopes"], [])
        self.assertEqual(transfer["optionalClientScopes"], [])
        source_map = ROOT / "openbank-libs/governance/keycloak-realm-import-secret-sources.yaml"
        self.assertNotIn("SYNTHETIC_TRANSFER_CLIENT_SECRET", source_map.read_text())
        self.assertIn("secret", retail)
        audience_mapper, = [m for m in transfer["protocolMappers"] if m["name"] == "openbank-edge-audience"]
        self.assertEqual(audience_mapper["protocolMapper"], "oidc-audience-mapper")
        self.assertEqual(audience_mapper["config"]["included.custom.audience"], "openbank-edge")
        self.assertNotIn("included.client.audience", audience_mapper["config"])
        self.assertEqual(user["username"], f"service-account-{TRANSFER}")
        self.assertIs(user["enabled"], False)
        self.assertEqual(user["attributes"]["party_id"], ["00000000-0000-0000-0000-000000000000"])
        self.assertEqual(user["realmRoles"], ["ROLE_CUSTOMER"])
        self.assertEqual(scope["roles"], ["ROLE_CUSTOMER"])

    def run_provision(self, settings, legal_name="OpenBank Synthetic Customer transfer"):
        settings = settings.copy()
        with tempfile.TemporaryDirectory() as work:
            scratch = pathlib.Path(work)
            log = scratch / "calls"
            fixtures = {
                "kubectl": """#!/usr/bin/env bash
printf '%s\n' "$*" >>"$CALLS"
case "$*" in
  *"config current-context"*) echo "$TEST_CONTEXT" ;;
  *port-forward*) exec /bin/sleep 15 ;;
  *'get secret openbao-tls'*) printf '%s' LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0tCg== ;;
  *'get pods'*) echo keycloak-mock ;;
  *'config credentials'*) cat >/dev/null ;;
  *'get clients/transfer-client/service-account-user'*'--fields id'*) echo transfer-user ;;
  *'get clients/transfer-client/service-account-user'*) printf '%s\n' "$TRANSFER_USER_JSON" ;;
  *'get clients/transfer-client/scope-mappings/realm'*) echo '[{"name":"ROLE_CUSTOMER"}]' ;;
  *'get clients/transfer-client/scope-mappings'*) echo '{"realmMappings":[{"name":"ROLE_CUSTOMER"}]}' ;;
  *'get clients/transfer-client/default-client-scopes'*|*'get clients/transfer-client/optional-client-scopes'*) echo '[]' ;;
  *'get clients/transfer-client/protocol-mappers/models'*'--fields name'*) jq -r '.[].name' <<<"$TRANSFER_MAPPERS_JSON" ;;
  *'get clients/transfer-client/protocol-mappers/models'*) printf '%s\n' "$TRANSFER_MAPPERS_JSON" ;;
  *'get clients/transfer-client/client-secret'*) echo mock-client-secret ;;
  *'get clients/transfer-client'*) printf '%s\n' "$TRANSFER_CLIENT_JSON" ;;
  *'get clients'*) echo '[{"id":"retail-client","clientId":"openbank-synthetic-retail"},{"id":"transfer-client","clientId":"openbank-synthetic-transfer"}]' ;;
  *'get users/transfer-user/role-mappings/realm'*) echo ROLE_CUSTOMER ;;
  *'add-roles'*|*'update users/transfer-user'*|*'update clients/transfer-client'*) : ;;
  *) exit 98 ;;
esac
""",
                "curl": """#!/usr/bin/env bash
printf '%s\n' "$*" >>"$CALLS"
cat >/dev/null
case "$*" in
  *'/token'*) printf '%s\n' "$TOKEN_JSON" ;;
  *) printf '%s\n' "$PARTY_JSON" ;;
esac
""",
                "bao": """#!/usr/bin/env bash
printf 'bao %s\n' "$*" >>"$CALLS"
case "$*" in
  'login '*) echo mock-login-token ;;
  'kv get '*|'kv put '*)
    # #18710: the local CLI reaches OpenBao over TLS, verifying against the listener's CA.
    if [[ "${BAO_ADDR:-}" == http://* ]] || { [[ -n "${BAO_ADDR:-}" ]] && ! grep -q 'BEGIN CERTIFICATE' "${BAO_CACERT:-/dev/null}"; }; then exit 93; fi
    [[ "${BAO_TOKEN:-}" == "$EXPECTED_BAO_TOKEN" ]] || exit 96
    case "$*" in
      'kv get '*)
        if IFS= read -r line || [[ -n "$line" ]]; then exit 95; fi
        printf '%s\n' "$REALM_ENTRY_JSON"
        ;;
      'kv put -cas='*) cat >"$REALM_WRITE"; exit "$KV_WRITE_STATUS" ;;
      'kv put '*) [[ "$(cat)" == mock-client-secret ]] || exit 94 ;;
    esac
    ;;
  *) exit 98 ;;
esac
""",
                "sleep": "#!/usr/bin/env bash\nexit 0\n",
            }
            for name, body in fixtures.items():
                path = scratch / name
                path.write_text(body)
                path.chmod(0o755)
            realm = json.loads(TEMPLATE.read_text())
            transfer, = json.loads(PERSONA_TEMPLATE.read_text())["clients"]
            claims = {
                "iss": "https://kc.open-bank.tech/realms/openbank-customers",
                "preferred_username": f"service-account-{TRANSFER}", "party_id": PARTY_ID,
                "realm_access": {"roles": ["ROLE_CUSTOMER"]}, "azp": TRANSFER,
                "sub": "synthetic-test", "aud": "openbank-edge",
            }
            claims.update(json.loads(settings.pop("TEST_CLAIMS", "{}")))
            token_payload = base64.urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
            env = {
                "PATH": f"{scratch}:{os.environ['PATH']}",
                "PERSONA": "transfer",
                "TEST_CONTEXT": "openbank-sandbox",
                "CALLS": str(log),
                "KC_ADMIN_USER": "mock-admin",
                "KC_ADMIN_PASSWORD": "mock-password",
                "VAULT_TOKEN": "mock-vault-token",
                "EXPECTED_BAO_TOKEN": "mock-vault-token",
                "TRANSFER_USER_JSON": json.dumps({"enabled": False, "attributes": {"party_id": ["other-party"]}}),
                "TRANSFER_MAPPERS_JSON": json.dumps(transfer["protocolMappers"]),
                "TRANSFER_CLIENT_JSON": json.dumps(transfer),
                "TOKEN_JSON": json.dumps({"access_token": f"mock.{token_payload}.signature"}),
                "REALM_ENTRY_JSON": json.dumps({"data": {"data": {"openbank-customers-realm.json": json.dumps(realm)},
                                                         "metadata": {"version": 7}}}),
                "REALM_WRITE": str(scratch / "realm-write"),
                "KV_WRITE_STATUS": "0",
                "PARTY_JSON": json.dumps(
                    dict(id=PARTY_ID, classification="SYNTHETIC", status="ACTIVE",
                         partyType="INDIVIDUAL", legalName=legal_name),
                ),
                **settings,
            }
            result = subprocess.run(
                ["bash", str(SCRIPT)], cwd=ROOT, env=env, capture_output=True, text=True, timeout=10,
            )
            self.realm_write = (scratch / "realm-write").read_text() if (scratch / "realm-write").exists() else None
            return result, log.read_text() if log.exists() else ""

    def test_refuses_missing_approval_or_existing_party_before_access(self):
        for settings, reason in [
            ({}, "ENABLE_TRANSFER_PERSONA=1"),
            ({"ENABLE_TRANSFER_PERSONA": "1"}, "existing transfer SYNTHETIC_PARTY_ID"),
            ({"ENABLE_TRANSFER_PERSONA": "1", "PERSONA": "retail"}, "requires PERSONA=transfer"),
        ]:
            with self.subTest(settings=settings):
                result, calls = self.run_provision(settings)
                self.assertEqual(result.returncode, 1)
                self.assertIn(reason, result.stderr)
                self.assertEqual(calls, "")

    def test_refuses_other_context_before_reaching_party_or_keycloak(self):
        result, calls = self.run_provision({
            "ENABLE_TRANSFER_PERSONA": "1", "SYNTHETIC_PARTY_ID": PARTY_ID,
            "PARTY_ADMIN_TOKEN": "mock-token", "TEST_CONTEXT": "another-context",
        })
        self.assertEqual(result.returncode, 1)
        self.assertIn("requires the openbank-sandbox context", result.stderr)
        self.assertEqual(calls, "config current-context\n")

    def test_refuses_retail_party_without_mutating_identity(self):
        result, calls = self.run_provision({
            "ENABLE_TRANSFER_PERSONA": "1", "SYNTHETIC_PARTY_ID": PARTY_ID, "PARTY_ADMIN_TOKEN": "mock-token",
        }, legal_name="OpenBank Synthetic Customer retail")
        self.assertEqual(result.returncode, 1)
        self.assertIn("not the active dedicated transfer fixture", result.stderr)
        self.assertNotIn("get pods", calls)
        self.assertNotIn("POST", calls)

    def test_exact_client_match_refuses_rebinding_without_writes(self):
        result, calls = self.run_provision({
            "ENABLE_TRANSFER_PERSONA": "1", "SYNTHETIC_PARTY_ID": PARTY_ID, "PARTY_ADMIN_TOKEN": "mock-token",
        })
        self.assertEqual(result.returncode, 1)
        self.assertIn("already bound to another party", result.stderr)
        self.assertIn("get clients/transfer-client/service-account-user", calls)
        self.assertNotIn("clients/retail-client", calls)
        self.assertNotIn("create ", calls)
        self.assertNotIn("update ", calls)
        self.assertNotIn("POST", calls)


    def approved(self, **overrides):
        return {
            "ENABLE_TRANSFER_PERSONA": "1", "SYNTHETIC_PARTY_ID": PARTY_ID, "PARTY_ADMIN_TOKEN": "mock-token",
            "TRANSFER_USER_JSON": json.dumps({"enabled": False, "attributes": {"party_id": [PARTY_ID]}}),
            **overrides,
        }

    def test_bad_token_scope_restores_disabled_state_without_writing_secrets(self):
        result, calls = self.run_provision(self.approved(TEST_CLAIMS=json.dumps({"aud": ["openbank-edge", "extra"]})))
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("scope does not match", result.stderr)
        self.assertIn("update clients/transfer-client -r openbank-customers -s enabled=true", calls)
        self.assertIn("update clients/transfer-client -r openbank-customers -s enabled=false", calls)
        self.assertIn("update users/transfer-user -r openbank-customers -s enabled=false", calls)
        self.assertNotIn("bao kv put", calls)
        self.assertIsNone(self.realm_write)

    def test_exact_token_is_verified_before_committing_the_versioned_realm(self):
        result, calls = self.run_provision(self.approved())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertLess(calls.index("/openid-connect/token"), calls.index("bao kv put"))
        self.assertIn("bao kv put -cas=7", calls)
        self.assertNotIn("enabled=false", calls)
        realm = json.loads(json.loads(self.realm_write)["openbank-customers-realm.json"])
        transfer, = [c for c in realm["clients"] if c["clientId"] == TRANSFER]
        user, = [u for u in realm["users"] if u.get("serviceAccountClientId") == TRANSFER]
        self.assertIs(transfer["enabled"], True)
        self.assertEqual(user["attributes"]["party_id"], [PARTY_ID])

    def test_local_openbao_uses_login_token_for_auth_and_preserves_stdin(self):
        result, calls = self.run_provision(self.approved(
            VAULT_TOKEN="", EXPECTED_BAO_TOKEN="mock-login-token",
        ))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("bao login -method=oidc -token-only", calls)
        self.assertNotIn("mock-login-token", calls + result.stdout + result.stderr)
        self.assertNotIn("mock-client-secret", calls + result.stdout + result.stderr)
        realm = json.loads(json.loads(self.realm_write)["openbank-customers-realm.json"])
        transfer, = [c for c in realm["clients"] if c["clientId"] == TRANSFER]
        self.assertEqual(transfer["secret"], "mock-client-secret")

    def test_stale_client_audience_mapper_fails_with_delete_remedy(self):
        transfer, = json.loads(PERSONA_TEMPLATE.read_text())["clients"]
        stale = []
        for mapper in transfer["protocolMappers"]:
            mapper = json.loads(json.dumps(mapper))
            if mapper["name"] == "openbank-edge-audience":
                mapper["config"] = {
                    "included.client.audience": "openbank-edge",
                    "id.token.claim": "false",
                    "access.token.claim": "true",
                }
            stale.append(mapper)
        result, calls = self.run_provision(self.approved(TRANSFER_MAPPERS_JSON=json.dumps(stale)))
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("stale audience mapper", result.stderr)
        self.assertIn("delete the stale openbank-edge-audience mapper", result.stderr)
        self.assertNotIn("bao kv put", calls)
        self.assertIsNone(self.realm_write)

    def test_repeat_for_same_enabled_fixture_preserves_live_state(self):
        transfer, = json.loads(PERSONA_TEMPLATE.read_text())["clients"]
        live_client = dict(transfer, enabled=True)
        live_user = {"enabled": True, "attributes": {"party_id": [PARTY_ID]}}
        result, calls = self.run_provision(self.approved(
            TRANSFER_CLIENT_JSON=json.dumps(live_client), TRANSFER_USER_JSON=json.dumps(live_user),
        ))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("-s enabled", calls)
        self.assertNotIn("create clients", calls)
        self.assertIn("bao kv put -cas=7", calls)

    def test_wrong_issuer_refuses_before_sandbox_access(self):
        result, calls = self.run_provision(self.approved(PUBLIC_ISSUER="https://example.invalid/realms/test"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("requires the sandbox customers issuer", result.stderr)
        self.assertEqual(calls, "")

    def test_failed_versioned_write_restores_disabled_state(self):
        result, calls = self.run_provision(self.approved(KV_WRITE_STATUS="1"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("bao kv put -cas=7", calls)
        self.assertIn("update clients/transfer-client -r openbank-customers -s enabled=false", calls)


if __name__ == "__main__":
    unittest.main()
