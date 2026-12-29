# SPDX-License-Identifier: Apache-2.0
"""Run a read-only plan and publish an allowlisted resource diff."""
import argparse
import base64
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path

ACTIONS = {"create", "update", "delete", "replace", "read", "forget"}
# OpenTofu reports "remove" when a resource only leaves the state and nothing is destroyed.
# Publish it as "forget", so nobody reads it as a deletion.
RENAMED = {"remove": "forget"}
MAX_RESOURCES = 200


def write_output(name, value):
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with Path(output).open("a", encoding="utf-8") as stream:
            stream.write(f"{name}={value}\n")


def sanitize_plan(raw):
    """Keep only typed resource addresses/actions and aggregate change counts."""
    resources = []
    summary = None
    for line in raw.splitlines():
        try:
            event = json.loads(line)
        except (json.JSONDecodeError, UnicodeError):
            continue
        if not isinstance(event, dict):
            continue
        if event.get("type") == "planned_change":
            change = event.get("change")
            if not isinstance(change, dict):
                raise ValueError("invalid planned change")
            resource = change.get("resource")
            action = change.get("action")
            if isinstance(action, str):
                action = RENAMED.get(action, action)
            if (not isinstance(resource, dict) or not isinstance(action, str)
                    or action not in ACTIONS):
                raise ValueError("invalid planned change")
            # Build a non-instance address from independent, allowlisted fields.
            # Full addresses can contain attacker-controlled for_each/count keys.
            resource_type = resource.get("resource_type")
            resource_name = resource.get("resource_name")
            identifier = r"[A-Za-z0-9_][A-Za-z0-9_-]*"
            if (not isinstance(resource_type, str) or not isinstance(resource_name, str)
                    or not re.fullmatch(identifier, resource_type)
                    or not re.fullmatch(identifier, resource_name)):
                raise ValueError("invalid static resource identity")
            address = f"{resource_type}.{resource_name}"
            if len(address) > 256:
                raise ValueError("invalid resource address")
            resources.append(f"{address}: {action}")
        elif event.get("type") == "change_summary":
            changes = event.get("changes")
            if not isinstance(changes, dict) or changes.get("operation") != "plan":
                continue
            counts = []
            for name in ("add", "change", "remove"):
                value = changes.get(name)
                if isinstance(value, bool) or not isinstance(value, int) or value < 0:
                    raise ValueError("invalid change summary")
                counts.append(value)
            summary = counts
    if summary is None:
        raise ValueError("missing change summary")
    lines = []
    omitted = max(0, len(resources) - MAX_RESOURCES)
    lines.extend(resources[:MAX_RESOURCES])
    if omitted:
        lines.append(f"... {omitted} additional resource changes omitted.")
    lines.append(
        f"Plan: {summary[0]} to add, {summary[1]} to change, {summary[2]} to destroy."
    )
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fail-on-drift", action="store_true",
                        help="return exit 2 after saving the sanitized preview artifact")
    args = parser.parse_args()
    child_env = dict(os.environ)
    for name in ("GITHUB_STEP_SUMMARY", "GITHUB_OUTPUT", "GITHUB_ENV", "GITHUB_PATH"):
        child_env.pop(name, None)
    try:
        fd, raw_path = tempfile.mkstemp(
            prefix="private-platform-drift-", suffix=".log",
            dir=os.environ.get("RUNNER_TEMP"),
        )
        with os.fdopen(fd, "wb") as log:
            result = subprocess.run(
                ["tofu", "plan", "-input=false", "-lock=false", "-json",
                 "-detailed-exitcode"],
                stdout=log, stderr=subprocess.STDOUT, env=child_env, check=False,
            )
        code = result.returncode if result.returncode >= 0 else 128 - result.returncode
    except (OSError, ValueError):
        print("::error::Private platform drift plan could not execute or capture output.")
        return 71

    result_out = Path(os.environ["RUNNER_TEMP"]) / "platform-tofu-drift-result.txt"
    if code not in (0, 2):
        write_output("exitcode", code)
        write_output("drift", "false")
        message = f"Platform drift: command failed (exit {code}). Detailed output is private."
        result_out.write_text(message + "\n", encoding="utf-8")
        print(message)
        return code

    try:
        raw = Path(raw_path).read_text(encoding="utf-8")
        diff = sanitize_plan(raw)
        if code == 2 and not any(line.endswith(tuple(f": {action}" for action in ACTIONS))
                                 for line in diff.splitlines()):
            raise ValueError("non-empty plan has no resource actions")
    except (OSError, UnicodeError, ValueError):
        write_output("exitcode", code)
        write_output("drift", "false")
        message = "Platform drift: plan sanitization failed; raw output remains private."
        result_out.write_text(message + "\n", encoding="utf-8")
        print(f"::error::{message}")
        return 73

    write_output("exitcode", code)
    write_output("drift", str(code == 2).lower())
    outcome = "changes pending" if code == 2 else "no changes"
    message = f"Platform drift: {outcome}.\n{diff}"
    write_output("diff_b64", base64.b64encode(message.encode("utf-8")).decode("ascii"))
    result_out.write_text(message, encoding="utf-8")
    public = f"Platform drift: {outcome}. Sanitized resource diff saved."
    print(public)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        try:
            with Path(summary).open("a", encoding="utf-8") as stream:
                stream.write(public + "\n")
        except OSError:
            print("::error::Could not write the fixed platform drift summary.")
            return 72
    # Scheduled drift records the signal and stays green; PR/push preview uses
    # --fail-on-drift to retain its red gate after writing the same safe evidence.
    return 2 if args.fail_on_drift and code == 2 else 0


if __name__ == "__main__":
    raise SystemExit(main())
