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


def metadata(tag, source, ordinal, receipt_hash, high_water=None):
    match = tag_identity(tag, source)
    require(match['number'] is None or int(match['number']) == ordinal, 'tag ordinal differs from verified run')
    value = [ordinal, int(match['attempt'])]
    result = {'generation': value, 'high_water': list(max(generation(value), generation(high_water or value))),
              'scan_receipt_sha256': receipt_hash}
    validate(result, tag, source)
    return result


def validate(value, tag, source):
    require(isinstance(value, dict) and set(value) == {'generation', 'high_water', 'scan_receipt_sha256'},
            'platform pin metadata must bind generation, high water and scan receipt')
    current, high = generation(value['generation']), generation(value['high_water'])
    match = tag_identity(tag, source)
    require(current[1] == int(match['attempt']) and (match['number'] is None or current[0] == int(match['number'])),
            'platform tag generation mismatch')
    require(high >= current, 'platform high water precedes current generation')
    receipt = value['scan_receipt_sha256']
    require(receipt is None or isinstance(receipt, str) and HASH.fullmatch(receipt), 'invalid scan receipt hash')


def transition(old, new, seed_identity=None, historical=False, active=False, approved_version=None):
    """Check every branch commit; a rollback preserves the highest generation ever promoted."""
    value = new['platform']
    current, high = generation(value['generation']), generation(value['high_water'])
    image = (new['image_source_sha'], new['tag'], new['digest'])
    if old is None:
        require(image == seed_identity and value['scan_receipt_sha256'] is None and high == current and not new['rollback'],
                'first platform seed must preserve the reviewed main image exactly')
        return
    previous = old['platform']
    previous_high = generation(previous['high_water'])
    old_image = (old['image_source_sha'], old['tag'], old['digest'])
    if image == old_image:
        require(value == previous and new['rollback'] == old['rollback'], 'repin cannot change platform image evidence')
        return
    require(active, 'platform image promotion requires reviewed active deploy branch Application')
    if new['rollback']:
        require(historical and high == previous_high, 'rollback must restore historical platform evidence and retain high water')
        return
    require(value['scan_receipt_sha256'] is not None, 'fresh platform image requires a signed scan receipt hash')
    require(current > previous_high and high == current, 'platform build generation moves backwards or reuses generation')
    require(tag_identity(new['tag'], new['image_source_sha'])['version'] == (approved_version or COMPONENTS[new['component']]['approved_version']),
            'platform upstream version requires explicit reviewed policy approval')


def verify_receipt(envelopes, component, source, tag, digest, receipt_hash, repository, at=None):
    """Input is already cryptographically verified Cosign envelopes, not raw network JSON."""
    import base64
    now = at or dt.datetime.now(dt.timezone.utc)
    expected = tag_identity(tag, source)
    require(expected['number'] is not None, 'direct promotion requires immutable ordinal tag')
    for envelope in envelopes:
        try:
            statement = json.loads(base64.b64decode(envelope['payload'], validate=True))
            receipt = statement['predicate']
            raw = (json.dumps(receipt, sort_keys=True, separators=(',', ':')) + '\n').encode()
            if hashlib.sha256(raw).hexdigest() != receipt_hash:
                continue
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
            return int(expected['number'])
        except (KeyError, ValueError, TypeError, AttributeError):
            continue
    raise ValueError('no verified exact current platform scan receipt')
