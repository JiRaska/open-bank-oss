# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Skip the platform preview only for a proven runner Dockerfile-only change."""
import os
import re
import subprocess

RECIPE = b"openbank-infra/aws/envs/sandbox-platform/runner-image/Dockerfile"


def git(*args):
    return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL, timeout=60)


def needs_plan(event, base, run_git=git):
    if event not in {"pull_request", "push"} or not re.fullmatch(r"[0-9a-f]{40}", base):
        return True
    try:
        # A PR checkout is GitHub's immutable merge commit. Do not compare it
        # with a different base, even after an unrelated branch advance.
        if event == "pull_request" and run_git("rev-parse", "HEAD^1").strip() != base.encode():
            return True
        try:
            run_git("cat-file", "-e", f"{base}^{{commit}}")
        except subprocess.CalledProcessError:
            run_git("fetch", "--no-tags", "--depth=1", "origin", base)
        # Disabling rename detection preserves both filename sides, including
        # removal of a platform input in a rename into the exempt recipe.
        paths = run_git("diff", "--no-renames", "--name-only", "-z", base, "HEAD")
        return paths != RECIPE + b"\0"
    except (OSError, subprocess.SubprocessError):
        return True


def main():
    run = needs_plan(os.environ.get("GITHUB_EVENT_NAME", ""), os.environ.get("BASE_SHA", ""))
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print(f"plan={str(run).lower()}", file=output)
    print(f"Platform preview needed: {run}")


if __name__ == "__main__":
    main()
