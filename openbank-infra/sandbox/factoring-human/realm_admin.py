# SPDX-License-Identifier: Apache-2.0
"""Server-side Keycloak Admin REST adapter. Expects a realm-local client with verified TLS."""

from urllib.parse import urlsplit

from pilot import REALM, TTL_SECONDS, canonical_id, origin


class RealmAdmin:
    realm = REALM

    def __init__(self, client, config):
        self.issuer = config["issuer"]
        authority = self.issuer.removesuffix("/realms/" + REALM)
        if (
            not self.issuer.endswith("/realms/" + REALM)
            or not origin(authority).startswith("factoring-lab-")
            or client.base_url != authority + "/admin/realms/" + REALM
            or client.dedicated_installation is not True
        ):
            raise ValueError("isolated administrative client required")
        self.client = client
        self.isolated = True

    def request(self, method, path, status, body=None, params=None):
        response = self.client.request(
            method, path, json=body, params=params, allow_redirects=False, timeout=8
        )
        if response.status_code != status:
            raise RuntimeError("pilot provider did not confirm operation")
        return response

    def create_user(self, profile):
        created = self.request("POST", "/users", 201, profile)
        location = created.headers["Location"]
        subject = canonical_id(urlsplit(location).path.split("/")[-1])
        if location != self.client.base_url + "/users/" + subject:
            raise ValueError("wrong provider location")
        return subject

    def execute_actions_email(self, subject, actions, lifespan):
        if not 0 < lifespan <= TTL_SECONDS:
            raise ValueError("invalid invitation duration")
        self.request(
            "PUT",
            "/users/" + canonical_id(subject) + "/execute-actions-email",
            204,
            actions,
            {"lifespan": lifespan},
        )

    def get_user(self, subject):
        return self.request("GET", "/users/" + canonical_id(subject), 200).json()

    def credential_types(self, subject):
        return [
            v["type"]
            for v in self.request(
                "GET", "/users/" + canonical_id(subject) + "/credentials", 200
            ).json()
        ]

    def assign_customer(self, subject):
        role = self.request("GET", "/roles/ROLE_CUSTOMER", 200).json()
        if (
            role["name"] != "ROLE_CUSTOMER"
            or role.get("composite") is not False
            or role.get("clientRole") is not False
        ):
            raise ValueError("invalid customer role")
        self.request(
            "POST",
            "/users/" + canonical_id(subject) + "/role-mappings/realm",
            204,
            [{"id": role["id"], "name": role["name"]}],
        )

    def disable_user(self, subject):
        self.request("PUT", "/users/" + canonical_id(subject), 204, {"enabled": False})

    def erase_user(self, subject):
        """Disable the identity and replace the invitation email with a tombstone."""
        subject = canonical_id(subject)
        self.request(
            "PUT",
            "/users/" + subject,
            204,
            {
                "enabled": False,
                "email": "cancelled-" + subject + "@invalid.invalid",
                "emailVerified": False,
            },
        )

    def unassign_customer(self, subject):
        subject = canonical_id(subject)
        mappings = self.request(
            "GET", "/users/" + subject + "/role-mappings/realm", 200
        ).json()
        if not any(item.get("name") == "ROLE_CUSTOMER" for item in mappings):
            return
        role = self.request("GET", "/roles/ROLE_CUSTOMER", 200).json()
        if (
            role["name"] != "ROLE_CUSTOMER"
            or role.get("composite") is not False
            or role.get("clientRole") is not False
        ):
            raise ValueError("invalid customer role")
        self.request(
            "DELETE",
            "/users/" + subject + "/role-mappings/realm",
            204,
            [{"id": role["id"], "name": role["name"]}],
        )
