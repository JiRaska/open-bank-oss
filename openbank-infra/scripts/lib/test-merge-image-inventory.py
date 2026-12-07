"""Synthetic regression checks for image inventory reconciliation."""

import hashlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "inventory", Path(__file__).with_name("merge-image-inventory.py")
)
inventory = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inventory)


class InventoryTest(unittest.TestCase):
    jar = b"synthetic jar"
    component = {
        "name": "openbank-libs-demo",
        "version": "1.0",
        "group": "example",
        "type": "library",
        "purl": "pkg:maven/example/openbank-libs-demo@1.0",
        "bom-ref": "demo",
        "hashes": [{"alg": "SHA-256", "content": hashlib.sha256(jar).hexdigest()}],
    }
    scan = {"bomFormat": "CycloneDX", "components": [{"name": "scanner-result"}]}

    def image(self, jar, include_inventory=True):
        stream = io.BytesIO()
        entries = [("app/lib/main/example.openbank-libs-demo-1.0.jar", jar)]
        if include_inventory:
            embedded = {"bomFormat": "CycloneDX", "components": [self.component]}
            entries.append(("app/sbom/bom.json", json.dumps(embedded).encode()))
        with tarfile.open(fileobj=stream, mode="w") as archive:
            for name, data in entries:
                member = tarfile.TarInfo(name)
                member.size = len(data)
                archive.addfile(member, io.BytesIO(data))
        stream.seek(0)
        return stream

    def test_preserves_scan_and_adds_verified_library(self):
        inputs = inventory.read_image_inventory(self.image(self.jar))
        merged = inventory.merge_libraries(self.scan, *inputs)
        self.assertEqual(merged["components"], self.scan["components"] + [self.component])
        self.assertEqual(inventory.merge_libraries(merged, *inputs), merged)

    def test_adds_verified_hash_to_existing_scanner_component(self):
        for previous_hashes in (None, [], [{"alg": "SHA-1", "content": "0" * 40}]):
            with self.subTest(previous_hashes=previous_hashes):
                component = {**self.component, "bom-ref": "scanner-ref", "hashes": previous_hashes}
                if previous_hashes is None:
                    component.pop("hashes")
                dependencies = [{"ref": "application", "dependsOn": ["scanner-ref"]}]
                scan = {**self.scan, "components": [component], "dependencies": dependencies}
                inputs = inventory.read_image_inventory(self.image(self.jar))
                merged = inventory.merge_libraries(scan, *inputs)
                self.assertEqual(merged["components"], [
                    {**component, "hashes": (previous_hashes or []) + self.component["hashes"]}
                ])
                self.assertEqual(merged["dependencies"], dependencies)
                self.assertEqual(inventory.merge_libraries(merged, *inputs), merged)

    def test_rejects_changed_jar(self):
        with self.assertRaisesRegex(ValueError, "packaged JAR"):
            inventory.merge_libraries(self.scan, *inventory.read_image_inventory(self.image(b"changed")))

    def test_rejects_missing_inventory(self):
        with self.assertRaisesRegex(ValueError, "Missing embedded"):
            inventory.read_image_inventory(self.image(self.jar, include_inventory=False))

    def test_rejects_conflicting_scanner_hash(self):
        conflict = {**self.component, "hashes": [{"alg": "SHA-256", "content": "0" * 64}]}
        scan = {**self.scan, "components": [conflict]}
        with self.assertRaisesRegex(ValueError, "contradicts"):
            inventory.merge_libraries(scan, *inventory.read_image_inventory(self.image(self.jar)))

    def test_digest_export_cleanup_only_removes_new_runner_image(self):
        helper = Path(__file__).with_name("cosign-attest.sh").resolve()
        image = "registry.invalid/service@sha256:" + "a" * 64
        script = """
            source "$1"
            archive="$4"
            cache="$5"
            docker() {
                case "$1 ${2:-}" in
                    "image inspect") [ "$cache" = cached ] ;;
                    "pull --platform") ;;
                    "create --platform") echo synthetic-container ;;
                    "export synthetic-container") cat "$archive" ;;
                    "rm -v") echo "container $3" >> cleanup.log ;;
                    "image rm") echo "image $3" >> cleanup.log ;;
                    *) return 1 ;;
                esac
            }
            COSIGN_REMOVE_PULLED_INVENTORY_IMAGE="$3" supplement_image_inventory "$2" linux/arm64 scan.json
        """
        for cache, cleanup, jar, ok, remove_image in (
            ("new", "true", self.jar, True, True),
            ("new", "true", b"changed", False, True),
            ("cached", "true", self.jar, True, False),
            ("new", "false", self.jar, True, False),
        ):
            with self.subTest(cache=cache, cleanup=cleanup, ok=ok), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "image.tar").write_bytes(self.image(jar).getvalue())
                (root / "scan.json").write_text(json.dumps(self.scan))
                result = subprocess.run(
                    ["bash", "-c", script, "export-test", str(helper), image, cleanup, "image.tar", cache],
                    cwd=root,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.returncode == 0, ok, result.stderr)
                expected = ["container synthetic-container"]
                if remove_image:
                    expected.append(f"image {image}")
                self.assertEqual((root / "cleanup.log").read_text().splitlines(), expected)
                self.assertEqual(list(root.glob("*.merged.*")), [])
                merged = json.loads((root / "scan.json").read_text())
                self.assertEqual(merged["components"], self.scan["components"] + ([self.component] if ok else []))


if __name__ == "__main__":
    unittest.main()
