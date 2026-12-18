#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Report ADR-0356 prerequisites and optional bundle integrity. Always exit nonzero."""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import json
from datetime import datetime
from pathlib import Path

import yaml


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "capacity_evidence_verifier", Path(__file__).with_name("verify-capacity-evidence.py"),
)
assert SPEC is not None and SPEC.loader is not None
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)

SCHEMA = "openbank.capacity-qualification-prerequisites/v1"
QUALIFICATION_SCOPES = {"platform-qualification", "bank-production-qualification"}


def evaluate(
    evidence_dir: Path | None, *, repo_root: Path = ROOT, now: datetime | None = None,
) -> dict:
    report = {
        "schema": SCHEMA,
        "capacity_qualified": False,
        "qualification_disposition": "blocked",
        "blockers": [],
    }
    try:
        profile, profile_bytes = VERIFIER.load_profile(repo_root)
    except (OSError, ValueError, yaml.YAMLError):
        report["blockers"].append("trusted-profile-invalid")
        return report

    qualification = profile["qualification"]
    scenario_ids = profile["scenarios"]["qualification_scenario_ids"]
    profile_digest = hashlib.sha256(profile_bytes).hexdigest()
    report["profile"] = {
        "id": profile["profile_id"],
        "sha256": profile_digest,
        "decision": profile["decision"],
        "enforcement": profile["enforcement"],
        "pending_decisions": qualification["pending_decisions"],
    }
    report["required_coverage"] = {
        "scenario_families": ["normal", "burst", "soak", "skew"],
        "registered_qualification_scenario_ids": scenario_ids,
        "platform_fault_scenarios": [
            item["case"] for item in profile["fault_scenarios"] if item.get("required") is True
        ],
        "bank_production_only_fault_scenarios": [
            item["case"] for item in profile["fault_scenarios"]
            if item.get("requirement_scope") == "bank-production-qualification"
        ],
        "financial_invariants": [item["id"] for item in profile["financial_oracle"]["invariants"]],
        "run_outputs": profile["evidence_contract"]["required_outputs"],
        "fault_outputs": profile["fault_evidence_requirements"],
        "commercial_metrics": profile["commercial_targets"]["required_reported_metrics"],
        "owner_approvals": qualification["required_owner_approvals"],
    }
    report["verified_qualification_coverage"] = []
    blockers = report["blockers"]
    if profile["decision"] != "accepted" or profile["enforcement"] != "enforced":
        blockers.append("profile-not-approved-and-enforced")
    if qualification["pending_decisions"]:
        blockers.append("profile-decisions-pending")
    if not scenario_ids:
        blockers.append("no-registered-qualification-scenarios")
    if profile["fault_campaign_contract"]["approval_state"] != "approved":
        blockers.append("fault-campaign-not-approved")
    if profile["commercial_targets"]["approved_cost_ceiling"] is None:
        blockers.append("no-approved-commercial-ceiling")
    # The verified v1 inventory contains hashes and paths, with no typed run results
    # or adapters binding those results to the profile's scenarios and invariants.
    blockers.append("typed-qualification-evidence-and-evaluators-unavailable")

    if evidence_dir is None:
        report["evidence_integrity"] = "not-supplied"
        blockers.append("trusted-evidence-not-supplied")
    else:
        try:
            integrity = VERIFIER.verify_evidence(evidence_dir, repo_root, now=now)
            VERIFIER.require(integrity["profile"]["sha256"] == profile_digest, "trusted profile changed")
        except (OSError, VERIFIER.EvidenceError, yaml.YAMLError):
            report["evidence_integrity"] = "rejected"
            blockers.append("evidence-integrity-not-verified")
        else:
            report["evidence_integrity"] = integrity["evidence_integrity"]
            report["declared_evidence_scope"] = integrity["scope"]
            if integrity["scope"] not in QUALIFICATION_SCOPES:
                blockers.append("non-qualification-campaign-scope")
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--evidence-dir", type=Path, help="optionally verify a v1 evidence bundle in this directory")
    args = parser.parse_args()
    print(json.dumps(evaluate(args.evidence_dir), sort_keys=True))
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
