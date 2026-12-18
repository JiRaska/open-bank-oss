#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""The customers realm lets exactly one client mint a customer session (issue #19247).

After a passkey login customer-edge exchanges for a token of the customer. Keycloak requires two
permissions for that: `impersonate` on Users and `token-exchange` on the audience client, whose
resource is named by that client's id. Both must be bound to the WebAuthn client only. A permission
with no policy, or a resource naming another id, imports cleanly and is wrong either way.

Run: python3 -m unittest discover -s openbank-infra/scripts -p '*_test.py'
"""

import json
import pathlib
import unittest

REPO = pathlib.Path(__file__).resolve().parents[2]
TEMPLATE = REPO / "openbank-infra/gitops/components/keycloak/customers-realm-template.json"


class PasskeyTokenExchangePermission(unittest.TestCase):
    def setUp(self):
        doc = json.loads(TEMPLATE.read_text())
        self.clients = {c["clientId"]: c for c in doc["clients"]}
        self.admin_roles = {r["name"]: r for r in doc["roles"]["client"]["realm-management"]}
        self.settings = settings = self.clients["realm-management"]["authorizationSettings"]
        self.resources = {r["name"]: {s["name"] for s in r["scopes"]} for r in settings["resources"]}

    def test_permissions_are_enforced(self):
        """DISABLED or PERMISSIVE lets every confidential client act for a customer. Keycloak 26.8
        enforces the block even without authorizationServicesEnabled; the flag states the intent."""
        self.assertIs(self.clients["realm-management"]["authorizationServicesEnabled"], True)
        self.assertEqual(self.settings["policyEnforcementMode"], "ENFORCING")
        self.assertEqual(self.settings["decisionStrategy"], "UNANIMOUS")
        self.assertIs(self.settings["allowRemoteResourceManagement"], False)

    def test_exactly_one_client_and_two_grants(self):
        """The whole policy list is compared: any extra, empty or widened entry is a new grant."""
        app = self.clients["openbank-app"]["id"]

        def permission(name, resource, scope):
            return {"name": name, "type": "scope", "logic": "POSITIVE", "decisionStrategy": "UNANIMOUS",
                    "config": {"resources": [resource], "scopes": [scope],
                               "applyPolicies": ["edge-webauthn-tx"]}}

        declared = [{**p, "config": {k: json.loads(v) for k, v in p["config"].items()}}
                    for p in self.settings["policies"]]
        self.assertEqual(declared, [
            {"name": "edge-webauthn-tx", "type": "client", "logic": "POSITIVE",
             "decisionStrategy": "UNANIMOUS", "config": {"clients": ["openbank-edge-webauthn"]}},
            permission(f"token-exchange.permission.client.{app}", f"client.resource.{app}", "token-exchange"),
            permission("admin-impersonating.permission.users", "Users", "impersonate"),
        ])
        self.assertEqual(set(self.resources), {f"client.resource.{app}", "Users"})

    def test_resources_carry_every_scope_keycloak_manages(self):
        """With fewer, the admin API answers 400 when an operator opens these permissions."""
        app = self.clients["openbank-app"]["id"]
        self.assertEqual(self.resources[f"client.resource.{app}"], {
            "view", "manage", "configure", "map-roles", "map-roles-client-scope",
            "map-roles-composite", "token-exchange"})
        self.assertEqual(self.resources["Users"], {
            "view", "manage", "map-roles", "manage-group-membership", "impersonate", "user-impersonated"})

    def test_realm_admin_keeps_every_admin_role(self):
        """Once the template declares realm-management, Keycloak no longer completes realm-admin
        with the roles the `users` section already referenced."""
        composites = self.admin_roles["realm-admin"]["composites"]["client"]["realm-management"]
        self.assertEqual(set(composites), set(self.admin_roles) - {"realm-admin"})
        self.assertLessEqual({"impersonation", "manage-users", "view-users"}, set(composites))


if __name__ == "__main__":
    unittest.main()
