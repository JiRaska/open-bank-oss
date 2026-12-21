#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reviewed direct promotion policy for platform runtime components (ADR-0358)."""

import datetime as dt
import hashlib
import json
import re
from pathlib import Path

# Explicit opt-in. The dedicated component contains only the two stateless Deployments.
POLICY_PATH = '.github/scripts/platform-direct-pin-policy.json'
COMPONENTS = json.loads(Path(__file__).with_name('platform-direct-pin-policy.json').read_text())
TAG = re.compile(r'(?P<version>[A-Za-z0-9._-]+)-(?P<source>[0-9a-f]{12})-r(?P<run>[1-9][0-9]*)-(?P<attempt>[1-9][0-9]*)(?:-n(?P<number>[1-9][0-9]*))?\Z')
HASH = re.compile(r'[0-9a-f]{64}\Z')
TYPE = 'https://open-bank.tech/attestations/vulnerability-scan/v1'
WORKFLOW = '.github/workflows/platform-images.yml'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def tag_identity(tag, source):
    match = TAG.fullmatch(tag)
    require(match is not None and source.startswith(match['source']), 'platform tag/source mismatch')
    return match


def generation(value):
    require(isinstance(value, list) and len(value) == 2 and all(type(n) is int and n > 0 for n in value),
            'invalid platform build generation')
    return tuple(value)


def metadata(tag, source, ordinal, receipt_hash, high_water=None, rollback_scan=None):
    match = tag_identity(tag, source)
    require(match['number'] is None or int(match['number']) == ordinal, 'tag ordinal differs from verified run')
    value = [ordinal, int(match['attempt'])]
    result = {'generation': value, 'high_water': list(max(generation(value), generation(high_water or value))),
              'scan_receipt_sha256': receipt_hash, 'rollback_scan': rollback_scan}
    validate(result, tag, source)
    return result


def validate(value, tag, source):
    require(isinstance(value, dict) and set(value) == {'generation', 'high_water', 'scan_receipt_sha256', 'rollback_scan'},
            'platform pin metadata must bind generation, high water and scan receipt')
    current, high = generation(value['generation']), generation(value['high_water'])
    match = tag_identity(tag, source)
    require(current[1] == int(match['attempt']) and (match['number'] is None or current[0] == int(match['number'])),
            'platform tag generation mismatch')
    require(high >= current, 'platform high water precedes current generation')
    receipt = value['scan_receipt_sha256']
    require(receipt is None or isinstance(receipt, str) and HASH.fullmatch(receipt), 'invalid scan receipt hash')
    rollback_scan = value['rollback_scan']
    if rollback_scan is not None:
        require(isinstance(rollback_scan, dict) and set(rollback_scan) == {'report_sha256', 'scanned_at', 'db_updated_at', 'digest'}
                and isinstance(rollback_scan['report_sha256'], str) and HASH.fullmatch(rollback_scan['report_sha256'])
                and isinstance(rollback_scan['digest'], str) and re.fullmatch(r'sha256:[0-9a-f]{64}', rollback_scan['digest']),
                'invalid fresh rollback scan evidence')
        scanned = dt.datetime.fromisoformat(rollback_scan['scanned_at'])
        updated = dt.datetime.fromisoformat(rollback_scan['db_updated_at'])
        require(scanned.tzinfo is not None and updated.tzinfo is not None
                and dt.timedelta(0) <= scanned - updated <= dt.timedelta(hours=24),
                'rollback scan has invalid or stale DB timestamp')


def transition(old, new, seed_identity=None, historical=False, active=False, approved_version=None):
    """Check every branch commit; a rollback preserves the highest generation ever promoted."""
    value = new['platform']
    current, high = generation(value['generation']), generation(value['high_water'])
    image = (new['image_source_sha'], new['tag'], new['digest'])
    if old is None:
        require(image == seed_identity and value['scan_receipt_sha256'] is None and value['rollback_scan'] is None and high == current and not new['rollback'],
                'first platform seed must preserve the reviewed main image exactly')
        return
    previous = old['platform']
    previous_high = generation(previous['high_water'])
    old_image = (old['image_source_sha'], old['tag'], old['digest'])
    if image == old_image:
        require(value == previous and new['rollback'] == old['rollback'], 'repin cannot change platform image evidence')
        return
    require(new['digest'] != old['digest'], 'same digest must not create another platform image pin')
    require(active, 'platform image promotion requires reviewed active deploy branch Application')
    if new['rollback']:
        require(historical and high == previous_high and value['rollback_scan'] is not None
                and value['rollback_scan']['digest'] == new['digest'],
                'rollback must restore historical platform evidence, bind fresh scan and retain high water')
        return
    require(value['scan_receipt_sha256'] is not None and value['rollback_scan'] is None,
            'fresh platform image requires a signed scan receipt hash')
    require(current > previous_high and high == current, 'platform build generation moves backwards or reuses generation')
    require(tag_identity(new['tag'], new['image_source_sha'])['version'] == (approved_version or COMPONENTS[new['component']]['approved_version']),
            'platform upstream version requires explicit reviewed policy approval')


def database_updated(scanner, now):
    value = scanner['VulnerabilityDB']['UpdatedAt']
    # Trivy serializes Go timestamps with nanosecond precision; datetime accepts that ISO form.
    updated = dt.datetime.fromisoformat(value.replace('Z', '+00:00'))
    require(dt.timedelta(0) <= now - updated <= dt.timedelta(hours=24), 'vulnerability database is stale or from future')
    return updated.isoformat()


def rollback_scan_metadata(report_bytes, scanner, ref, now=None):
    now = now or dt.datetime.now(dt.timezone.utc)
    report = json.loads(report_bytes)
    require(report.get('ArtifactType') == 'container_image' and (report.get('ArtifactName') == ref
            or ref in (report.get('Metadata', {}).get('RepoDigests') or [])), 'rollback scan did not cover exact candidate digest')
    results = report.get('Results')
    require(isinstance(results, list) and bool(results), 'rollback scan has no inventory')
    require(not any(finding.get('Severity') == 'CRITICAL' and finding.get('FixedVersion')
                    for row in results for finding in row.get('Vulnerabilities') or []), 'rollback has fixable CRITICAL findings')
    scanned = dt.datetime.fromisoformat(report['CreatedAt'].replace('Z', '+00:00'))
    require(dt.timedelta(0) <= now - scanned <= dt.timedelta(hours=2), 'rollback report expired or from future')
    return {'report_sha256': hashlib.sha256(report_bytes).hexdigest(), 'scanned_at': scanned.isoformat(),
            'db_updated_at': database_updated(scanner, scanned), 'digest': ref.rsplit('@', 1)[1]}


def verify_receipt(envelopes, component, source, tag, digest, receipt_hash, repository, at=None):
    """Input is already cryptographically verified Cosign envelopes, not raw network JSON."""
    import base64
    now = at or dt.datetime.now(dt.timezone.utc)
    expected = tag_identity(tag, source)
    require(expected['number'] is not None, 'direct promotion requires immutable ordinal tag')
    matched_error = None
    for envelope in envelopes:
        matched = False
        try:
            statement = json.loads(base64.b64decode(envelope['payload'], validate=True))
            receipt = statement['predicate']
            raw = (json.dumps(receipt, sort_keys=True, separators=(',', ':')) + '\n').encode()
            if hashlib.sha256(raw).hexdigest() != receipt_hash:
                continue
            matched = True
            recorded = dt.datetime.fromisoformat(receipt['recordedAt'])
            gate = receipt['gate']
            require(statement['predicateType'] == TYPE and receipt['predicateType'] == TYPE and receipt['schemaVersion'] == 1,
                    'incorrect scan predicate type')
            require(any(subject.get('digest', {}).get('sha256') == digest.removeprefix('sha256:')
                        for subject in statement['subject']), 'scan receipt subject mismatch')
            require(receipt['image'] == COMPONENTS[component]['image'] and receipt['imageDigest'] == digest
                    and receipt['sourceSha'] == source and receipt['repository'] == repository
                    and receipt['workflowPath'] == WORKFLOW and receipt['platform'] == 'linux/arm64'
                    and receipt['event'] in ('push', 'schedule', 'workflow_dispatch', 'repository_dispatch')
                    and receipt['runId'] == int(expected['run']) and receipt['runNumber'] == int(expected['number'])
                    and receipt['attempt'] == int(expected['attempt']), 'scan receipt identity mismatch')
            require(gate == {'status': 'passed', 'severity': 'CRITICAL', 'ignoreUnfixed': True,
                             'ignoreFileSha256': None} and receipt['counts']['CRITICAL']['fixable'] == 0,
                    'direct promotion requires zero fixable critical findings and no scan exception')
            require(dt.timedelta(0) <= now - recorded <= dt.timedelta(hours=2), 'scan receipt expired or from future')
            require(HASH.fullmatch(receipt['reportSha256']) and receipt['scanner']['name'] == 'Trivy', 'missing scan evidence')
            database_updated(receipt['scanner'], now)
            return int(expected['number'])
        except (KeyError, ValueError, TypeError, AttributeError) as error:
            if matched:
                matched_error = error
    raise ValueError(f'no verified exact current platform scan receipt: {matched_error or "no matching hash"}')
