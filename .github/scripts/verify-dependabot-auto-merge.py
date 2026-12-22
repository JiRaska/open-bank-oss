"""Fail-closed admission for the privileged Dependabot auto-merge arm workflow.

Only GitHub API data is read. The workflow checks this script out at the
default-branch github.sha; it never loads code or artifacts from the PR.
"""

import json
import os
import re
import subprocess
from collections.abc import Callable
from pathlib import Path
from typing import Any

CLASSIFIER_JOB = "Classify patch Dependabot PR"
METADATA_STEP = "Fetch Dependabot metadata"
ELIGIBLE_STEP = "Eligible patch for Gradle or npm"
Api = Callable[..., Any]
NPM_BRANCH = "dependabot/npm_and_yarn/openbank-admin-ui/"
GRADLE_BRANCH = "dependabot/gradle/"
NPM_FILES = {"openbank-admin-ui/package.json", "openbank-admin-ui/package-lock.json"}
GRADLE_FILES = {
    "gradle.properties",
    "settings.gradle.kts",
    "gradle/libs.versions.toml",
    "openbank-libs/gradle/libs.versions.toml",
    "gradle/verification-metadata.xml",
    "gradle/wrapper/gradle-wrapper.jar",
    "gradle/wrapper/gradle-wrapper.properties",
}


def allowed_dependency_file(branch: str, name: str) -> bool:
    """Unusual Dependabot file sets need human review, even for patch metadata."""
    if branch.startswith(NPM_BRANCH):
        return name in NPM_FILES
    if branch.startswith(GRADLE_BRANCH):
        return name in GRADLE_FILES or re.fullmatch(
            r"(?:build-logic/|openbank-[a-z0-9-]+/|"
            r"openbank-libs/openbank-[a-z0-9-]+/)?build\.gradle\.kts",
            name,
        ) is not None
    return False


class AdmissionError(Exception):
    """The source run or current PR is not eligible for privileged arming."""


class IneligibleUpdate(AdmissionError):
    """The trusted classifier explicitly skipped the patch eligibility marker."""


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AdmissionError(message)


def field(obj: Any, *path: str) -> Any:
    for key in path:
        if not isinstance(obj, dict) or key not in obj:
            raise AdmissionError(f"missing GitHub API field: {'.'.join(path)}")
        obj = obj[key]
    return obj


def gh_api(*args: str) -> Any:
    try:
        result = subprocess.run(
            ["gh", "api", *args], check=True, capture_output=True, text=True
        )
        return json.loads(result.stdout)
    except (subprocess.CalledProcessError, json.JSONDecodeError) as error:
        raise AdmissionError(
            "GitHub API request failed or returned invalid JSON"
        ) from error


def verify(event: Any, repo: str, api: Api = gh_api) -> int:
    require(
        isinstance(repo, str) and re.fullmatch(r"[^/]+/[^/]+", repo) is not None,
        "invalid repository identity",
    )
    require(
        field(event, "repository", "full_name") == repo,
        "event repository does not match the current repository",
    )
    run = field(event, "workflow_run")
    require(field(run, "conclusion") == "success", "classifier run did not succeed")
    require(field(run, "event") == "pull_request", "source run is not a pull request")
    require(
        field(run, "path") == ".github/workflows/dependabot-auto-merge.yml",
        "source run is not the trusted classifier workflow",
    )
    require(
        field(run, "actor", "login") == "dependabot[bot]",
        "source actor is not Dependabot",
    )
    require(
        field(run, "head_repository", "full_name") == repo,
        "source head is outside this repository",
    )
    branch = field(run, "head_branch")
    sha = field(run, "head_sha")
    run_id = field(run, "id")
    attempt = field(run, "run_attempt")
    require(
        isinstance(branch, str)
        and any(branch.startswith(prefix) and len(branch) > len(prefix)
                for prefix in (NPM_BRANCH, GRADLE_BRANCH)),
        "source branch is not a configured Gradle/npm Dependabot branch",
    )
    require(
        isinstance(sha, str) and re.fullmatch(r"[0-9a-f]{40}", sha) is not None,
        "invalid source head SHA",
    )
    require(
        type(run_id) is int and run_id > 0 and type(attempt) is int and attempt > 0,
        "invalid source run identity",
    )

    # Minor/major runs also succeed, but their eligibility step is skipped. The
    # Jobs API is server-side evidence tied to the exact run attempt; no artifact
    # from the less-trusted pull_request workflow is downloaded or executed.
    jobs = api(
        f"repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100"
    )
    job_list = field(jobs, "jobs")
    require(
        isinstance(job_list, list) and field(jobs, "total_count") == len(job_list),
        "classifier jobs response is incomplete",
    )
    matching_jobs = [
        job
        for job in job_list
        if isinstance(job, dict)
        and job.get("name") == CLASSIFIER_JOB
    ]
    require(len(matching_jobs) == 1 and matching_jobs[0].get("conclusion") == "success",
            "successful classifier job was not unique")
    steps = field(matching_jobs[0], "steps")
    require(isinstance(steps, list), "classifier steps response is incomplete")
    for step_name in (METADATA_STEP, ELIGIBLE_STEP):
        matching_steps = [
            step for step in steps
            if isinstance(step, dict) and step.get("name") == step_name
        ]
        require(len(matching_steps) == 1, f"{step_name} was not unique")
        conclusion = field(matching_steps[0], "conclusion")
        if step_name == ELIGIBLE_STEP and conclusion == "skipped":
            raise IneligibleUpdate("classifier skipped patch eligibility; human review required")
        require(conclusion == "success", f"{step_name} did not succeed")

    # workflow_run.pull_requests is empty for real Dependabot runs in this repo.
    # Resolve a single *open* PR from the exact same-repository head branch.
    owner = repo.split("/", 1)[0]
    prs = api(
        "--method",
        "GET",
        f"repos/{repo}/pulls",
        "-f",
        "state=open",
        "-f",
        f"head={owner}:{branch}",
        "-f",
        "per_page=100",
    )
    require(
        isinstance(prs, list) and len(prs) == 1,
        "expected exactly one open PR for source branch",
    )
    pr = prs[0]
    require(
        field(pr, "user", "login") == "dependabot[bot]", "PR author is not Dependabot"
    )
    require(
        field(pr, "head", "repo", "full_name") == repo, "PR head repository changed"
    )
    require(field(pr, "head", "ref") == branch, "PR head branch changed")
    require(field(pr, "head", "sha") == sha, "PR head SHA changed after classification")
    require(
        field(pr, "base", "repo", "full_name") == repo, "PR base repository changed"
    )
    require(field(pr, "base", "ref") == "main", "PR no longer targets main")
    require(field(pr, "state") == "open", "PR is no longer open")
    require(field(pr, "draft") is False, "PR is draft or draft status is unknown")
    labels = field(pr, "labels")
    require(isinstance(labels, list), "PR labels are missing or malformed")
    label_names = []
    for label in labels:
        require(isinstance(label, dict), "PR label entry is malformed")
        name = field(label, "name")
        require(isinstance(name, str) and bool(name.strip()), "PR label name is missing or malformed")
        label_names.append(name)
    require(not any(name.casefold() == "blocked" for name in label_names),
            "PR carries the blocked hold label")
    number = field(pr, "number")
    require(type(number) is int and number > 0, "invalid PR number")

    files_seen = 0
    for page in range(1, 31):
        files = api(f"repos/{repo}/pulls/{number}/files?per_page=100&page={page}")
        require(isinstance(files, list), "PR files response is incomplete")
        files_seen += len(files)
        for entry in files:
            name = field(entry, "filename")
            require(isinstance(name, str) and bool(name), "PR file path is missing")
            require(
                not (name.startswith((".github/workflows/", ".github/scripts/"))),
                "PR changes trusted workflow or verifier code; human review required",
            )
            require(
                field(entry, "status") == "modified"
                and allowed_dependency_file(branch, name),
                f"PR changes a non-dependency or new file ({name}); human review required",
            )
        if len(files) < 100:
            break
    else:
        raise AdmissionError("PR files exceeded the bounded API page count")
    require(files_seen > 0, "PR has no changed files")
    return number


def main(api: Api = gh_api) -> None:
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
    try:
        number = verify(event, os.environ["GH_REPO"], api)
    except IneligibleUpdate as skipped:
        print(f"::notice::{skipped}")
        with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
            output.write("eligible=false\n")
        return
    except AdmissionError as error:
        print(f"::error::{error}")
        raise SystemExit(1) from error
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as output:
        output.write(f"eligible=true\npr_number={number}\n")


if __name__ == "__main__":
    main()
