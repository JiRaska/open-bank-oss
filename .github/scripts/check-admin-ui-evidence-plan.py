#!/usr/bin/env python3
"""Fail closed unless a saved OpenTofu plan only mutates approved evidence resources."""

import argparse
import json
import sys
from pathlib import Path


ALLOWED = {
    "aws_iam_role.admin_ui_evidence",
    "aws_iam_role_policy.admin_ui_evidence",
    "aws_s3_bucket_policy.test_evidence",
}
RUNTIME_FINDINGS = {
    "aws_s3_bucket.vuln_findings",
    "aws_s3_bucket_versioning.vuln_findings",
    "aws_s3_bucket_public_access_block.vuln_findings",
    "aws_s3_bucket_server_side_encryption_configuration.vuln_findings",
    "aws_s3_bucket_policy.vuln_findings",
    "aws_s3_bucket_lifecycle_configuration.vuln_findings",
    "aws_iam_role.vuln_findings_writer",
    "aws_iam_role_policy.vuln_findings_writer",
    "aws_eks_pod_identity_association.vuln_findings_writer",
    "aws_iam_role.vuln_findings_reader",
    "aws_iam_role_policy.vuln_findings_reader",
    "aws_iam_role.vuln_findings_rescan",
    "aws_iam_role_policy.vuln_findings_rescan",
}
MOBSF_ECR = {
    'aws_ecr_repository.service["openbank-mobsf"]',
    'aws_ecr_lifecycle_policy.service["openbank-mobsf"]',
}
ALLOWED_BY_SCOPE = {
    "admin-ui-evidence": ALLOWED,
    "runtime-findings": RUNTIME_FINDINGS,
    "mobsf-ecr-create": MOBSF_ECR,
}
NON_MUTATING = {"no-op", "read"}
MUTATING_ALLOWED = {"create", "update"}


def validate_plan(plan, scope="admin-ui-evidence"):
    if scope not in ALLOWED_BY_SCOPE:
        raise ValueError("unsupported evidence scope")
    allowed = ALLOWED_BY_SCOPE[scope]
    if not isinstance(plan, dict):
        raise ValueError("plan root must be an object")
    resources = plan.get("resource_changes")
    if not isinstance(resources, list):
        raise ValueError("plan is missing a resource_changes array")

    checked = []
    for index, resource in enumerate(resources):
        if not isinstance(resource, dict):
            raise ValueError(f"resource_changes[{index}] must be an object")
        address = resource.get("address")
        mode = resource.get("mode")
        change = resource.get("change")
        if not isinstance(address, str) or not address:
            raise ValueError(f"resource_changes[{index}] has no valid address")
        if not isinstance(mode, str) or mode not in {"managed", "data"}:
            raise ValueError(f"{address}: invalid or missing resource mode")
        if not isinstance(change, dict):
            raise ValueError(f"{address}: missing change object")
        actions = change.get("actions")
        if not isinstance(actions, list) or not actions or any(not isinstance(action, str) for action in actions):
            raise ValueError(f"{address}: invalid or missing action list")

        action_set = set(actions)
        if action_set & {"delete", "forget"}:
            raise ValueError(f"{address}: destructive action rejected ({','.join(actions)})")
        if action_set <= NON_MUTATING:
            checked.append((address, "+".join(actions)))
            continue
        if mode == "data":
            raise ValueError(f"{address}: data resource has unexpected action ({','.join(actions)})")
        if address not in allowed:
            raise ValueError(f"{address}: managed change is outside the {scope} allowlist")
        if not action_set <= MUTATING_ALLOWED or len(actions) != 1:
            raise ValueError(f"{address}: unsupported action sequence ({','.join(actions)})")
        checked.append((address, "+".join(actions)))
    if scope == "mobsf-ecr-create":
        # -target also plans dependencies. Reject any other mutation, including
        # updates to an already provisioned repository or a partial bootstrap.
        mutations = sorted((addr, action) for addr, action in checked if action not in NON_MUTATING)
        if mutations != sorted((addr, "create") for addr in MOBSF_ECR):
            raise ValueError("expected only the two MobSF ECR creates")
    return checked


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def validate_ui_stream(source, scope="admin-ui-evidence"):
    """Check the official plan UI stream without decoding unrelated prior state.

    The producer must run plan -json -out=... successfully. Its completed summary
    must account for every planned mutation; a truncated/error stream fails closed.
    https://opentofu.org/docs/internals/machine-readable-ui/
    """
    events = [json.loads(line, object_pairs_hook=unique_object)
              for line in source.splitlines() if line.strip()]
    if not events or not isinstance(events[0], dict) or events[0].get("type") != "version":
        raise ValueError("missing initial UI version")
    version = events[0].get("ui")
    if not isinstance(version, str) or not version.startswith("1.") or not version[2:].isdigit():
        raise ValueError("unsupported UI version")
    resources = []
    addresses = set()
    counts = {"add": 0, "change": 0, "remove": 0}
    summary = None
    passive = {"log", "diagnostic", "resource_drift", "outputs", "refresh_start", "refresh_complete",
               "state_lock_acquire", "state_lock_release"}
    actions = {"noop": "no-op", "read": "read", "create": "create", "update": "update"}
    for index, event in enumerate(events):
        if not isinstance(event, dict):
            raise ValueError("UI event must be an object")
        kind = event.get("type")
        if event.get("@level") == "error" or (
            kind == "diagnostic" and event.get("diagnostic", {}).get("severity") == "error"
        ):
            raise ValueError("plan contains an error diagnostic")
        if kind == "version":
            if index != 0:
                raise ValueError("duplicate UI version")
        elif kind in {"apply_start", "apply_progress", "apply_complete"}:
            # OpenTofu emits apply_* hooks for data-source reads during planning.
            # Accept only that read-only shape, never managed-resource execution.
            hook = event.get("hook")
            resource = hook.get("resource") if isinstance(hook, dict) else None
            if (not isinstance(resource, dict) or hook.get("action") != "read"
                    or not isinstance(resource.get("addr"), str)
                    or not resource["addr"].startswith("data.")):
                raise ValueError("plan contains non-data execution hook")
        elif kind == "planned_change":
            if summary is not None:
                raise ValueError("planned change after summary")
            change = event.get("change")
            if not isinstance(change, dict) or not isinstance(change.get("resource"), dict):
                raise ValueError("invalid planned change")
            address = change["resource"].get("addr")
            action = change.get("action")
            if action not in actions or change.get("previous_resource") is not None or change.get("importing") is not None:
                raise ValueError("unsupported planned action or resource move/import")
            if not isinstance(address, str) or not address or address in addresses:
                raise ValueError("invalid or duplicate planned resource")
            addresses.add(address)
            resources.append({"address": address, "mode": "data" if address.startswith("data.") else "managed",
                              "change": {"actions": [actions[action]]}})
            if action == "create":
                counts["add"] += 1
            elif action == "update":
                counts["change"] += 1
        elif kind == "change_summary":
            if summary is not None:
                raise ValueError("duplicate change summary")
            summary = event.get("changes")
            if not isinstance(summary, dict) or summary.get("operation") != "plan":
                raise ValueError("missing plan summary")
            if set(summary) - {"operation", "add", "change", "remove", "import", "forget"}:
                raise ValueError("unknown summary operation")
            for key in ("add", "change", "remove", "import", "forget"):
                value = summary.get(key, 0 if key in {"import", "forget"} else None)
                if type(value) is not int or value != counts.get(key, 0):
                    raise ValueError("summary does not match approved planned actions")
        elif kind not in passive:
            raise ValueError(f"unsupported UI event: {kind}")
    if summary is None:
        raise ValueError("missing completed plan summary")
    return validate_plan({"resource_changes": resources}, scope)


def main(path, ui_stream=False, scope="admin-ui-evidence"):
    try:
        source = Path(path).read_text(encoding="utf-8")
        checked = validate_ui_stream(source, scope) if ui_stream else validate_plan(
            json.loads(source, object_pairs_hook=unique_object), scope
        )
    except (OSError, UnicodeError, json.JSONDecodeError, ValueError, TypeError, AttributeError) as error:
        print(f"{scope} plan rejected: {error}", file=sys.stderr)
        return 1
    print(f"{scope} plan resource actions:")
    for address, actions in checked:
        print(f"{address}: {actions}")
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scope", choices=ALLOWED_BY_SCOPE, default="admin-ui-evidence")
    parser.add_argument("--targets", choices=ALLOWED_BY_SCOPE)
    parser.add_argument("--ui-stream", action="store_true")
    parser.add_argument("plan", nargs="?")
    args = parser.parse_args()
    if args.targets:
        if args.plan or args.ui_stream:
            parser.error("--targets cannot be combined with a plan")
        print("\n".join(f"-target={address}" for address in sorted(ALLOWED_BY_SCOPE[args.targets])))
        raise SystemExit(0)
    if not args.plan:
        parser.error("a plan is required")
    raise SystemExit(main(args.plan, args.ui_stream, args.scope))
