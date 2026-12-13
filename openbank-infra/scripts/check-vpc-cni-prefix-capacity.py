#!/usr/bin/env python3
"""Fail closed unless every Karpenter subnet can fund the next rollout wave.

AWS-backed preflight (read-only EC2 calls):

  python3 openbank-infra/scripts/check-vpc-cni-prefix-capacity.py \
    --cluster-name openbank-sandbox

Offline fixture mode uses the same shapes as `aws ec2 describe-subnets`,
`describe-network-interfaces` and `describe-instances`:

  python3 openbank-infra/scripts/check-vpc-cni-prefix-capacity.py \
    --fixture fixture.json

For each subnet the gate reserves eight /28 blocks per current cluster node and
for two simultaneous replacements: ceil(110 / 16) plus WARM_PREFIX_TARGET=1.
The two replacements model the independent default and stateful NodePool
budgets, either of which may select any discovered subnet. Existing secondary
IPs remain allocated during mixed mode, so their blocks are not counted free.

AvailableIpAddressCount is printed for context only. It cannot prove aligned,
contiguous capacity. Run before substrate for mixed-mode demand, and require a
fresh PASS immediately before platform apply. With N current nodes and F >=
8*N + 16 free blocks, after k replacements F_k >= 8*(N-k) + 16 even if no old
block is released. That pre-platform PASS therefore covers the ENTIRE remaining
drift. Later runs are optional conservative observations, never physical pauses
in Karpenter's automatic drift, and may be over-strict after partial rollout.
"""

import argparse
from collections import Counter
import ipaddress
import json
import math
import subprocess
import sys
from pathlib import Path

PREFIX_LENGTH = 28
ADDRESSES_PER_PREFIX = 2 ** (32 - PREFIX_LENGTH)
MAX_PODS = 110
WARM_PREFIX_TARGET = 1
PREFIXES_PER_FULL_NODE = math.ceil(MAX_PODS / ADDRESSES_PER_PREFIX) + WARM_PREFIX_TARGET
CONCURRENT_REPLACEMENTS = 2  # Independent default and stateful NodePool budgets.


def required_prefix_count(existing_nodes, replacements=CONCURRENT_REPLACEMENTS):
    """Conservative per-subnet demand for current nodes and the next wave."""
    if existing_nodes < 0 or replacements < 0:
        raise ValueError("node and replacement counts cannot be negative")
    return (existing_nodes + replacements) * PREFIXES_PER_FULL_NODE


def _used_addresses(subnet, interfaces):
    network = ipaddress.ip_network(subnet["CidrBlock"])
    if network.version != 4:
        raise ValueError(f"{subnet['SubnetId']}: only IPv4 subnets are supported")

    # AWS reserves the first four addresses and the final address in every VPC
    # subnet. Treating them as occupied also excludes partial edge /28 blocks.
    used = {int(network.network_address) + offset for offset in range(4)}
    used.add(int(network.broadcast_address))

    for interface in interfaces:
        if interface.get("SubnetId") != subnet["SubnetId"]:
            continue
        if "PrivateIpAddresses" not in interface:
            raise ValueError(
                f"{subnet['SubnetId']}: ENI is missing PrivateIpAddresses allocations"
            )
        for entry in interface["PrivateIpAddresses"]:
            value = entry["PrivateIpAddress"]
            address = ipaddress.ip_address(value)
            if address not in network:
                raise ValueError(
                    f"{subnet['SubnetId']}: address {value} is outside subnet {network}"
                )
            used.add(int(address))
        for entry in interface.get("Ipv4Prefixes", []):
            value = entry["Ipv4Prefix"]
            prefix = ipaddress.ip_network(value)
            if prefix.prefixlen != PREFIX_LENGTH:
                raise ValueError(
                    f"{subnet['SubnetId']}: expected a /{PREFIX_LENGTH} prefix, got {value}"
                )
            if not prefix.subnet_of(network):
                raise ValueError(
                    f"{subnet['SubnetId']}: prefix {value} is outside subnet {network}"
                )
            used.update(int(address) for address in prefix)
    return used


def free_prefix_count(subnet, interfaces):
    """Count completely unallocated, naturally aligned /28 blocks."""
    network = ipaddress.ip_network(subnet["CidrBlock"])
    used = _used_addresses(subnet, interfaces)
    count = 0
    for candidate in network.subnets(new_prefix=PREFIX_LENGTH):
        if not any(int(address) in used for address in candidate):
            count += 1
    return count


def evaluate(snapshot, replacements=CONCURRENT_REPLACEMENTS):
    """Evaluate one AWS snapshot; a later wave requires a fresh evaluation."""
    subnets = snapshot.get("Subnets")
    if not subnets:
        raise ValueError("no Karpenter-discovered subnets found")
    subnet_ids = [item["SubnetId"] for item in subnets]
    if len(subnet_ids) != len(set(subnet_ids)):
        raise ValueError("duplicate subnet IDs in preflight input")
    if "NetworkInterfaces" not in snapshot:
        raise ValueError("snapshot is missing NetworkInterfaces allocations")
    if "Instances" not in snapshot:
        raise ValueError("snapshot is missing Instances; existing-node demand is unknown")

    instances = snapshot["Instances"]
    if not isinstance(instances, list) or not all(isinstance(item, dict) for item in instances):
        raise ValueError("Instances must be a flat list of instance objects")
    instance_ids = [item["InstanceId"] for item in instances]
    if len(instance_ids) != len(set(instance_ids)):
        raise ValueError("duplicate instance IDs in preflight input")
    existing_by_subnet = Counter()
    for item in instances:
        subnet_id = item.get("SubnetId")
        if not subnet_id:
            raise ValueError(f"{item['InstanceId']}: instance is missing SubnetId")
        if subnet_id not in subnet_ids:
            raise ValueError(
                f"{item['InstanceId']}: instance subnet {subnet_id} is not Karpenter-discovered"
            )
        existing_by_subnet[subnet_id] += 1

    interfaces = snapshot["NetworkInterfaces"]
    rows = []
    for item in sorted(subnets, key=lambda row: row["SubnetId"]):
        free = free_prefix_count(item, interfaces)
        existing = existing_by_subnet[item["SubnetId"]]
        required = required_prefix_count(existing, replacements)
        rows.append(
            {
                "SubnetId": item["SubnetId"],
                "AvailabilityZone": item.get("AvailabilityZone", "unknown"),
                "CidrBlock": item["CidrBlock"],
                "AvailableIpAddressCount": item.get("AvailableIpAddressCount", "unknown"),
                "FreePrefixCount": free,
                "ExistingNodeCount": existing,
                "ConcurrentReplacementCount": replacements,
                "RequiredPrefixCount": required,
                "Ok": free >= required,
            }
        )
    return rows


def _aws_command(args, operation, operation_args):
    command = ["aws"]
    if args.region:
        command.extend(["--region", args.region])
    if args.profile:
        command.extend(["--profile", args.profile])
    command.extend(["ec2", operation, *operation_args, "--output", "json"])
    return command


def _aws_json(args, operation, operation_args):
    command = _aws_command(args, operation, operation_args)
    try:
        result = subprocess.run(
            command,
            check=True,
            capture_output=True,
            text=True,
        )
    except FileNotFoundError as error:
        raise RuntimeError("AWS CLI is not installed") from error
    except subprocess.CalledProcessError as error:
        detail = error.stderr.strip() or error.stdout.strip() or "unknown AWS CLI error"
        raise RuntimeError(f"read-only AWS preflight failed: {detail}") from error
    return json.loads(result.stdout)


def load_aws_snapshot(args):
    tag_filter = f"Name=tag:karpenter.sh/discovery,Values={args.cluster_name}"
    subnets = _aws_json(args, "describe-subnets", ["--filters", tag_filter]).get(
        "Subnets", []
    )
    if not subnets:
        raise ValueError(
            "no subnets tagged karpenter.sh/discovery="
            f"{args.cluster_name}; check cluster name, region and credentials"
        )
    subnet_ids = sorted(item["SubnetId"] for item in subnets)
    eni_response = _aws_json(
        args,
        "describe-network-interfaces",
        ["--filters", f"Name=subnet-id,Values={','.join(subnet_ids)}"],
    )
    if not isinstance(eni_response, dict) or not isinstance(
        eni_response.get("NetworkInterfaces"), list
    ):
        raise ValueError(
            "describe-network-interfaces response must contain a NetworkInterfaces list"
        )
    interfaces = eni_response["NetworkInterfaces"]
    instances = _aws_json(
        args,
        "describe-instances",
        [
            "--filters",
            f"Name=tag:kubernetes.io/cluster/{args.cluster_name},Values=owned",
            "Name=instance-state-name,Values=pending,running",
            "--query",
            # The trailing [] flattens: without it the CLI returns one list PER reservation,
            # and every live run died with "list indices must be integers".
            "Reservations[].Instances[]",
        ],
    )
    return {
        "Subnets": subnets,
        "NetworkInterfaces": interfaces,
        "Instances": instances,
    }


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--cluster-name", help="Karpenter discovery tag value")
    source.add_argument("--fixture", type=Path, help="offline AWS-shaped JSON fixture")
    parser.add_argument("--region", help="AWS region for live preflight")
    parser.add_argument("--profile", help="AWS CLI profile for live preflight")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    try:
        if args.fixture:
            if args.region or args.profile:
                raise ValueError("--region/--profile apply only with --cluster-name")
            snapshot = json.loads(args.fixture.read_text(encoding="utf-8"))
        else:
            snapshot = load_aws_snapshot(args)
        rows = evaluate(snapshot)
    except (OSError, ValueError, KeyError, TypeError, json.JSONDecodeError, RuntimeError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 2

    for row in rows:
        verdict = "PASS" if row["Ok"] else "FAIL"
        print(
            f"{verdict} {row['SubnetId']} {row['AvailabilityZone']} "
            f"{row['CidrBlock']} free /28={row['FreePrefixCount']} "
            f"required={row['RequiredPrefixCount']} existing-nodes={row['ExistingNodeCount']} "
            f"replacements={row['ConcurrentReplacementCount']} "
            f"available-IPs={row['AvailableIpAddressCount']}"
        )
    if all(row["Ok"] for row in rows):
        print(
            "PASS: every discovered subnet funds the entire remaining drift from this "
            "snapshot; later checks are conservative observations, not Karpenter pauses."
        )
        return 0
    print(
        "FAIL: stop the apply. Every subnet needs 8 free /28 blocks per existing node "
        "plus 16 for the two allowed replacements; a pre-platform PASS covers full drift.",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())
