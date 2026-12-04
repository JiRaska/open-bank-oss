#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Advisory twin of check-kafka-acl-coverage.py: the same check, at each service's image pin.

A separate entry point so the advisory gate (`kafka-acl-coverage-deployed`) and the enforced
HEAD gate (`kafka-acl-coverage`) have distinct `ci_producer`s in rules.yaml — graduation is
tracked per producer, and one script cannot be both advisory and enforced (#17778).

Usage:  check-kafka-acl-coverage-deployed.py [--selftest]
"""

from __future__ import annotations

import importlib.util
import pathlib
import sys

_PATH = pathlib.Path(__file__).with_name("check-kafka-acl-coverage.py")
_SPEC = importlib.util.spec_from_file_location("check_kafka_acl_coverage", _PATH)
assert _SPEC and _SPEC.loader
_MOD = importlib.util.module_from_spec(_SPEC)
sys.path.insert(0, str(_PATH.parent))
_SPEC.loader.exec_module(_MOD)

if __name__ == "__main__":
    args = sys.argv[1:]
    sys.argv = [sys.argv[0], *(args if "--selftest" in args else ["--deployed", *args])]
    sys.exit(_MOD.main())
