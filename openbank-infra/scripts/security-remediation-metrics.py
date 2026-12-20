#!/usr/bin/env python3
"""Summarize private scope evidence files without disclosing workload or CVE identifiers."""

import argparse
import datetime as dt
import json
import math
import statistics
import subprocess
from pathlib import Path


CLOCKS = {
    'detect': ('published', 'aware'),
    'assess': ('aware', 'assessed'),
    'mitigate': ('aware', 'mitigated'),
    'build': ('fixAvailable', 'artifactReady'),
    'deploy': ('artifactReady', 'running'),
    'verify': ('running', 'verified'),
    'repair': ('fixAvailable', 'verified'),
}


def time_of(record):
    if not isinstance(record, dict) or not record.get('source'):
        return None
    try:
        time = dt.datetime.fromisoformat(record['at'].replace('Z', '+00:00'))
    except (ValueError, KeyError, TypeError, AttributeError):
        return None
    return time if time.utcoffset() == dt.timedelta(0) else None


def summarize(records, now, days):
    window = now - dt.timedelta(days=days)
    results = {}
    for name, (start, end) in CLOCKS.items():
        values, missing = [], 0
        for record in records:
            observed = time_of({'at': record.get('observedAt'), 'source': 'inventory observation'})
            if observed is None or not window <= observed <= now:
                continue
            milestones = record.get('milestones', {})
            first, last = time_of(milestones.get(start)), time_of(milestones.get(end))
            if first is None or last is None or not first <= last <= observed:
                missing += 1
                continue
            if end == 'verified' and not record.get('verified'):
                missing += 1
                continue
            values.append((last - first).total_seconds())
        values.sort()
        results[name] = {'sampleCount': len(values), 'missingCount': missing,
                         'medianSeconds': statistics.median(values) if values else None,
                         'p95Seconds': values[math.ceil(0.95 * len(values)) - 1] if values else None,
                         'maxSeconds': max(values) if values else None}
    return results


def publication_patch(summary):
    """Allow only the derived fields; never publish private input evidence."""
    return {"data": {"remediation-metrics.json": json.dumps(summary, separators=(",", ":"))}}


def publish(summary):
    patch = publication_patch(summary)
    subprocess.run(["kubectl", "-n", "admin-ui", "patch", "configmap", "infra-vulns",
                    "--type", "merge", "--patch-file", "/dev/stdin", "-o", "name"],
                   input=json.dumps(patch), text=True, check=True, stdout=subprocess.DEVNULL)
    current = json.loads(subprocess.check_output(["kubectl", "-n", "admin-ui", "get",
                                                 "configmap", "infra-vulns", "-o", "json"]))
    if current.get("data", {}).get("remediation-metrics.json") != patch["data"]["remediation-metrics.json"]:
        raise RuntimeError("published metrics could not be verified")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('evidence', nargs='+', type=Path)
    parser.add_argument('--publish', action='store_true', help='publish aggregate to the existing authorized posture ConfigMap')
    args = parser.parse_args()
    records = [json.loads(path.read_text()) for path in args.evidence]
    # One observation per unique scope/promotion, latest wins; do not overweight retries.
    unique = {}
    for record in records:
        if record.get('schemaVersion') != 1:
            parser.error('unknown evidence schema')
        scope = sorted(json.dumps(target['target'], sort_keys=True) for target in record['targets'])
        key = (record['promotedAt'], tuple(sorted(record['cves'])), tuple(scope))
        previous = unique.get(key)
        if previous is None or record['observedAt'] > previous['observedAt']:
            unique[key] = record
    now = dt.datetime.now(dt.timezone.utc)
    summary = {'observedAt': now.isoformat(), '30d': summarize(unique.values(), now, 30),
               '90d': summarize(unique.values(), now, 90)}
    if args.publish:
        publish(summary)
    print(json.dumps(summary, indent=2))


if __name__ == '__main__':
    main()
