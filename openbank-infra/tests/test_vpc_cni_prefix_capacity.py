#!/usr/bin/env python3
"""Offline tests for the VPC CNI prefix-delegation wave gate."""

import importlib.util
import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "openbank-infra/scripts/check-vpc-cni-prefix-capacity.py"


def load_module():
    spec = importlib.util.spec_from_file_location("vpc_cni_prefix_capacity", SCRIPT)
    if spec is None or spec.loader is None:
        return None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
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


def instance(subnet_id="subnet-a", instance_id="i-existing"):
    return {"InstanceId": instance_id, "SubnetId": subnet_id}


def snapshot(subnets=None, interfaces=None, instances=None):
    return {
        "Subnets": [subnet()] if subnets is None else subnets,
        "NetworkInterfaces": [] if interfaces is None else interfaces,
        "Instances": [] if instances is None else instances,
    }


def capacity_snapshot(free_blocks, instances=None):
    """A /23 has 30 usable /28 blocks after the two reserved edge blocks."""
    occupied = 30 - free_blocks
    prefixes = [f"10.80.{index // 16}.{16 * (index % 16)}/28" for index in range(1, occupied + 1)]
    return snapshot(
        subnets=[subnet(cidr="10.80.0.0/23")],
        interfaces=[interface("subnet-a", prefixes=prefixes)],
        instances=instances,
    )


class PrefixCapacityTest(unittest.TestCase):
    def test_empty_subnet_counts_only_aligned_blocks_without_aws_reserved_ips(self):
        rows = preflight.evaluate(snapshot())
        self.assertEqual(rows[0]["FreePrefixCount"], 14)

    def test_one_secondary_ip_removes_its_whole_contiguous_block(self):
        rows = preflight.evaluate(
            snapshot(interfaces=[interface("subnet-a", ["10.80.0.16"])])
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 13)

    def test_assigned_prefix_removes_its_whole_block(self):
        rows = preflight.evaluate(
            snapshot(interfaces=[interface("subnet-a", prefixes=["10.80.0.32/28"])])
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 13)

    def test_fragmentation_can_leave_zero_prefixes_despite_available_ips(self):
        rows = preflight.evaluate(
            snapshot(
                subnets=[subnet(cidr="10.80.0.0/28", available=11)],
                interfaces=[interface("subnet-a", ["10.80.0.5"])],
            )
        )
        self.assertEqual(rows[0]["FreePrefixCount"], 0)
        self.assertFalse(rows[0]["Ok"])

    def test_full_node_plus_warm_prefix_rejects_seven_and_accepts_eight(self):
        self.assertFalse(preflight.evaluate(capacity_snapshot(7), replacements=1)[0]["Ok"])
        self.assertTrue(preflight.evaluate(capacity_snapshot(8), replacements=1)[0]["Ok"])

    def test_two_replacements_reject_fifteen_and_accept_sixteen(self):
        self.assertFalse(preflight.evaluate(capacity_snapshot(15))[0]["Ok"])
        self.assertTrue(preflight.evaluate(capacity_snapshot(16))[0]["Ok"])

    def test_existing_nodes_increase_required_capacity_per_subnet(self):
        rows = preflight.evaluate(
            snapshot(
                subnets=[subnet("subnet-a"), subnet("subnet-b", "10.80.1.0/24")],
                instances=[instance("subnet-a", "i-a1"), instance("subnet-a", "i-a2")],
            )
        )
        self.assertEqual(rows[0]["ExistingNodeCount"], 2)
        self.assertEqual(rows[0]["RequiredPrefixCount"], 32)
        self.assertEqual(rows[1]["ExistingNodeCount"], 0)
        self.assertEqual(rows[1]["RequiredPrefixCount"], 16)

    def test_every_karpenter_subnet_must_pass_independently(self):
        rows = preflight.evaluate(
            snapshot(
                subnets=[subnet("subnet-a", "10.80.0.0/23"), subnet("subnet-b", "10.80.2.0/28")],
                interfaces=[interface("subnet-b", ["10.80.2.5"])],
            )
        )
        self.assertEqual([row["Ok"] for row in rows], [True, False])

    def test_interface_from_another_subnet_does_not_reduce_capacity(self):
        rows = preflight.evaluate(snapshot(interfaces=[interface("subnet-b", ["10.80.0.16"])]))
        self.assertEqual(rows[0]["FreePrefixCount"], 14)

    def test_address_outside_subnet_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "outside subnet"):
            preflight.evaluate(snapshot(interfaces=[interface("subnet-a", ["10.81.0.16"])]))

    def test_prefix_outside_subnet_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "outside subnet"):
            preflight.evaluate(
                snapshot(interfaces=[interface("subnet-a", prefixes=["10.81.0.16/28"])])
            )

    def test_nested_instances_response_is_rejected(self):
        data = snapshot(instances=[[instance("subnet-a", "i-a")]])
        with self.assertRaisesRegex(ValueError, "flat list"):
            preflight.evaluate(data)

    def test_missing_instances_response_is_rejected(self):
        data = snapshot()
        del data["Instances"]
        with self.assertRaisesRegex(ValueError, "Instances"):
            preflight.evaluate(data)

    def test_missing_eni_address_allocations_are_rejected(self):
        malformed = {"SubnetId": "subnet-a", "Ipv4Prefixes": []}
        with self.assertRaisesRegex(ValueError, "PrivateIpAddresses"):
            preflight.evaluate(snapshot(interfaces=[malformed]))

    def test_missing_instance_subnet_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "SubnetId"):
            preflight.evaluate(snapshot(instances=[{"InstanceId": "i-missing"}]))

    def test_empty_discovered_subnets_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "no Karpenter-discovered subnets"):
            preflight.evaluate(snapshot(subnets=[]))


class CommandLineTest(unittest.TestCase):
    def run_cli(self, arguments, env=None):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *arguments],
            check=False,
            capture_output=True,
            text=True,
            env=env,
        )

    def test_fixture_mode_returns_one_for_a_fragmented_subnet(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.json"
            path.write_text(json.dumps(snapshot(
                subnets=[subnet(cidr="10.80.0.0/28", available=11)],
                interfaces=[interface("subnet-a", ["10.80.0.5"])],
            )), encoding="utf-8")
            result = self.run_cli(["--fixture", str(path)])
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("free /28=0", result.stdout)
        self.assertIn("required=16", result.stdout)
        self.assertIn("stop the apply", result.stderr)

    def test_nonzero_aws_exit_returns_two(self):
        with tempfile.TemporaryDirectory() as directory:
            aws = Path(directory) / "aws"
            aws.write_text("#!/bin/sh\necho AccessDenied >&2\nexit 42\n", encoding="utf-8")
            aws.chmod(aws.stat().st_mode | stat.S_IXUSR)
            env = dict(os.environ, PATH=directory)
            result = self.run_cli(["--cluster-name", "cluster-a"], env=env)
        self.assertEqual(result.returncode, 2)
        self.assertIn("AccessDenied", result.stderr)

    def test_live_snapshot_reads_nested_reservations_and_filters_cluster_instances(self):
        with tempfile.TemporaryDirectory() as directory:
            aws = Path(directory) / "aws"
            log = Path(directory) / "arguments"
            aws.write_text(
                "#!/bin/sh\n"
                "echo \"$@\" >> \"$AWS_ARGS_LOG\"\n"
                "case \"$2\" in\n"
                "  describe-subnets) echo '{\"Subnets\":[{\"SubnetId\":\"subnet-a\",\"CidrBlock\":\"10.80.0.0/24\"}]}' ;;\n"
                "  describe-network-interfaces) echo '{\"NetworkInterfaces\":[]}' ;;\n"
                # Behave like the real CLI: the projection decides the nesting. Until this
                # case existed the fake returned a flat list for ANY query, so the shipped
                # un-flattened query passed here and crashed against AWS.
                "  describe-instances)\n"
                "    case \"$*\" in\n"
                "      *'Reservations[].Instances[]'*) echo '[{\"InstanceId\":\"i-a\",\"SubnetId\":\"subnet-a\"}]' ;;\n"
                "      *) echo '[[{\"InstanceId\":\"i-a\",\"SubnetId\":\"subnet-a\"}]]' ;;\n"
                "    esac ;;\n"
                "esac\n",
                encoding="utf-8",
            )
            aws.chmod(aws.stat().st_mode | stat.S_IXUSR)
            env = dict(os.environ, PATH=directory, AWS_ARGS_LOG=str(log))
            args = Namespace(cluster_name="cluster-a", region=None, profile=None)
            with patch.dict(os.environ, env, clear=True):
                result = preflight.load_aws_snapshot(args)
            arguments = log.read_text(encoding="utf-8")
        self.assertEqual(result["Instances"], [instance("subnet-a", "i-a")])
        self.assertIn("Reservations[].Instances[]", arguments)
        self.assertIn("tag:kubernetes.io/cluster/cluster-a,Values=owned", arguments)
        self.assertIn("instance-state-name,Values=pending,running", arguments)

    def test_live_snapshot_rejects_missing_or_nonlist_network_interfaces(self):
        for response in ("{}", '{"NetworkInterfaces":{}}'):
            with self.subTest(response=response), tempfile.TemporaryDirectory() as directory:
                aws = Path(directory) / "aws"
                aws.write_text(
                    "#!/bin/sh\n"
                    "case \"$2\" in\n"
                    "  describe-subnets) echo '{\"Subnets\":[{\"SubnetId\":\"subnet-a\",\"CidrBlock\":\"10.80.0.0/24\"}]}' ;;\n"
                    f"  describe-network-interfaces) echo '{response}' ;;\n"
                    "  describe-instances) echo '[]' ;;\n"
                    "esac\n",
                    encoding="utf-8",
                )
                aws.chmod(aws.stat().st_mode | stat.S_IXUSR)
                args = Namespace(cluster_name="cluster-a", region=None, profile=None)
                with patch.dict(os.environ, dict(os.environ, PATH=directory), clear=True):
                    with self.assertRaisesRegex(ValueError, "NetworkInterfaces"):
                        preflight.load_aws_snapshot(args)

    def test_invalid_aws_json_returns_two(self):
        with tempfile.TemporaryDirectory() as directory:
            aws = Path(directory) / "aws"
            aws.write_text("#!/bin/sh\necho not-json\n", encoding="utf-8")
            aws.chmod(aws.stat().st_mode | stat.S_IXUSR)
            env = dict(os.environ, PATH=directory)
            result = self.run_cli(["--cluster-name", "cluster-a"], env=env)
        self.assertEqual(result.returncode, 2)
        self.assertIn("ERROR", result.stderr)


if __name__ == "__main__":
    unittest.main()
