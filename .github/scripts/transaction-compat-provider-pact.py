#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Read an exact Transaction compatibility Pact using the trusted provider runner.

This preflight only selects and reads the Pact. It neither publishes a contract
nor performs an image operation. Invoke the native verifier only through the
reviewed provider workflow, with the exact selected URL and provider checkout.
"""

import argparse
import base64
import hashlib
import json
import os
import re
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request

SCRIPT_DIR = Path(__file__).resolve().parent
SOURCE = runpy.run_path(str(SCRIPT_DIR / 'validate-transaction-compat-source.py'))
validate_source, git, strict_keys = (SOURCE[name] for name in ('validate', 'git', 'strict_keys'))
require, exact_sha = (SOURCE[name] for name in ('require', 'exact_sha'))
CONSUMER = 'openbank-transaction-service'
PROVIDERS = {'openbank-balance-service': 5, 'openbank-ledger-service': 2}
POLICY = '.github/transaction-worker-compatibility-providers.json'
ORIGIN_POLICY = '.github/transaction-worker-compatibility-broker-origin.sha256'
WORKFLOW = 'JiRaska/open-bank-oss/.github/workflows/transaction-worker-compatibility.yml@refs/heads/main'
LIMIT = 4 * 1024 * 1024


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        raise ValueError('exact compatibility Pact fetch redirected')


def canonical_contract(data, provider):
    payload = json.loads(data, object_pairs_hook=strict_keys)
    require(isinstance(payload, dict), 'invalid Pact document')
    require(payload.get('consumer') == {'name': CONSUMER}
            and payload.get('provider') == {'name': provider}, 'Pact participants do not match the fixed pair')
    payload.pop('_links', None)  # Pact Broker decorates the stored document with HAL links.
    interactions = payload.get('interactions')
    require(isinstance(interactions, list) and interactions, 'Pact contains no interactions')
    return json.dumps(payload, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode(), len(interactions)


def request_identity(env, lane, provider):
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and env.get('GITHUB_REF') == 'refs/heads/main',
            'compatibility Pact requires a protected-main manual workflow')
    require(env.get('GITHUB_WORKFLOW_REF') == WORKFLOW, 'unexpected compatibility workflow identity')
    control = env.get('GITHUB_SHA')
    require(exact_sha(control) and env.get('GITHUB_WORKFLOW_SHA') == control,
            'compatibility Pact requires the triggering main workflow SHA')
    require(provider in PROVIDERS, 'unsupported compatibility provider')
    source = validate_source(control, lane, require_pact=True)
    policy = json.loads(git('show', f'{control}:{POLICY}'), object_pairs_hook=strict_keys)
    require(isinstance(policy, dict) and set(policy) == PROVIDERS.keys(), 'missing fixed Balance and Ledger provider policies')
    version = policy[provider]
    require(exact_sha(version), 'selected provider has no reviewed exact version pin')
    git('merge-base', '--is-ancestor', version, control)
    return source, version


def https_origin(broker):
    require(isinstance(broker, str) and broker.startswith('https://')
            and not any(ch.isspace() or ord(ch) < 32 for ch in broker), 'invalid HTTPS Pact Broker origin')
    url = urllib.parse.urlsplit(broker)
    require(url.scheme == 'https' and url.hostname is not None and url.username is None and url.password is None
            and url.path in ('', '/') and not url.query and not url.fragment, 'invalid HTTPS Pact Broker origin')
    return broker.rstrip('/')


def reviewed_broker(control, env):
    broker = https_origin(env.get('PACT_BROKER_URL'))
    expected = git('show', f'{control}:{ORIGIN_POLICY}').decode().strip()
    require(re.fullmatch(r'[a-f0-9]{64}', expected) is not None
            and hashlib.sha256(broker.encode()).hexdigest() == expected,
            'Pact Broker HTTPS origin does not match the reviewed pin')
    return broker


def exact_url(broker, provider, version):
    origin = https_origin(broker)
    require(provider in PROVIDERS and exact_sha(version), 'invalid exact Pact selector')
    return f'{origin}/pacts/provider/{provider}/consumer/{CONSUMER}/version/{version}'


def read_broker_pact(url, env):
    username, password = env.get('PACT_BROKER_USERNAME'), env.get('PACT_BROKER_PASSWORD')
    require(username and password, 'Pact Broker credentials unavailable on this runner')
    token = base64.b64encode(f'{username}:{password}'.encode()).decode()
    request = urllib.request.Request(url, headers={'Authorization': f'Basic {token}', 'Accept': 'application/json'})
    try:
        with urllib.request.build_opener(NoRedirect).open(request, timeout=30) as response:
            data = response.read(LIMIT + 1)
    except urllib.error.HTTPError as error:
        raise ValueError(f'exact compatibility Pact fetch failed (HTTP {error.code})') from None
    except urllib.error.URLError:
        raise ValueError('exact compatibility Pact fetch failed (transport error)') from None
    require(len(data) <= LIMIT, 'exact compatibility Pact exceeds size limit')
    return data


def preflight(env, lane, provider, checkout, *, fetch=read_broker_pact):
    source, expected_provider = request_identity(env, lane, provider)
    head = git('-C', str(checkout), 'rev-parse', '--verify', 'HEAD^{commit}').decode().strip()
    require(head == expected_provider, 'provider checkout does not match the reviewed provider pin')
    require(not git('-C', str(checkout), 'status', '--porcelain', '--untracked-files=normal'),
            'provider checkout is not clean')
    expected_file = f'pacts/{CONSUMER}-{provider}.json'
    expected_commit = source['pact']['commit']
    expected, count = canonical_contract(git('show', f'{expected_commit}:{expected_file}'), provider)
    require(count == PROVIDERS[provider], 'signed Pact does not contain the expected interaction count')
    url = exact_url(reviewed_broker(source['control'], env), provider, source['source'])
    actual, _ = canonical_contract(fetch(url, env), provider)
    require(actual == expected, 'broker Pact content differs from the signed source')
    return actual, {
        'consumer': CONSUMER, 'consumer_version': source['source'], 'provider': provider,
        'provider_version': expected_provider, 'pact_companion': source['pact']['commit'],
        'canonical_pact_sha256': hashlib.sha256(actual).hexdigest(), 'interaction_count': count,
    }


def save_snapshot(data, runner_temp):
    with tempfile.NamedTemporaryFile(prefix='transaction-compat-pact-', suffix='.json',
                                    dir=runner_temp, delete=False) as snapshot:
        snapshot.write(data)
    path = Path(snapshot.name)
    path.chmod(0o400)
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lane', required=True, choices=('legacy', 'candidate'))
    parser.add_argument('--provider', required=True, choices=sorted(PROVIDERS))
    parser.add_argument('--provider-checkout', type=Path, required=True)
    args = parser.parse_args()
    try:
        data, receipt = preflight(os.environ, args.lane, args.provider, args.provider_checkout)
        snapshot = save_snapshot(data, os.environ['RUNNER_TEMP'])
        with open(os.environ['GITHUB_ENV'], 'a', encoding='utf-8') as output:
            output.write(f'TRANSACTION_COMPAT_PACT_FILE={snapshot}\n')
            output.write(f'TRANSACTION_COMPAT_PACT_SHA256={receipt["canonical_pact_sha256"]}\n')
        print(json.dumps(receipt, sort_keys=True))
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
        # Git failures can carry local command arguments. Keep remote/credential material private.
        message = 'compatibility Pact prerequisites unavailable' if isinstance(error, (OSError, KeyError,
                                                                                 subprocess.CalledProcessError)) else str(error)
        print(f'compatibility Pact preflight rejected: {message}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
