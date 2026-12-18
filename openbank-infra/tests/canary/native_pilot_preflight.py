#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read-only preflight for the Domestic Payment native-canary handoff (#16630).

This utility validates a reviewed JSON evidence packet. It never calls kubectl, Prometheus,
Argo CD, or an API and cannot change cluster state.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import sys
from typing import Any


STRICT_MIN_REQUESTS_PER_WINDOW = 5
STRICT_REQUIRED_SUCCESS_SAMPLES = 5
STRICT_SAMPLE_INTERVAL_SECONDS = 30
STRICT_LOOKBACK_SECONDS = 120
HANDOFF_ORDER = [
    "pause-and-freeze-pod-template",
    "remove-stable-and-canary-service-references",
    "verify-no-active-rollout-update",
    "exclude-domestic-services-from-selector-ignore",
    "verify-primary-service-base-selector",
    "delete-unused-canary-service",
    "verify-primary-service-endpoints",
]


class PlanError(ValueError):
    pass


def _object(value: Any, path: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise PlanError(f"{path} must be an object")
    return value


def _integer(value: Any, path: str, *, minimum: int = 0) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise PlanError(f"{path} must be an integer >= {minimum}")
    return value


def _text(value: Any, path: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise PlanError(f"{path} must be a non-empty string")
    return value.strip()


def _review(plan: dict[str, Any]) -> None:
    review = _object(plan.get("review"), "review")
    if review.get("status") != "approved":
        raise PlanError("review.status must be 'approved' by the capacity/config owner")
    _text(review.get("reviewer"), "review.reviewer")
    _text(review.get("evidence_ref"), "review.evidence_ref")


def _capacity(plan: dict[str, Any]) -> dict[str, int]:
    rollout = _object(plan.get("rollout"), "rollout")
    database = _object(plan.get("database"), "database")
    replicas = _integer(rollout.get("replicas"), "rollout.replicas", minimum=1)
    max_surge = _integer(rollout.get("max_surge"), "rollout.max_surge")
    db_limit = _integer(database.get("max_connections"), "database.max_connections", minimum=1)
    reserve = _integer(database.get("non_pilot_reserve"), "database.non_pilot_reserve")
    reactive = _integer(database.get("reactive_max_per_pod"), "database.reactive_max_per_pod", minimum=1)
    jdbc = _integer(database.get("jdbc_max_per_pod"), "database.jdbc_max_per_pod", minimum=1)
    _text(database.get("cap_config_evidence"), "database.cap_config_evidence")
    _text(database.get("capacity_evidence"), "database.capacity_evidence")
    if database.get("caps_explicit_in_service_config") is not True:
        raise PlanError("both reactive and JDBC caps must be explicitly configured in the service")
    if database.get("caps_reviewed") is not True:
        raise PlanError("per-pod reactive/JDBC connection caps must be reviewed")
    if database.get("reserve_reviewed") is not True:
        raise PlanError("non-pilot DB reserve must be reviewed")
    if reserve >= db_limit:
        raise PlanError("database.non_pilot_reserve must be below database.max_connections")

    weights = rollout.get("steps")
    if not isinstance(weights, list) or not weights:
        raise PlanError("rollout.steps must list planned setWeight steps")
    parsed_weights: list[int] = []
    prior = -1
    for index, step_value in enumerate(weights):
        step = _object(step_value, f"rollout.steps[{index}]")
        weight = _integer(step.get("weight"), f"rollout.steps[{index}].weight", minimum=1)
        allowed_fraction = step.get("maximum_canary_endpoint_fraction")
        if isinstance(allowed_fraction, bool) or not isinstance(allowed_fraction, (int, float)):
            raise PlanError(f"rollout.steps[{index}].maximum_canary_endpoint_fraction must be numeric")
        if not math.isfinite(float(allowed_fraction)) or not 0 < float(allowed_fraction) <= 1:
            raise PlanError(f"rollout.steps[{index}].maximum_canary_endpoint_fraction must be in (0, 1]")
        if weight <= prior or weight > 100:
            raise PlanError("rollout.steps weights must be strictly increasing and <= 100")
        prior = weight
        parsed_weights.append(weight)
        # This is an admission bound on the candidate ReplicaSet's rounded endpoint count,
        # not a prediction or bound on observed HTTP traffic share. Readiness, keep-alive
        # reuse, and load-balancer behavior can all skew request distribution.
        max_candidate_replicas = math.ceil(replicas * weight / 100)
        upper_share = max_candidate_replicas / replicas
        if upper_share > float(allowed_fraction) + 1e-12:
            raise PlanError(
                f"setWeight {weight}% can reach {upper_share:.1%} by replica rounding; "
                f"reviewed maximum endpoint fraction is {float(allowed_fraction):.1%}"
            )
    if parsed_weights[-1] != 100:
        raise PlanError("rollout.steps must end at 100%")
    if 10 not in parsed_weights or 30 not in parsed_weights:
        raise PlanError("pilot steps must include the reviewed 10% and 30% checkpoints")

    max_pods = replicas + max_surge
    per_pod = reactive + jdbc
    required = max_pods * per_pod
    budget = db_limit - reserve
    if required > budget:
        raise PlanError(
            f"DB connection budget exceeded: ({replicas} replicas + {max_surge} surge) × "
            f"({reactive} reactive + {jdbc} JDBC) = {required}; "
            f"max_connections {db_limit} − non-pilot reserve {reserve} = {budget} available"
        )
    return {
        "replicas": replicas,
        "max_surge": max_surge,
        "max_pods": max_pods,
        "reactive_per_pod": reactive,
        "jdbc_per_pod": jdbc,
        "connections_required": required,
        "connections_budget": budget,
        "connections_headroom": budget - required,
    }


def _handoff(plan: dict[str, Any]) -> None:
    rollout = _object(plan.get("rollout"), "rollout")
    if rollout.get("paused") is not True:
        raise PlanError("Rollout must be paused during selector ownership handoff")
    if rollout.get("no_active_update") is not True:
        raise PlanError("selector handoff requires no active Rollout update")
    handoff = _object(plan.get("handoff"), "handoff")
    if handoff.get("completed_steps") != HANDOFF_ORDER:
        raise PlanError("handoff.completed_steps must match the reviewed order exactly")
    evidence = _object(handoff.get("evidence_refs"), "handoff.evidence_refs")
    for step in HANDOFF_ORDER:
        _text(evidence.get(step), f"handoff.evidence_refs.{step}")
    if handoff.get("pod_template_frozen_through_handoff") is not True:
        raise PlanError("no PodTemplate change may occur between selector handoff steps")


def _strict_traffic(plan: dict[str, Any]) -> None:
    analysis = _object(plan.get("analysis"), "analysis")
    if analysis.get("template") != "openbank-money-path-canary-strict":
        raise PlanError("strict activation must use openbank-money-path-canary-strict")
    if analysis.get("canary_hash_value") != "Latest":
        raise PlanError("strict canary hash argument must be podTemplateHashValue: Latest")

    traffic = _object(plan.get("traffic"), "traffic")
    _text(traffic.get("canary_hash"), "traffic.canary_hash")
    _text(traffic.get("evidence_ref"), "traffic.evidence_ref")
    request_count = _integer(traffic.get("requests_in_2m_window"), "traffic.requests_in_2m_window")
    sample_count = _integer(traffic.get("consecutive_success_samples"), "traffic.consecutive_success_samples")
    if traffic.get("window_seconds") != STRICT_LOOKBACK_SECONDS:
        raise PlanError(f"traffic window must be {STRICT_LOOKBACK_SECONDS} seconds")
    if traffic.get("sample_interval_seconds") != STRICT_SAMPLE_INTERVAL_SECONDS:
        raise PlanError(f"sample interval must be {STRICT_SAMPLE_INTERVAL_SECONDS} seconds")
    if request_count < STRICT_MIN_REQUESTS_PER_WINDOW:
        raise PlanError(
            f"need at least {STRICT_MIN_REQUESTS_PER_WINDOW} measured canary requests in the 2m window; "
            f"observed {request_count}"
        )
    if sample_count < STRICT_REQUIRED_SUCCESS_SAMPLES:
        raise PlanError(
            f"need {STRICT_REQUIRED_SUCCESS_SAMPLES} consecutive non-empty strict-analysis samples; "
            f"observed {sample_count}"
        )
    observed_at = _text(traffic.get("observed_at_utc"), "traffic.observed_at_utc")
    try:
        timestamp = datetime.fromisoformat(observed_at.replace("Z", "+00:00"))
    except ValueError as exc:
        raise PlanError("traffic.observed_at_utc must be an ISO-8601 UTC timestamp") from exc
    if timestamp.tzinfo is None or timestamp.utcoffset() != timezone.utc.utcoffset(timestamp):
        raise PlanError("traffic.observed_at_utc must include UTC timezone")
    max_age = _integer(traffic.get("maximum_age_seconds"), "traffic.maximum_age_seconds", minimum=1)
    age = (datetime.now(timezone.utc) - timestamp.astimezone(timezone.utc)).total_seconds()
    if age < -30 or age > max_age:
        raise PlanError(f"traffic evidence is stale or future-dated ({age:.0f}s old; maximum {max_age}s)")

    recovery = _object(plan.get("abort_recovery"), "abort_recovery")
    if recovery.get("abort_tested_in_sandbox") is not True:
        raise PlanError("abort/recovery must be exercised in sandbox before strict activation")
    if recovery.get("stable_service_healthy_after_abort") is not True:
        raise PlanError("stable Service must be healthy after the sandbox abort")
    _text(recovery.get("evidence_ref"), "abort_recovery.evidence_ref")


def validate_plan(plan: dict[str, Any]) -> dict[str, Any]:
    plan = _object(plan, "plan")
    if plan.get("schema_version") != 1 or plan.get("issue") != 16630:
        raise PlanError("plan must use schema_version 1 and track issue #16630")
    stage = plan.get("stage")
    if stage not in {"capacity", "handoff", "strict-activation"}:
        raise PlanError("stage must be capacity, handoff, or strict-activation")
    _review(plan)
    capacity = _capacity(plan)
    if stage in {"handoff", "strict-activation"}:
        _handoff(plan)
    if stage == "strict-activation":
        _strict_traffic(plan)
    return {"stage": stage, **capacity}


def self_test() -> None:
    """Prove the live-shape capacity plan fails and a synthetic reviewed plan passes."""
    current_unsafe = {
        "schema_version": 1,
        "issue": 16630,
        "stage": "capacity",
        "review": {"status": "pending", "reviewer": "", "evidence_ref": ""},
        "rollout": {
            "replicas": 10,
            "max_surge": 3,
            "steps": [
                {"weight": 10, "maximum_canary_endpoint_fraction": 0.10},
                {"weight": 30, "maximum_canary_endpoint_fraction": 0.30},
                {"weight": 100, "maximum_canary_endpoint_fraction": 1.0},
            ],
        },
        "database": {
            "max_connections": 100,
            "non_pilot_reserve": 20,
            "reactive_max_per_pod": 20,
            "jdbc_max_per_pod": 50,
            "caps_explicit_in_service_config": False,
            "caps_reviewed": False,
            "reserve_reviewed": False,
            "cap_config_evidence": "observed defaults only; not an approved service cap",
            "capacity_evidence": "read-only sandbox SHOW max_connections",
        },
    }
    try:
        validate_plan(current_unsafe)
    except PlanError as exc:
        message = str(exc)
        assert "approved" in message or "explicitly configured" in message
    else:
        raise AssertionError("preflight accepted the unsafe 10-replica current-pool plan")

    # Also prove the capacity arithmetic refuses the currently observed pool even
    # when a hypothetical reviewer marks the defaults as approved. This catches
    # regressions that accidentally skip the budget calculation.
    unsafe_capacity = json.loads(json.dumps(current_unsafe))
    unsafe_capacity["review"] = {"status": "approved", "reviewer": "fixture", "evidence_ref": "fixture"}
    unsafe_capacity["database"].update(
        caps_explicit_in_service_config=True,
        caps_reviewed=True,
        reserve_reviewed=True,
    )
    try:
        validate_plan(unsafe_capacity)
    except PlanError as exc:
        assert "DB connection budget exceeded" in str(exc), str(exc)
    else:
        raise AssertionError("preflight accepted the 910-connection plan against an 80-connection budget")

    now = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    handoff_refs = {step: f"synthetic-only:{index}" for index, step in enumerate(HANDOFF_ORDER)}
    synthetic_reviewed = {
        "schema_version": 1,
        "issue": 16630,
        "stage": "strict-activation",
        "review": {"status": "approved", "reviewer": "test-fixture", "evidence_ref": "synthetic-only"},
        "rollout": {
            "replicas": 10,
            "max_surge": 1,
            "paused": True,
            "no_active_update": True,
            "steps": [
                {"weight": 10, "maximum_canary_endpoint_fraction": 0.10},
                {"weight": 30, "maximum_canary_endpoint_fraction": 0.30},
                {"weight": 100, "maximum_canary_endpoint_fraction": 1.0},
            ],
        },
        "database": {
            "max_connections": 100,
            "non_pilot_reserve": 20,
            "reactive_max_per_pod": 4,
            "jdbc_max_per_pod": 2,
            "caps_explicit_in_service_config": True,
            "caps_reviewed": True,
            "reserve_reviewed": True,
            "cap_config_evidence": "synthetic-only reviewed config fixture",
            "capacity_evidence": "synthetic-only capacity fixture",
        },
        "handoff": {
            "completed_steps": HANDOFF_ORDER,
            "evidence_refs": handoff_refs,
            "pod_template_frozen_through_handoff": True,
        },
        "analysis": {
            "template": "openbank-money-path-canary-strict",
            "canary_hash_value": "Latest",
        },
        "traffic": {
            "canary_hash": "synthetic-hash",
            "evidence_ref": "synthetic-only Prometheus fixture",
            "requests_in_2m_window": 5,
            "consecutive_success_samples": 5,
            "window_seconds": 120,
            "sample_interval_seconds": 30,
            "observed_at_utc": now,
            "maximum_age_seconds": 600,
        },
        "abort_recovery": {
            "abort_tested_in_sandbox": True,
            "stable_service_healthy_after_abort": True,
            "evidence_ref": "synthetic-only abort/recovery fixture",
        },
    }
    result = validate_plan(synthetic_reviewed)
    assert result["max_pods"] == 11
    assert result["connections_required"] == 66
    assert result["connections_budget"] == 80
    assert result["connections_headroom"] == 14
    assert result["stage"] == "strict-activation"
    print("SELF-TEST PASS: unreviewed and 910-connection current-shape plans refused; synthetic reviewed plan accepted")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plan", type=Path, help="reviewed evidence JSON; read-only validation only")
    parser.add_argument("--self-test", action="store_true", help="exercise blocked current and passing synthetic cases")
    args = parser.parse_args(argv)
    if args.self_test:
        self_test()
        return 0
    if args.plan is None:
        parser.error("--plan is required unless --self-test is used")
    try:
        plan = json.loads(args.plan.read_text())
        result = validate_plan(plan)
    except (OSError, json.JSONDecodeError, PlanError) as exc:
        print(f"NO-GO: {exc}", file=sys.stderr)
        return 1
    print("PRE-FLIGHT PASS (evidence only; no cluster reads or writes)")
    print(json.dumps(result, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
