#!/usr/bin/env python3
"""Offline tests for the VPC CNI prefix-delegation preflight."""

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "openbank-infra/scripts/check-vpc-cni-prefix-capacity.py"


def load_module():
    spec = importlib.util.spec_from_file_location("vpc_cni_prefix_capacity", SCRIPT)
    if spec is None or spec.loader is None:
        return None
    module = importlib.util.module_from_spec(spec)
    try:
        spec.loader.exec_module(module)
    except FileNotFoundError:
        return None
    return module


preflight = load_module()


def subnet(subnet_id="subnet-a", cidr="10.80.0.0/24", available=1):
    return {
        "SubnetId": subnet_id,
        "AvailabilityZone": "eu-north-1a",
        "CidrBlock": cidr,
        "AvailableIpAddressCount": available,
    }


def interface(subnet_id, addresses=(), prefixes=()):
    return {
        "SubnetId": subnet_id,
        "PrivateIpAddresses": [
            {"PrivateIpAddress": address} for address in addresses
        ],
        "Ipv4Prefixes": [{"Ipv4Prefix": prefix} for prefix in prefixes],
    }


class PrefixCapacityTest(unittest.TestCase):
    def setUp(self):
        if preflight is None:
            self.fail("preflight module is not implemented")

    def test_empty_subnet_counts_only_aligned_blocks_without_aws_reserved_ips(self):
        rows = preflight.evaluate(
            {"Subnets": [subnet(available=251)], "NetworkInterfaces": []},
            required_per_subnet=1,
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 14)
        self.assertTrue(rows[0]["Ok"])

    def test_one_secondary_ip_removes_its_whole_contiguous_block(self):
        rows = preflight.evaluate(
            {
                "Subnets": [subnet(available=250)],
                "NetworkInterfaces": [interface("subnet-a", ["10.80.0.16"])],
            },
            required_per_subnet=14,
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 13)
        self.assertFalse(rows[0]["Ok"])

    def test_assigned_prefix_removes_its_whole_block(self):
        rows = preflight.evaluate(
            {
                "Subnets": [subnet(available=250)],
                "NetworkInterfaces": [interface("subnet-a", prefixes=["10.80.0.32/28"])],
            },
            required_per_subnet=13,
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 13)
        self.assertTrue(rows[0]["Ok"])

    def test_fragmentation_can_leave_zero_prefixes_despite_available_ips(self):
        rows = preflight.evaluate(
            {
                "Subnets": [subnet(cidr="10.80.0.0/28", available=11)],
                "NetworkInterfaces": [interface("subnet-a", ["10.80.0.5"])],
            },
            required_per_subnet=1,
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 0)
        self.assertFalse(rows[0]["Ok"])

    def test_default_threshold_is_seven_prefixes_for_one_maxpods_110_node(self):
        rows = preflight.evaluate(
            {"Subnets": [subnet()], "NetworkInterfaces": []},
        )
        self.assertEqual(rows[0]["RequiredPrefixCount"], 7)

    def test_every_karpenter_subnet_must_pass_independently(self):
        rows = preflight.evaluate(
            {
                "Subnets": [
                    subnet("subnet-a", "10.80.0.0/24"),
                    subnet("subnet-b", "10.80.1.0/28"),
                ],
                "NetworkInterfaces": [interface("subnet-b", ["10.80.1.5"])],
            },
            required_per_subnet=1,
        )
        self.assertEqual([row["Ok"] for row in rows], [True, False])

    def test_interface_from_another_subnet_does_not_reduce_capacity(self):
        rows = preflight.evaluate(
            {
                "Subnets": [subnet("subnet-a")],
                "NetworkInterfaces": [interface("subnet-b", ["10.80.0.16"])],
            },
            required_per_subnet=14,
        )
        self.assertTrue(rows[0]["Ok"])

    def test_allocation_outside_subnet_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "outside subnet"):
            preflight.evaluate(
                {
                    "Subnets": [subnet("subnet-a")],
                    "NetworkInterfaces": [interface("subnet-a", ["10.81.0.16"])],
                },
            )


class CommandLineTest(unittest.TestCase):
    def test_fixture_mode_returns_nonzero_for_a_fragmented_subnet(self):
        if not SCRIPT.exists():
            self.fail("preflight script is not implemented")
        fixture = {
            "Subnets": [subnet(cidr="10.80.0.0/28", available=11)],
            "NetworkInterfaces": [interface("subnet-a", ["10.80.0.5"])],
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.json"
            path.write_text(json.dumps(fixture), encoding="utf-8")
            result = subprocess.run(
                [sys.executable, str(SCRIPT), "--fixture", str(path)],
                check=False,
                capture_output=True,
                text=True,
            )
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("free /28=0", result.stdout)
        self.assertIn("required=7", result.stdout)
        self.assertIn("FAIL", result.stdout)


if __name__ == "__main__":
    unittest.main()
