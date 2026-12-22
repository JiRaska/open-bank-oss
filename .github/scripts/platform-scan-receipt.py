#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build a compact exact-digest receipt for a completed platform Trivy gate."""

import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re

PREDICATE_TYPE = 'https://open-bank.tech/attestations/vulnerability-scan/v1'
DIGEST_REF = re.compile(r'[^\s@]+/(openbank-[a-z0-9-]+)@(sha256:[0-9a-f]{64})\Z')
SHA = re.compile(r'[0-9a-f]{40}\Z')
SEVERITIES = ('CRITICAL', 'HIGH', 'MEDIUM', 'LOW', 'UNKNOWN')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def canonical_json(value):
    return (json.dumps(value, sort_keys=True, separators=(',', ':')) + '\n').encode()


def scanner_identity(scanner):
    require(isinstance(scanner, dict) and isinstance(scanner.get('Version'), str)
            and bool(re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+(?:[-.][A-Za-z0-9.-]+)?', scanner['Version'])),
            'missing Trivy scanner version')
    # Copy only DB version/timestamps, never registry hosts or raw report metadata.
    result = {'name': 'Trivy', 'version': scanner['Version']}
    for key in ('VulnerabilityDB', 'JavaDB'):
        value = scanner.get(key)
        if isinstance(value, dict):
            result[key] = {field: value[field] for field in ('Version', 'UpdatedAt', 'NextUpdate', 'DownloadedAt') if field in value}
    return result


def build_receipt(report_bytes, scanner, ref, platform, env, ignore_bytes=None):
    matched = DIGEST_REF.fullmatch(ref)
    require(matched is not None and platform == 'linux/arm64', 'receipt requires exact ARM64 platform image digest')
    image, digest = matched.groups()
    require(SHA.fullmatch(env.get('GITHUB_SHA', '')) is not None, 'missing full source SHA')
    require(env.get('GITHUB_REF') == 'refs/heads/main' and env.get('GITHUB_REPOSITORY'), 'receipt requires reviewed main source')
    require(env.get('GITHUB_EVENT_NAME') in ('push', 'schedule', 'workflow_dispatch', 'repository_dispatch'), 'unexpected build event')
    workflow_ref = f"{env['GITHUB_REPOSITORY']}/.github/workflows/platform-images.yml@refs/heads/main"
    require(env.get('GITHUB_WORKFLOW_REF') == workflow_ref and env.get('GITHUB_WORKFLOW_SHA') == env['GITHUB_SHA'],
            'receipt requires the exact trusted platform workflow on main')
    ids = {key: int(env.get(value, '0')) for key, value in (('runId', 'GITHUB_RUN_ID'), ('runNumber', 'GITHUB_RUN_NUMBER'),
                                                           ('attempt', 'GITHUB_RUN_ATTEMPT'))}
    require(all(i > 0 for i in ids.values()), 'missing workflow generation')
    report = json.loads(report_bytes)
    require(isinstance(report, dict) and report.get('ArtifactType') == 'container_image', 'Trivy report is not an image scan')
    metadata = report.get('Metadata') or {}
    require(isinstance(metadata, dict), 'invalid scan image metadata')
    repo_digests = metadata.get('RepoDigests') or []
    require(report.get('ArtifactName') == ref or (isinstance(repo_digests, list) and ref in repo_digests),
            'Trivy scan identity differs from image digest')
    results = report.get('Results')
    require(isinstance(results, list) and bool(results) and all(isinstance(row, dict) for row in results), 'Trivy scan has no result inventory')
    counts = {severity: {'fixable': 0, 'unfixed': 0} for severity in SEVERITIES}
    for row in results:
        vulnerabilities = row.get('Vulnerabilities') or []
        require(isinstance(vulnerabilities, list), 'invalid vulnerability inventory')
        for vulnerability in vulnerabilities:
            require(isinstance(vulnerability, dict) and vulnerability.get('Severity') in SEVERITIES
                    and isinstance(vulnerability.get('FixedVersion', ''), str), 'invalid vulnerability finding')
            counts[vulnerability['Severity']]['fixable' if vulnerability.get('FixedVersion') else 'unfixed'] += 1
    require(ignore_bytes is not None or counts['CRITICAL']['fixable'] == 0,
            'fixable CRITICAL findings without reviewed exceptions cannot have passed the gate')
    return {'schemaVersion': 1, 'predicateType': PREDICATE_TYPE, 'image': image, 'imageDigest': digest, 'platform': platform,
            'sourceSha': env['GITHUB_SHA'], 'repository': env['GITHUB_REPOSITORY'],
            'workflowPath': '.github/workflows/platform-images.yml', 'event': env['GITHUB_EVENT_NAME'], **ids,
            'scanner': scanner_identity(scanner), 'recordedAt': dt.datetime.now(dt.timezone.utc).isoformat(),
            'reportSha256': sha256(report_bytes), 'resultCount': len(results), 'counts': counts,
            'gate': {'status': 'passed', 'severity': 'CRITICAL', 'ignoreUnfixed': True,
                     'ignoreFileSha256': sha256(ignore_bytes) if ignore_bytes is not None else None}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--report', required=True, type=Path)
    parser.add_argument('--scanner', required=True, type=Path)
    parser.add_argument('--ref', required=True)
    parser.add_argument('--platform', required=True)
    parser.add_argument('--ignore-file', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    ignore = args.ignore_file.read_bytes() if args.ignore_file and args.ignore_file.is_file() else None
    receipt = build_receipt(args.report.read_bytes(), json.loads(args.scanner.read_bytes()), args.ref,
                            args.platform, os.environ, ignore)
    args.output.write_bytes(canonical_json(receipt))
    counts = receipt['counts']
    print(f"Full scan: CRITICAL fixable={counts['CRITICAL']['fixable']} unfixed={counts['CRITICAL']['unfixed']}; "
          f"HIGH fixable={counts['HIGH']['fixable']} unfixed={counts['HIGH']['unfixed']}")


if __name__ == '__main__':
    main()
