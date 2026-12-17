#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Scope a fuzz pass to its Linux process tree, even when Gradle starts a new session."""

import ctypes
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

PR_SET_CHILD_SUBREAPER = 36
HARNESS_ERROR = 75
POLL_SECONDS = 0.1
TERMINATE_SECONDS = 5
KILL_SECONDS = 5


def reap(root):
    """Reap exited children and report whether any owned children remain."""
    while True:
        try:
            pid, status = os.waitpid(-1, os.WNOHANG)
        except ChildProcessError:
            return False
        if not pid:
            return True
        if pid == root.pid:
            root.returncode = os.waitstatus_to_exitcode(status)


def shutdown(root, children):
    deadline = time.monotonic() + TERMINATE_SECONDS
    kill_deadline = deadline + KILL_SECONDS
    terminated = set()
    while True:
        if not reap(root):
            return True
        owned = {int(pid) for pid in children.read_text().split()}

        # A PID on this list is our immediate child. If it exits between the read and
        # os.kill, it stays our zombie until this thread reaps it, so it cannot be reused.
        # Stopping the immediate children makes still-running descendants become ours.
        now = time.monotonic()
        if now >= kill_deadline:
            return False
        for pid in owned:
            if now >= deadline or pid not in terminated:
                try:
                    os.kill(pid, signal.SIGKILL if now >= deadline else signal.SIGTERM)
                except ProcessLookupError:
                    pass
        terminated = owned
        time.sleep(POLL_SECONDS)


def supervise(marker, command):
    lib = ctypes.CDLL(None, use_errno=True)
    if lib.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
        raise OSError(ctypes.get_errno(), "cannot become a child subreaper")
    pid = os.getpid()
    children = Path(f"/proc/self/task/{pid}/children")
    children.read_text()  # Check the kernel interface before starting the command.
    stopping = False

    def request_shutdown(_signal, _frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGTERM, request_shutdown)
    signal.signal(signal.SIGINT, request_shutdown)
    signal.signal(signal.SIGHUP, request_shutdown)
    if marker.exists():
        return 0

    root = subprocess.Popen(command, start_new_session=True)
    try:
        while not stopping and not marker.exists() and root.returncode is None:
            reap(root)
            if root.returncode is None:
                time.sleep(POLL_SECONDS)
    finally:
        if not shutdown(root, children):
            raise RuntimeError("owned process tree did not exit after TERM and KILL")

    if stopping or marker.exists():
        return 0
    return int(root.returncode != 0)


if __name__ == "__main__":
    try:
        sys.exit(supervise(Path(sys.argv[1]), sys.argv[2:]))
    except (OSError, RuntimeError) as error:
        print(f"FUZZ PROCESS SUPERVISOR ERROR: {error}", file=sys.stderr)
        sys.exit(HARNESS_ERROR)
