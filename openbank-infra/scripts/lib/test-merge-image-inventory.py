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

    digest_export_script = """
        source "$1"
        # A stand-in daemon: images.log holds what is on disk, so a pull can tell whether the
        # previous image (and with it the shared base layers) is still there.
        docker() {
            case "$1 ${2:-}" in
                "image inspect") grep -qxF "$3" images.log ;;
                "pull --platform")
                    echo "pull $4 while holding: $(paste -sd, images.log)" >> docker.log
                    grep -qxF "$4" images.log || echo "$4" >> images.log ;;
                "create --platform") echo synthetic-container ;;
                "export synthetic-container") cat image.tar ;;
                "rm -v") echo "container $3" >> docker.log ;;
                "image rm")
                    [ ! -e rm-fails ] || return 1
                    grep -qxF "$3" images.log || return 1
                    echo "image $3" >> docker.log
                    grep -vxF "$3" images.log > images.next
                    mv images.next images.log ;;
                *) return 1 ;;
            esac
        }
        export RUNNER_TEMP="$PWD"
        COSIGN_REMOVE_PULLED_INVENTORY_IMAGE="$3" supplement_image_inventory "$2" linux/arm64 scan.json
    """

    def export(self, root, image, cleanup="true", jar=None):
        (root / "image.tar").write_bytes(self.image(self.jar if jar is None else jar).getvalue())
        (root / "scan.json").write_text(json.dumps(self.scan))
        (root / "images.log").touch()
        (root / "docker.log").write_text("")
        helper = Path(__file__).with_name("cosign-attest.sh").resolve()
        result = subprocess.run(
            ["bash", "-c", self.digest_export_script, "export-test", str(helper), image, cleanup],
            cwd=root,
            capture_output=True,
            text=True,
        )
        self.assertEqual(list(root.glob("*.merged.*")), [])
        return result, (root / "docker.log").read_text().splitlines()

    @staticmethod
    def image_ref(character):
        return "registry.invalid/service@sha256:" + character * 64

    def held(self, root):
        return (root / "images.log").read_text().splitlines()

    def test_fleet_export_keeps_previous_image_until_next_is_pulled(self):
        first, second, third = (self.image_ref(c) for c in "abc")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for image, previous in ((first, None), (second, first), (third, second)):
                result, log = self.export(root, image)
                self.assertEqual(result.returncode, 0, result.stderr)
                # The pull must still see the previous image, or its base layers are fetched again.
                expected = [f"pull {image} while holding: {previous or ''}"]
                if previous:
                    expected.append(f"image {previous}")
                self.assertEqual(log, expected + ["container synthetic-container"])
                # Bounded disk: never more than one image left behind.
                self.assertEqual(self.held(root), [image])
                merged = json.loads((root / "scan.json").read_text())
                self.assertEqual(merged["components"], self.scan["components"] + [self.component])

    def test_failed_export_is_still_reclaimed_by_the_next_one(self):
        first, second = self.image_ref("a"), self.image_ref("b")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            result, _ = self.export(root, first, jar=b"changed")
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(json.loads((root / "scan.json").read_text()), self.scan)
            result, _ = self.export(root, second)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.held(root), [second])

    def test_never_removes_an_image_it_did_not_pull(self):
        cached, first, second = (self.image_ref(c) for c in "abc")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "images.log").write_text(cached + "\n")
            for image in (cached, first, first, second):
                result, _ = self.export(root, image)
                self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.held(root), [cached, second])

    def test_cleanup_disabled_removes_nothing(self):
        images = [self.image_ref(c) for c in "ab"]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for image in images:
                result, _ = self.export(root, image, cleanup="false")
                self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.held(root), images)

    def test_retained_image_already_gone_is_not_an_error(self):
        first, second = self.image_ref("a"), self.image_ref("b")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.export(root, first)
            (root / "images.log").write_text("")
            result, _ = self.export(root, second)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertNotIn("WARNING", result.stderr)
            self.assertEqual(self.held(root), [second])

    def test_repulled_image_is_not_removed_as_its_own_predecessor(self):
        image = self.image_ref("a")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.export(root, image)
            (root / "images.log").write_text("")
            result, _ = self.export(root, image)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(self.held(root), [image])

    def test_failed_reclaim_does_not_fail_the_next_image(self):
        first, second = self.image_ref("a"), self.image_ref("b")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.export(root, first)
            (root / "rm-fails").touch()
            result, _ = self.export(root, second)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn(f"could not reclaim {first}", result.stderr)
            merged = json.loads((root / "scan.json").read_text())
            self.assertEqual(merged["components"], self.scan["components"] + [self.component])


if __name__ == "__main__":
    unittest.main()
