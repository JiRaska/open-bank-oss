#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Check that Keycloak receives the client login themes exactly as generated."""

from base64 import b64decode
from hashlib import sha256
import json
from pathlib import Path
import unittest

import yaml


REPO = Path(__file__).resolve().parents[2]
COMPONENT = REPO / "openbank-infra/gitops/components/keycloak"
THEMES = {
    "openbank-admin": ("openbank-admin-ui", REPO / "openbank-admin-ui/public/brand/explorer-prague-lion.webp"),
    "developer-memory": (
        "developer-memory-console",
        COMPONENT / "theme/developer-memory/login/resources/img/galaxy-of-memories.webp",
    ),
}


class ClientLoginThemeTest(unittest.TestCase):
    def test_client_theme_overrides(self):
        for filename, expected in (
            ("realm-template.json", {client: theme for theme, (client, _) in THEMES.items()}),
            ("customers-realm-template.json", {}),
        ):
            with self.subTest(realm=filename):
                realm = json.loads((COMPONENT / filename).read_text())
                self.assertEqual(realm["loginTheme"], "openbank")
                overrides = {}
                for client in realm["clients"]:
                    theme = client.get("attributes", {}).get("login_theme")
                    if theme in THEMES:
                        overrides[client["clientId"]] = theme
                self.assertEqual(overrides, expected)

    def test_deployment_mounts_every_generated_theme_resource(self):
        for theme, (_, artwork) in THEMES.items():
            with self.subTest(theme=theme):
                self.assert_mounted_theme(theme, artwork)

    def assert_mounted_theme(self, theme, artwork):
        configmap = COMPONENT / f"keycloak-theme-{theme}.yaml"
        document = yaml.safe_load(configmap.read_text())
        deployment = next(yaml.safe_load_all((COMPONENT / "keycloak.yaml").read_text()))
        pod = deployment["spec"]["template"]
        volume_name = f"theme-{theme}"
        mount = next(
            mount for mount in pod["spec"]["containers"][0]["volumeMounts"]
            if mount["name"] == volume_name
        )
        self.assertEqual(mount["mountPath"], f"/opt/keycloak/themes/{theme}/login")
        self.assertTrue(mount["readOnly"])

        volumes = {volume["name"]: volume for volume in pod["spec"]["volumes"]}
        volume = volumes[volume_name]["configMap"]
        self.assertEqual(volume["name"], document["metadata"]["name"])
        paths = {entry["key"]: entry["path"] for entry in volume["items"]}
        self.assertEqual(paths.keys(), document["data"].keys() | document["binaryData"].keys())

        sources = COMPONENT / "theme" / theme / "login"
        for key, expected in document["data"].items():
            with self.subTest(key=key):
                self.assertEqual((sources / paths[key]).read_text(), expected)
        filename = artwork.name
        self.assertEqual(paths[filename], f"resources/img/{filename}")
        self.assertEqual(b64decode(document["binaryData"][filename], validate=True), artwork.read_bytes())

    def test_deployment_checksum_tracks_all_login_themes(self):
        deployment = next(yaml.safe_load_all((COMPONENT / "keycloak.yaml").read_text()))
        pod = deployment["spec"]["template"]
        contents = b"".join(
            (COMPONENT / f"keycloak-theme-{theme}.yaml").read_bytes()
            for theme in ("openbank", *THEMES)
        )
        self.assertEqual(
            pod["metadata"]["annotations"]["openbank.dev/theme-checksum"],
            sha256(contents).hexdigest()[:16],
        )


if __name__ == "__main__":
    unittest.main()
