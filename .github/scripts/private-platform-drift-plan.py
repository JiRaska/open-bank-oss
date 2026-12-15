# SPDX-License-Identifier: Apache-2.0
"""Run a scheduled read-only plan and expose only its fixed drift outcome."""
import os
import subprocess
import tempfile
from pathlib import Path


def write_output(name, value):
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with Path(output).open("a", encoding="utf-8") as stream:
            stream.write(f"{name}={value}\n")


def main():
    child_env = dict(os.environ)
    for name in ("GITHUB_STEP_SUMMARY", "GITHUB_OUTPUT", "GITHUB_ENV", "GITHUB_PATH"):
        child_env.pop(name, None)
    try:
        fd, _ = tempfile.mkstemp(
            prefix="private-platform-drift-", suffix=".log",
            dir=os.environ.get("RUNNER_TEMP"),
        )
        with os.fdopen(fd, "wb") as log:
            result = subprocess.run(
                ["tofu", "plan", "-input=false", "-lock=false", "-no-color",
                 "-detailed-exitcode"],
                stdout=log, stderr=subprocess.STDOUT, env=child_env, check=False,
            )
        code = result.returncode if result.returncode >= 0 else 128 - result.returncode
    except (OSError, ValueError):
        print("::error::Private platform drift plan could not execute or capture output.")
        return 71

    write_output("exitcode", code)
    write_output("drift", str(code == 2).lower())
    if code == 0:
        outcome = "no changes"
    elif code == 2:
        outcome = "changes pending"
    else:
        outcome = f"command failed (exit {code})"
    message = f"Platform drift: {outcome}. Detailed output is private."
    print(message)
    result_out = Path(os.environ["RUNNER_TEMP"]) / "platform-tofu-drift-result.txt"
    result_out.write_text(message + "\n", encoding="utf-8")
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        try:
            with Path(summary).open("a", encoding="utf-8") as stream:
                stream.write(message + "\n")
        except OSError:
            print("::error::Could not write the fixed platform drift summary.")
            return 72
    # A non-empty scheduled plan is the signal this lane exists to record. Actual
    # command failures stay red; neither path can apply or alter infrastructure.
    return code if code not in (0, 2) else 0


if __name__ == "__main__":
    raise SystemExit(main())
