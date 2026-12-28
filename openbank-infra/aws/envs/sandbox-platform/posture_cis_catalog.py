"""Read versioned requirement IDs and check mappings from the pinned Prowler image."""
import importlib.util
import json
from pathlib import Path

# Prowler 5.55 uses an AWS filename/version of 7.0 and publishes the benchmark name as v7.1.0.
CATALOGS = {
    "CIS Amazon Web Services Foundations Benchmark v7.1.0": "aws/cis_7.0_aws.json",
    "CIS Kubernetes Benchmark v1.12.0": "kubernetes/cis_1.12_kubernetes.json",
    "CIS GitHub Benchmark v1.2.0": "github/cis_1.2.0_github.json",
}


def read_catalog(path, benchmark):
    document = json.loads(path.read_text())
    if document["Name"] != benchmark:
        raise ValueError("unexpected CIS benchmark edition")
    requirements = document["Requirements"]
    if isinstance(requirements, dict):
        requirements = [value | {"Id": key} for key, value in requirements.items()]
    if not isinstance(requirements, list) or not requirements:
        raise ValueError("empty or invalid CIS catalog")
    rows = {}
    for requirement in requirements:
        control, checks = requirement["Id"], requirement["Checks"]
        if not isinstance(control, str) or not control or control in rows:
            raise ValueError("invalid or duplicate CIS requirement id")
        if not isinstance(checks, list) or any(not isinstance(check, str) or not check for check in checks):
            raise ValueError("invalid CIS check list")
        rows[control] = set(checks)
    return rows


def project_catalogs(results, scoped, directory):
    evidence = {check: [] for _, check in results}
    for (_, check), counts in results.items():
        evidence[check].append(counts)
    overrides = {(row["benchmark"], row["control"]): row for row in scoped}
    published = {}
    missing = []
    for benchmark, filename in CATALOGS.items():
        try:
            if directory is None:
                raise FileNotFoundError
            catalog = read_catalog(directory / filename, benchmark)
        except (OSError, ValueError, KeyError, TypeError):
            missing.append(benchmark)
            continue
        for control, checks in catalog.items():
            current = overrides.get((benchmark, control))
            if current is None:
                covered = [evidence[check] for check in sorted(checks) if check in evidence]
                failed = any(fail for counts in covered for _, fail in counts)
                # The catalog maps check IDs. Only reviewed scope rules can attest full coverage.
                status = "fail" if failed else "partial" if covered else "unknown"
                current = {"benchmark": benchmark, "control": control, "status": status,
                           "measured": len(covered), "expected": len(checks), "unit": "checks"}
            published[benchmark, control] = current
    return {"rows": list((overrides | published).values()), "missingCatalogs": missing}


def installed_catalogs():
    spec = importlib.util.find_spec("prowler")
    if spec and spec.origin:
        return Path(spec.origin).parent / "compliance"
    return None
