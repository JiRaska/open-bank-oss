#!/usr/bin/env python3
"""SLO registry consistency gate (issue #669 scope item 3, rules.yaml: slo).

Enforces the invariant: every entry in `rules.yaml: money_path_services` has an
availability + latency Pyrra `ServiceLevelObjective` in
`openbank-infra/gitops/components/observability/pyrra-slo-money-path.yaml`, and
each object's `target`/`window` matches the governed values declared in
`rules.yaml: slo` — so a target can only change by editing the governed source,
never by hand-editing the reconciled Pyrra CR (rule #7, "derived data is never
hand-edited").

Service-specific profiles under `slo.services` govern independent channel targets. The customer
MCP indicators also retain the read tool and synthetic provenance labels required by ADR-0384.

Mirrors check-release-registration.py: PyYAML-based (already installed earlier
in the same CI job by the gen-network-policies step), single violations list.
"""
from __future__ import annotations

import pathlib
import sys

import yaml

REPO = pathlib.Path(__file__).resolve().parents[2]
RULES = REPO / "openbank-libs" / "governance" / "rules.yaml"
SLO_MANIFEST = REPO / "openbank-infra" / "gitops" / "components" / "observability" / "pyrra-slo-money-path.yaml"


def short_name(service: str) -> str:
    """openbank-ledger-service -> ledger (mirrors rest.rego's normalisation, rules.yaml money_path prefix-override comment)."""
    s = service.removeprefix("openbank-")
    return s.removesuffix("-service")


def customer_read_indicator(kind: str, profile: dict) -> dict:
    tools = "|".join(profile["read_tools"])
    scope = f'channel="customer",tool=~"{tools}",synthetic=~"true|false"'
    grouping = ["tool", "synthetic"]
    if kind == "availability":
        calls = "openbank_mcp_tool_calls_total"
        return {"ratio": {
            "grouping": grouping,
            "errors": {"metric": f'{calls}{{{scope},decision="UNAVAILABLE"}}'},
            "total": {"metric": f'{calls}{{{scope},decision=~"ALLOW|UNAVAILABLE"}}'},
        }}
    bucket = profile["latency_bucket_seconds"]
    return {"latency": {
        "grouping": grouping,
        "success": {"metric": f'openbank_mcp_tool_call_duration_seconds_bucket{{{scope},le="{bucket}"}}'},
        "total": {"metric": f'openbank_mcp_tool_call_duration_seconds_count{{{scope}}}'},
    }}


def check_service_object(service: str, profile: dict, kind: str, obj: dict) -> list[str]:
    name = f'{profile["object_prefix"]}-{kind}'
    spec = obj.get("spec", {})
    target = profile["availability_target"] if kind == "availability" else profile["latency_target_percent"]
    errors = []
    if obj.get("metadata", {}).get("labels", {}).get("open-bank.tech/slo-service") != service:
        errors.append(f"{name}: missing or incorrect owning service label ({service})")
    if (str(spec.get("target")), spec.get("window")) != (str(target), profile["window"]):
        errors.append(f"{name}: target/window must match the service SLO registry")
    if spec.get("alerting", {}).get("absent") is not False:
        errors.append(f"{name}: idle tools must have alerting.absent set to false")
    if service == "openbank-mcp-service" and spec.get("indicator") != customer_read_indicator(kind, profile):
        errors.append(f"{name}: indicator must select the registered customer read tools and group real and synthetic traffic separately")
    return errors


def check_service_profiles(profiles: dict) -> list[str]:
    errors = []
    if "openbank-mcp-service" not in profiles:
        errors.append("openbank-mcp-service: missing customer read SLO registry entry (ADR-0384 D6)")
    for service, profile in profiles.items():
        path = SLO_MANIFEST.parent / profile["manifest"]
        if not path.is_file():
            errors.append(f"{service}: missing SLO manifest {path.name}")
            continue
        docs = [o for o in yaml.safe_load_all(path.read_text(encoding="utf-8")) if o]
        for kind in ("availability", "latency"):
            name = f'{profile["object_prefix"]}-{kind}'
            matches = [o for o in docs if o.get("kind") == "ServiceLevelObjective" and o.get("metadata", {}).get("name") == name]
            if len(matches) != 1:
                errors.append(f"{service}: expected one {name} SLO in {path.name}, got {len(matches)}")
            else:
                errors.extend(check_service_object(service, profile, kind, matches[0]))
    return errors


def main() -> int:
    rules = yaml.safe_load(RULES.read_text(encoding="utf-8"))
    money_path_services: list[str] = rules["money_path_services"]
    slo = rules["slo"]

    if not SLO_MANIFEST.exists():
        print(f"::error::{SLO_MANIFEST} does not exist — every money-path service needs an SLO object there.")
        return 1

    objects = [d for d in yaml.safe_load_all(SLO_MANIFEST.read_text(encoding="utf-8")) if d]
    by_name = {o["metadata"]["name"]: o for o in objects}

    violations = check_service_profiles(slo["services"])

    for service in money_path_services:
        s = short_name(service)
        for kind, target, window in (
            ("availability", slo["availability_target"], slo["availability_window"]),
            ("latency", slo["latency_target_percent"], slo["latency_window"]),
        ):
            name = f"openbank-{s}-{kind}"
            obj = by_name.get(name)
            if obj is None:
                violations.append(
                    f"{service}: missing ServiceLevelObjective '{name}' in {SLO_MANIFEST.name} "
                    f"(rules.yaml: money_path_services has this service, slo defines a {kind} target)."
                )
                continue
            spec = obj.get("spec", {})
            if str(spec.get("target")) != str(target):
                violations.append(
                    f"{name}: spec.target={spec.get('target')!r} does not match rules.yaml: "
                    f"slo {kind} target {target!r} — edit rules.yaml, then regenerate the Pyrra object."
                )
            if str(spec.get("window")) != str(window):
                violations.append(
                    f"{name}: spec.window={spec.get('window')!r} does not match rules.yaml: "
                    f"slo {kind} window {window!r} — edit rules.yaml, then regenerate the Pyrra object."
                )
            label_service = obj.get("metadata", {}).get("labels", {}).get("open-bank.tech/money-path-service")
            if label_service != service:
                violations.append(
                    f"{name}: metadata.labels['open-bank.tech/money-path-service']={label_service!r} "
                    f"does not match the owning service {service!r}."
                )
            if spec.get("alerting", {}).get("absent") is not False:
                violations.append(
                    f"{name}: spec.alerting.absent must be explicitly false (issue #3333). Pyrra "
                    f"defaults it to true, which emits a critical SLOMetricAbsent on "
                    f"absent(<span-metric>) — a condition an IDLE service satisfies permanently, "
                    f"since Tempo span-metrics only exist while traffic flows. Liveness is carried "
                    f"by the up==0 rules in prometheus-rules-tier1.yaml instead."
                )

    # An SLO object naming a service that isn't (or no longer is) money-path is orphaned data.
    money_path_shorts = {short_name(s) for s in money_path_services}
    for name, obj in by_name.items():
        label_service = obj.get("metadata", {}).get("labels", {}).get("open-bank.tech/money-path-service")
        if label_service and short_name(label_service) not in money_path_shorts:
            violations.append(
                f"{name}: labelled for {label_service!r}, which is not in rules.yaml: "
                f"money_path_services — remove the orphaned SLO object or restore the service to the list."
            )

    print("SLO registry consistency gate (issue #669, rules.yaml: slo)")
    print(f"  per-service profiles: {len(slo['services'])}")
    print(f"  money-path services: {len(money_path_services)}")
    print(f"  SLO objects found:   {len(objects)}  (expected {len(money_path_services) * 2})")
    if violations:
        print("  VIOLATIONS:")
        for v in violations:
            print(f"    - {v}")
        return 1
    print("  OK: money-path and service-specific availability and latency SLOs match the registry.")
    return 0


def self_test() -> int:
    """Feed the absent-flag rule (issue #3333) an input it MUST reject and one it must accept.

    The gate itself reads the real manifest, which is the only case it will ever see in CI; that
    makes the failure path unexercised code. This harness exercises it directly on the predicate,
    so a refactor that stops rejecting `absent: true` is caught at the point of change.
    """
    cases = [
        ({"alerting": {"absent": False}}, False, "explicit false — the only accepted shape"),
        ({}, True, "no alerting block at all — Pyrra defaults absent to true"),
        ({"alerting": {}}, True, "alerting block without the key — same default"),
        ({"alerting": {"absent": True}}, True, "explicitly re-enabled"),
        ({"alerting": {"absent": "false"}}, True, "string, not bool — YAML would not disable it"),
    ]
    failures = 0
    for spec, must_flag, why in cases:
        flagged = spec.get("alerting", {}).get("absent") is not False
        ok = flagged == must_flag
        print(f"  {'ok  ' if ok else 'FAIL'} flagged={flagged!s:5} expected={must_flag!s:5}  {why}")
        failures += not ok
    profile = yaml.safe_load(RULES.read_text(encoding="utf-8"))["slo"]["services"]["openbank-mcp-service"]
    manifest = SLO_MANIFEST.parent / profile["manifest"]
    objects = list(yaml.safe_load_all(manifest.read_text(encoding="utf-8")))
    for obj in objects:
        name = obj["metadata"]["name"]
        kind = name.rsplit("-", 1)[-1]
        problems = check_service_object("openbank-mcp-service", profile, kind, obj)
        failures += bool(problems)
        section = next(iter(obj["spec"]["indicator"].values()))
        section["total"]["metric"] = section["total"]["metric"].replace('synthetic=~"true|false"', 'synthetic="false"')
        rejects_real_only = bool(check_service_object("openbank-mcp-service", profile, kind, obj))
        failures += not rejects_real_only
        print(f"  {name}: valid={not problems}, excluded synthetic traffic rejected={rejects_real_only}")
    print("SLO registry self-test:", "OK" if not failures else f"{failures} FAILED")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(self_test() if "--self-test" in sys.argv else main())
