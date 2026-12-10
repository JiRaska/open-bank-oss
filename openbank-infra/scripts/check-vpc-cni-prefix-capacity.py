#!/usr/bin/env python3
"""Fail unless every Karpenter subnet has contiguous free IPv4 /28 blocks.

AWS-backed preflight (read-only EC2 calls):

  python3 openbank-infra/scripts/check-vpc-cni-prefix-capacity.py \
    --cluster-name openbank-sandbox

Offline fixture mode uses the same shapes as `aws ec2 describe-subnets` and
`aws ec2 describe-network-interfaces`:

  python3 openbank-infra/scripts/check-vpc-cni-prefix-capacity.py \
    --fixture fixture.json

AvailableIpAddressCount is printed for context only. It cannot prove that an
aligned, contiguous /28 is available. The default requirement is seven /28
blocks (ceil(110 / 16)), enough addresses for one fully used maxPods=110 node.
The existing one-node disruption budget therefore needs no higher default.
"""

import argparse
import ipaddress
import json
import math
import subprocess
import sys
from pathlib import Path

PREFIX_LENGTH = 28
ADDRESSES_PER_PREFIX = 2 ** (32 - PREFIX_LENGTH)
MAX_PODS = 110
DEFAULT_REQUIRED_PREFIXES = math.ceil(MAX_PODS / ADDRESSES_PER_PREFIX)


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
        for entry in interface.get("PrivateIpAddresses", []):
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


def evaluate(snapshot, required_per_subnet=DEFAULT_REQUIRED_PREFIXES):
    """Evaluate describe-subnets/network-interfaces data without AWS calls."""
    if required_per_subnet < 1:
        raise ValueError("required_per_subnet must be at least 1")
    subnets = snapshot.get("Subnets", [])
    if not subnets:
        raise ValueError("no Karpenter-discovered subnets found")
    subnet_ids = [item["SubnetId"] for item in subnets]
    if len(subnet_ids) != len(set(subnet_ids)):
        raise ValueError("duplicate subnet IDs in preflight input")

    interfaces = snapshot.get("NetworkInterfaces", [])
    rows = []
    for item in sorted(subnets, key=lambda row: row["SubnetId"]):
        free = free_prefix_count(item, interfaces)
        rows.append(
            {
                "SubnetId": item["SubnetId"],
                "AvailabilityZone": item.get("AvailabilityZone", "unknown"),
                "CidrBlock": item["CidrBlock"],
                "AvailableIpAddressCount": item.get("AvailableIpAddressCount", "unknown"),
                "FreePrefixCount": free,
                "RequiredPrefixCount": required_per_subnet,
                "Ok": free >= required_per_subnet,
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
    interfaces = _aws_json(
        args,
        "describe-network-interfaces",
        ["--filters", f"Name=subnet-id,Values={','.join(subnet_ids)}"],
    ).get("NetworkInterfaces", [])
    return {"Subnets": subnets, "NetworkInterfaces": interfaces}


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--cluster-name", help="Karpenter discovery tag value")
    source.add_argument("--fixture", type=Path, help="offline AWS-shaped JSON fixture")
    parser.add_argument("--region", help="AWS region for live preflight")
    parser.add_argument("--profile", help="AWS CLI profile for live preflight")
    parser.add_argument(
        "--required-per-subnet",
        type=int,
        default=DEFAULT_REQUIRED_PREFIXES,
        help="free aligned /28 blocks required in EVERY subnet (default: %(default)s)",
    )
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
        rows = evaluate(snapshot, args.required_per_subnet)
    except (OSError, ValueError, KeyError, json.JSONDecodeError, RuntimeError) as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 2

    for row in rows:
        verdict = "PASS" if row["Ok"] else "FAIL"
        print(
            f"{verdict} {row['SubnetId']} {row['AvailabilityZone']} "
            f"{row['CidrBlock']} free /28={row['FreePrefixCount']} "
            f"required={row['RequiredPrefixCount']} "
            f"available-IPs={row['AvailableIpAddressCount']}"
        )
    if all(row["Ok"] for row in rows):
        print(
            "PASS: every discovered subnet has the required contiguous /28 capacity "
            "at this snapshot; re-run immediately before the manual apply."
        )
        return 0
    print(
        "FAIL: do not enable prefix delegation until each subnet has enough "
        "contiguous /28 blocks; AvailableIpAddressCount alone is not capacity proof.",
        file=sys.stderr,
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())
