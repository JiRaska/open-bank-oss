#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Measure merge latency for exact approved heads using read-only GitHub evidence."""

import argparse
import json
import statistics
import subprocess
from datetime import datetime

OWNER_APPROVAL = "merge-train/owner-approval"
MERGE_TRAIN = "merge-train"
GITOPS_BOT = "openbank-gitops-bot[bot]"
PASSING = {"success", "neutral", "skipped"}


def api(path: str, paginated: bool = False):
    command = ["gh", "api"]
    if paginated:
        command.extend(("--paginate", "--slurp"))
    return json.loads(subprocess.check_output([*command, path], text=True))


def timestamp(value: str) -> datetime:
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def read_required_checks(root: str) -> dict[str, int | None]:
    checks = {}
    for rule in api(f"{root}/rules/branches/main"):
        if rule["type"] != "required_status_checks":
            continue
        for check in rule["parameters"]["required_status_checks"]:
            if check["context"] == MERGE_TRAIN:
                continue
            name, app_id = check["context"], check.get("integration_id")
            if name in checks and checks[name] != app_id:
                raise ValueError(f"ambiguous integration for {name}")
            checks[name] = app_id
    if not checks:
        raise ValueError("could not resolve required CI checks on main")
    return checks


def ready_at(
    pr: dict, statuses: list, runs: list, required: dict[str, int | None]
) -> datetime:
    merged = timestamp(pr["merged_at"])
    approvals = [
        status
        for status in statuses
        if status["context"] == OWNER_APPROVAL
        and (status.get("creator") or {}).get("login") == GITOPS_BOT
        and timestamp(status["created_at"]) <= merged
    ]
    latest = max(
        approvals, key=lambda status: (status["created_at"], status["id"]), default=None
    )
    if (
        latest is None
        or latest["state"] != "success"
        or latest["description"] != f"owner-approved PR #{pr['number']}"
    ):
        raise ValueError("exact-head owner approval unavailable at merge")

    completed = {name: [] for name in required}
    pending = {name: [] for name in required}
    for run in runs:
        name = run["name"]
        if name not in required or run["head_sha"] != pr["head"]["sha"]:
            continue
        app_id = required[name]
        if app_id not in (None, -1) and (run.get("app") or {}).get("id") != app_id:
            continue
        if run.get("completed_at") and timestamp(run["completed_at"]) <= merged:
            completed[name].append(run)
        elif run.get("started_at") and timestamp(run["started_at"]) <= merged:
            pending[name].append(timestamp(run["started_at"]))

    evidence = [timestamp(latest["created_at"])]
    for name in required:
        run = max(
            completed[name],
            key=lambda check: (check["completed_at"], check["id"]),
            default=None,
        )
        if run is None or run["conclusion"] not in PASSING:
            raise ValueError(f"passing {name} check unavailable at merge")
        finished = timestamp(run["completed_at"])
        if any(started >= finished for started in pending[name]):
            raise ValueError(f"later {name} check was still running at merge")
        evidence.append(finished)
    return max(evidence)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pull_requests", type=int, nargs="+")
    parser.add_argument("--repo", default="JiRaska/open-bank-oss")
    args = parser.parse_args()
    root = f"repos/{args.repo}"
    required = read_required_checks(root)
    minutes = []
    print("PR\thead\tready_utc\tmerged_utc\tminutes")
    for number in dict.fromkeys(args.pull_requests):
        pr = api(f"{root}/pulls/{number}")
        if not pr.get("merged_at") or pr["base"]["ref"] != "main":
            print(f"#{number}\tunknown\tPR has no merge to main")
            continue
        head = pr["head"]["sha"]
        statuses = [
            status
            for page in api(f"{root}/commits/{head}/statuses?per_page=100", True)
            for status in page
        ]
        runs = [
            run
            for page in api(
                f"{root}/commits/{head}/check-runs?filter=all&per_page=100", True
            )
            for run in page["check_runs"]
        ]
        try:
            ready = ready_at(pr, statuses, runs, required)
        except ValueError as error:
            print(f"#{number}\t{head[:12]}\tunknown\t{error}")
            continue
        merged = timestamp(pr["merged_at"])
        duration = (merged - ready).total_seconds() / 60
        minutes.append(duration)
        print(
            f"#{number}\t{head[:12]}\t{ready.isoformat()}\t{merged.isoformat()}\t{duration:.1f}"
        )
    if minutes:
        print(
            f"median_minutes={statistics.median(minutes):.1f} measured={len(minutes)}"
        )
    return 0 if len(minutes) == len(set(args.pull_requests)) else 1


if __name__ == "__main__":
    raise SystemExit(main())
