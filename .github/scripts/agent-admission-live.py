#!/usr/bin/env python3
"""Read the trusted admission snapshot and apply the existing admission policy."""
import json
from pathlib import Path
import re
import runpy
import sys

SCRIPTS = Path(__file__).resolve().parent
ADMISSION = runpy.run_path(str(SCRIPTS / "agent-admission.py"))
OPEN_PRS = runpy.run_path(str(SCRIPTS / "fetch-open-prs.py"))
EXACT_QUERY = """query($owner:String!,$name:String!,$number:Int!){
repository(owner:$owner,name:$name){
pullRequest(number:$number){number state createdAt headRefName headRepository{nameWithOwner}}
}}"""


def exact_open_pr(repository, number):
    rc, body, error = OPEN_PRS["run"](["api", f"repos/{repository}/pulls/{number}"])
    if rc == 0:
        pr = json.loads(body)
    else:
        if not OPEN_PRS["RATE_LIMIT"].search(error):
            raise RuntimeError("exact REST PR lookup failed")
        owner, name = repository.split("/")
        rc, body, _ = OPEN_PRS["run"]([
            "api", "graphql", "-f", f"query={EXACT_QUERY}", "-f", f"owner={owner}",
            "-f", f"name={name}", "-F", f"number={number}",
        ])
        if rc != 0:
            raise RuntimeError("exact GraphQL PR lookup failed")
        response = json.loads(body)
        try:
            if response.get("errors"):
                raise ValueError("exact GraphQL PR lookup reported errors")
            node = response["data"]["repository"]["pullRequest"]
            if node["state"] != "OPEN":
                raise ValueError("exact GraphQL PR is not open")
            head_repo = node.get("headRepository")
            pr = {
                "number": node["number"], "state": "open", "created_at": node["createdAt"],
                "head": {
                    "ref": node["headRefName"],
                    "repo": {"full_name": head_repo["nameWithOwner"]} if head_repo is not None else None,
                },
            }
        except (KeyError, TypeError, AttributeError) as exc:
            raise ValueError("malformed exact GraphQL PR") from exc
    if not isinstance(pr, dict) or type(pr.get("number")) is not int or pr["number"] != number:
        raise ValueError("exact PR lookup returned the wrong identity")
    return [[pr]]


def snapshot(repository, number, prefixes):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("invalid GitHub repository")
    if prefixes:
        return OPEN_PRS["fetch"](repository)[0]
    return exact_open_pr(repository, number)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: agent-admission-live.py OWNER/REPO NUMBER")
    sys.exit(ADMISSION["main"]([sys.argv[1], "--current-pr", sys.argv[2]], snapshot))
