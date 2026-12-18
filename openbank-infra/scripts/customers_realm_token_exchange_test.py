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
        self.clients = {c["clientId"]: c for c in json.loads(TEMPLATE.read_text())["clients"]}
        settings = self.clients["realm-management"]["authorizationSettings"]
        self.resources = {r["name"]: {s["name"] for s in r["scopes"]} for r in settings["resources"]}
        self.policies = {p["name"]: p for p in settings["policies"]}

    def test_only_the_webauthn_client_may_exchange_and_only_for_the_app(self):
        app_resource = f"client.resource.{self.clients['openbank-app']['id']}"
        granted = set()
        for permission in self.policies.values():
            if permission["type"] != "scope":
                continue
            config = {k: json.loads(v) for k, v in permission["config"].items()}
            self.assertTrue(config.get("applyPolicies"), f"{permission['name']} has no policy")
            self.assertEqual(permission["logic"], "POSITIVE")
            for name in config["applyPolicies"]:
                policy = self.policies[name]
                self.assertEqual((policy["type"], policy["logic"]), ("client", "POSITIVE"))
                for client in json.loads(policy["config"]["clients"]):
                    for resource in config["resources"]:
                        for scope in config["scopes"]:
                            self.assertIn(scope, self.resources[resource])
                            granted.add((client, resource, scope))
        self.assertEqual(granted, {
            ("openbank-edge-webauthn", app_resource, "token-exchange"),
            ("openbank-edge-webauthn", "Users", "impersonate"),
        })

    def test_keycloak_finds_permissions_by_their_fixed_names(self):
        app_id = self.clients["openbank-app"]["id"]
        self.assertIn(f"token-exchange.permission.client.{app_id}", self.policies)
        self.assertIn("admin-impersonating.permission.users", self.policies)


if __name__ == "__main__":
    unittest.main()
