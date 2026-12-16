#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate the immutable Pact result link and build a local native result plan.

The plan is not publication authority. A later protected publisher must verify
hosted replay provenance before posting or accepting native Broker readback.
"""

import argparse
import base64
import binascii
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import sys
import urllib.parse

TOOLS = Path(__file__).resolve().parent
REPLAY = runpy.run_path(str(TOOLS / 'transaction-compat-provider-replay.py'))
SELECTOR = REPLAY['SELECTOR']
CONSUMER = REPLAY['CONSUMER']
require, exact_sha, strict_keys = (REPLAY[k] for k in ('require', 'exact_sha', 'strict_keys'))


def publication_link(origin, provider, runtime, envelope):
    require(provider in REPLAY['PROVIDER_TESTS'] and exact_sha(runtime), 'invalid result Pact participants')
    origin = SELECTOR['https_origin'](origin)
    contract = json.loads(envelope, object_pairs_hook=strict_keys)
    links = contract.get('_links') or {}
    endpoint = SELECTOR['exact_url'](origin, provider, runtime)
    require((links.get('self') or {}).get('href') == endpoint
            and (links.get('pb:consumer-version') or {}).get('href') == f'{origin}/pacticipants/{CONSUMER}/versions/{runtime}',
            'Broker envelope does not identify the exact consumer version')
    prefix = f'/pacts/provider/{provider}/consumer/{CONSUMER}/pact-version/'
    version = re.fullmatch(re.escape(origin + prefix) + r'([a-f0-9]{40}|[a-f0-9]{64})',
                           (links.get('pb:pact-version') or {}).get('href', ''))
    require(version is not None, 'Broker envelope lacks an immutable Pact at the reviewed origin')
    path = prefix + version[1]
    result = re.fullmatch(re.escape(origin + path) + r'/metadata/([A-Za-z0-9_-]+)/verification-results',
                          (links.get('pb:publish-verification-results') or {}).get('href', ''))
    require(result is not None, 'result link is not bound to the reviewed immutable Pact version')
    metadata = result[1]
    try:
        decoded = base64.b64decode(metadata + '=' * (-len(metadata) % 4), altchars=b'-_', validate=True).decode()
        entries = urllib.parse.parse_qsl(decoded, strict_parsing=True, max_num_fields=4)
    except (binascii.Error, ValueError):
        raise ValueError('invalid native result link metadata') from None
    require(entries == [('cvn', runtime)], 'native result link metadata selects another consumer version')
    return version[1], f'{path}/metadata/{metadata}/verification-results'


def make_plan(origin, envelope, immutable_pact, snapshot, native_receipt, junit, run_id):
    provider, runtime = native_receipt['provider'], native_receipt['consumer_version']
    provider_sha = native_receipt['provider_version']
    require(native_receipt.get('consumer') == CONSUMER and exact_sha(provider_sha)
            and native_receipt.get('broker_publication_performed') is False
            and type(run_id) is int and run_id > 0, 'invalid verified provider replay identity')
    version, path = publication_link(origin, provider, runtime, envelope)
    original, count = SELECTOR['canonical_contract'](envelope, provider)
    immutable, _ = SELECTOR['canonical_contract'](immutable_pact, provider)
    content, _ = SELECTOR['canonical_contract'](snapshot, provider)
    digest = hashlib.sha256(content).hexdigest()
    require(original == immutable == content and native_receipt['canonical_pact_sha256'] == digest
            and native_receipt['interaction_count'] == count == SELECTOR['PROVIDERS'][provider], 'immutable Broker Pact differs from the native test snapshot')
    require(REPLAY['verify_report'](junit, provider, content) == native_receipt['passed'],
            'native JUnit proof differs from the report receipt')
    return {'consumer_version': runtime, 'provider': provider, 'provider_version': provider_sha,
            'pact_version': version, 'canonical_pact_sha256': digest, 'publication_path': path,
            'body': {'success': True, 'providerApplicationVersion': provider_sha,
                     'buildUrl': f'https://github.com/JiRaska/open-bank-oss/actions/runs/{run_id}'},
            'publication_ready': False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--control', required=True)
    parser.add_argument('--broker-envelope', type=Path, required=True)
    parser.add_argument('--immutable-pact', type=Path, required=True)
    parser.add_argument('--snapshot', type=Path, required=True)
    parser.add_argument('--native-receipt', type=Path, required=True)
    parser.add_argument('--junit', type=Path, required=True)
    parser.add_argument('--run-id', type=int, required=True)
    args = parser.parse_args()
    try:
        # A local plan reads the approved origin independently; it never sends credentials.
        require(exact_sha(args.control), 'invalid protected control commit SHA')
        origin = SELECTOR['reviewed_broker'](args.control, os.environ)
        receipt = json.loads(args.native_receipt.read_bytes(), object_pairs_hook=strict_keys)
        require(receipt.get('control') == args.control, 'provider replay receipt does not match the reviewed control')
        fields = ('consumer', 'consumer_version', 'provider', 'provider_version', 'pact_companion',
                  'canonical_pact_sha256', 'interaction_count')
        snapshot = REPLAY['load_snapshot'](args.snapshot, {field: receipt[field] for field in fields},
                                           args.control, receipt['lane'], receipt['provider'])
        print(json.dumps(make_plan(origin, args.broker_envelope.read_bytes(), args.immutable_pact.read_bytes(),
                                   snapshot, receipt, args.junit, args.run_id), sort_keys=True))
        return 0
    except (ValueError, KeyError, TypeError, OSError, AttributeError) as error:
        print(f'compatibility result plan rejected: {error}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
