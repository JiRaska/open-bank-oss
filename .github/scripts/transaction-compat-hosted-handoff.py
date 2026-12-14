#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Prepare reviewed Transaction Pact handoff evidence without publishing it."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

TOOLS = Path(__file__).resolve().parent
VALIDATOR = runpy.run_path(str(TOOLS / 'validate-transaction-compat-source.py'))
git, require, validate, validate_policy, exact_sha = (
    VALIDATOR[name] for name in ('git', 'require', 'validate', 'validate_policy', 'exact_sha')
)
REPO = 'JiRaska/open-bank-oss'
WORKFLOW = f'{REPO}/.github/workflows/transaction-worker-compatibility.yml@refs/heads/main'
KEYRING = '.github/transaction-worker-compatibility-signing.asc'
MODULE = 'openbank-transaction-service'
PACT_FILES = {
    'openbank-balance-service': ('BalanceCoverPactConsumerTest', 5),
    'openbank-ledger-service': ('LedgerPostJournalPactConsumerTest', 1),
}
CHECKOUT = 'transaction-compat-source'


def control_identity(env):
    control = env.get('GITHUB_SHA')
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and env.get('GITHUB_REF') == 'refs/heads/main'
            and env.get('GITHUB_REPOSITORY') == REPO and env.get('GITHUB_WORKFLOW_REF') == WORKFLOW,
            'compatibility handoff requires the dedicated protected-main workflow')
    require(exact_sha(control) and env.get('GITHUB_WORKFLOW_SHA') == control
            and git('rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == control,
            'trusted control checkout does not match the workflow SHA')
    return control


def fixed_ref(lane, companion):
    require(lane in ('legacy', 'candidate') and exact_sha(companion), 'invalid reviewed Pact lane or companion SHA')
    return f'refs/tags/adr-0355-compat-{lane}-{companion[:12]}'


def obtain_source(control, lane):
    entry = validate_policy(control, lane)
    pact = entry.get('pact')
    require(isinstance(pact, dict) and exact_sha(pact.get('commit')), 'reviewed Pact companion pin is unavailable')
    ref = fixed_ref(lane, pact['commit'])
    allowed_origin = f'https://github.com/{REPO}'
    origin = git('remote', 'get-url', 'origin').decode().strip()
    require(origin in (allowed_origin, allowed_origin + '.git'), 'compatibility source fetch is not from the fixed repository')
    target = f'refs/transaction-compatibility/handoff/{lane}'
    git('fetch', '--no-tags', '--no-write-fetch-head', 'origin', f'{ref}:{target}')
    obtained = git('rev-parse', '--verify', f'{target}^{{commit}}').decode().strip()
    require(obtained == pact['commit'], 'fetched tag target does not match the approved Pact companion')


def reviewed_keyring(control, directory):
    keys = git('show', f'{control}:{KEYRING}')
    require(keys.startswith(b'-----BEGIN PGP PUBLIC KEY BLOCK-----') and b'PRIVATE KEY' not in keys,
            'reviewed public signing keyring is unavailable or malformed')
    os.environ['GNUPGHOME'] = directory
    subprocess.run(['gpg', '--batch', '--import'], input=keys, check=True, capture_output=True)


def verify_junit(report_dir, simple_name, expected_count):
    files = list(report_dir.glob(f'TEST-*.{simple_name}.xml'))
    require(len(files) == 1, 'expected exactly one JUnit report per fixed consumer test')
    root = ET.parse(files[0]).getroot()
    cases = root.findall('testcase')
    require(len(cases) == expected_count and len({case.get('name') for case in cases}) == expected_count,
            'consumer Pact did not run the expected distinct interactions')
    require(all(case.get('name') and not any(case.find(tag) is not None for tag in ('error', 'failure', 'skipped'))
                for case in cases), 'consumer Pact tests did not all succeed')
    return files[0]


def compare_generated(receipt, checkout, out):
    require(git('-C', str(checkout), 'rev-parse', 'HEAD^{commit}').decode().strip() == receipt['pact']['commit'],
            'Pact evidence checkout identity changed')
    out.mkdir()
    contracts = {}
    for provider, (test, expected_count) in PACT_FILES.items():
        name = f'{MODULE}-{provider}.json'
        relative = f'pacts/{name}'
        commit = receipt['pact']['commit'] if provider == 'openbank-balance-service' else receipt['source']
        expected = git('show', f'{commit}:{relative}')
        generated = (checkout / relative).read_bytes()
        require(generated == expected, f'generated {provider} Pact differs from signed evidence')
        report = verify_junit(checkout / MODULE / 'build/test-results/test', test, expected_count)
        (out / report.name).write_bytes(report.read_bytes())
        (out / name).write_bytes(generated)
        contracts[provider] = {'sha256': hashlib.sha256(generated).hexdigest(), 'interactions': expected_count}
    evidence = receipt | {'contracts': contracts, 'publication_ready': False, 'deployment_performed': False}
    (out / 'handoff.json').write_text(json.dumps(evidence, sort_keys=True) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', choices=('prepare', 'finish'))
    parser.add_argument('lane', choices=('legacy', 'candidate'))
    args = parser.parse_args()
    try:
        control = control_identity(os.environ)
        with tempfile.TemporaryDirectory(prefix='transaction-compat-keyring-') as keys:
            reviewed_keyring(control, keys)
            if args.stage == 'prepare':
                obtain_source(control, args.lane)
            receipt = validate(control, args.lane, require_pact=True)
        if args.stage == 'prepare':
            git('worktree', 'add', '--detach', CHECKOUT, receipt['pact']['commit'])
        else:
            compare_generated(receipt, Path(CHECKOUT), Path(os.environ['RUNNER_TEMP']) / 'transaction-compat-handoff')
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError, ET.ParseError) as error:
        detail = str(error) if isinstance(error, ValueError) else 'reviewed evidence or isolated fixture unavailable'
        print(f'compatibility handoff blocked: {detail}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
