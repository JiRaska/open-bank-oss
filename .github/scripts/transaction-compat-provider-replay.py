#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the native provider verifier on one frozen Pact snapshot.

This produces local verification evidence only. A file Pact has no Broker
publication link. Publishing from its evidence is a separate trusted operation.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

TOOLS = Path(__file__).resolve().parent
SELECTOR = runpy.run_path(str(TOOLS / 'transaction-compat-provider-pact.py'))
CONSUMER = SELECTOR['CONSUMER']
LEDGER = 'openbank-ledger-service'
LEDGER_TASK = 'transactionSyntheticProviderPactTest'
PROVIDER_TESTS = {
    'openbank-balance-service': ('balance', 'BalancePactFolderProviderVerificationTest'),
    LEDGER: ('ledger', 'LedgerTransactionSyntheticProviderVerificationTest'),
}
require, exact_sha, git, strict_keys = (SELECTOR[k] for k in ('require', 'exact_sha', 'git', 'strict_keys'))


def expected_snapshot(control, lane, provider):
    require(exact_sha(control) and provider in PROVIDER_TESTS, 'invalid fixed provider replay input')
    source = SELECTOR['validate_source'](control, lane, require_pact=True)
    pins = json.loads(git('show', f"{control}:{SELECTOR['POLICY']}"), object_pairs_hook=strict_keys)
    require(isinstance(pins, dict) and set(pins) == set(PROVIDER_TESTS), 'invalid reviewed provider pins')
    provider_sha = pins[provider]
    require(exact_sha(provider_sha), 'provider source has no reviewed commit pin')
    git('merge-base', '--is-ancestor', provider_sha, control)
    pact_name = f'{CONSUMER}-{provider}.json'
    pact_commit = source['pact']['commit']
    expected, count = SELECTOR['canonical_contract'](git('show', f'{pact_commit}:pacts/{pact_name}'), provider)
    require(count == SELECTOR['PROVIDERS'][provider], 'signed Pact interaction count does not match the fixed provider contract')
    return source, provider_sha, expected, count


def load_snapshot(path, snapshot_receipt, control, lane, provider):
    source, provider_sha, expected, count = expected_snapshot(control, lane, provider)
    require(path.is_file() and not path.is_symlink() and path.stat().st_size <= SELECTOR['LIMIT'],
            'expected a bounded regular Pact snapshot')
    canonical, actual_count = SELECTOR['canonical_contract'](path.read_bytes(), provider)
    require(canonical == expected and actual_count == count, 'snapshot differs from the signed consumer Pact')
    digest = hashlib.sha256(canonical).hexdigest()
    require(snapshot_receipt == {
        'consumer': CONSUMER, 'consumer_version': source['source'], 'provider': provider,
        'provider_version': provider_sha, 'pact_companion': source['pact']['commit'],
        'canonical_pact_sha256': digest, 'interaction_count': count,
    }, 'snapshot receipt does not bind the exact consumer and provider versions')
    return canonical


def replay_environment(environ, cache):
    keys = ('PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'TMPDIR', 'DOCKER_HOST', 'TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE')
    env = {key: environ[key] for key in keys if key in environ}
    env['GRADLE_USER_HOME'] = str(cache)
    return env


def verify_report(report, provider, data):
    package, name = PROVIDER_TESTS[provider]
    test_class = f'com.openbank.{package}.contract.{name}'
    interactions = json.loads(data)['interactions']
    descriptions = {interaction['description'] for interaction in interactions}
    require(len(descriptions) == len(interactions), 'Pact contains duplicate interaction descriptions')
    root = ET.parse(report).getroot()
    cases = root.findall('testcase')
    require(len(cases) == len(descriptions), 'native provider verifier omitted or added interactions')
    passed = set()
    for case in cases:
        require(case.get('classname') == test_class
                and not any(case.find(tag) is not None for tag in ('error', 'failure', 'skipped')),
                'native provider verification is incomplete or failed')
        title = case.get('name', '')
        prefix = f'{CONSUMER} - '
        require(title.startswith(prefix), 'native provider verification did not name the intended file-Pact consumer')
        description = title[len(prefix):]
        require(description in descriptions and description not in passed, 'native report names an unexpected interaction')
        passed.add(description)
    require(passed == descriptions, 'native provider verification did not complete the exact snapshot')
    return sorted(passed)


def native_replay(provider, provider_sha, data, evidence):
    package, test = PROVIDER_TESTS[provider]
    root = git('rev-parse', '--show-toplevel').decode().strip()
    with tempfile.TemporaryDirectory(prefix='transaction-compat-provider-') as name:
        temporary = Path(name)
        checkout = temporary / 'provider'
        git('clone', '--quiet', '--shared', '--no-checkout', root, str(checkout))
        git('-C', str(checkout), 'checkout', '--quiet', '--detach', provider_sha)
        verifier = checkout / provider / f'src/test/kotlin/com/openbank/{package}/contract/{test}.kt'
        source = verifier.read_text()
        if provider == LEDGER:
            require('@PactSource(TransactionSyntheticSnapshotLoader::class)' in source,
                    'reviewed Ledger provider no longer uses the pinned synthetic snapshot loader')
            fixture = temporary / 'ledger.json'
            task = LEDGER_TASK
            task_args = [
                f'-Dtransaction.synthetic.pact.file={fixture}',
                f'-Dtransaction.synthetic.pact.sha256={hashlib.sha256(data).hexdigest()}',
                '-Dpact.verifier.publishResults=false',
            ]
        else:
            require('@PactFolder("../pacts")' in source, 'reviewed Balance provider no longer uses the local PactFolder loader')
            (checkout / 'pacts').rename(temporary / 'unselected-pacts')
            (checkout / 'pacts').mkdir()
            fixture = checkout / 'pacts' / f'{CONSUMER}-{provider}.json'
            task = 'providerPactTest'
            init = temporary / 'focus-provider.init.gradle'
            init.write_text(f"""gradle.projectsEvaluated {{
    rootProject.project(':{provider}').tasks.named('{task}', Test).configure {{
        setIncludes(['**/{test}.class'])
        systemProperty('pact.verifier.publishResults', 'false')
    }}
}}
""")
            task_args = ['--init-script', str(init)]
        fixture.write_bytes(data)
        fixture.chmod(0o400)
        subprocess.run(['./gradlew', '--no-daemon', '--no-build-cache', '--max-workers=2', *task_args,
                        f':{provider}:{task}', '--console=plain'], cwd=checkout,
                       env=replay_environment(os.environ, temporary / 'gradle'), check=True)
        require(fixture.read_bytes() == data, 'native verifier snapshot changed during verification')
        report = checkout / provider / f'build/test-results/{task}/TEST-com.openbank.{package}.contract.{test}.xml'
        passed = verify_report(report, provider, data)
        shutil.copyfile(report, evidence / 'native-provider-junit.xml')
        return passed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--control', required=True)
    parser.add_argument('--lane', required=True, choices=('legacy', 'candidate'))
    parser.add_argument('--provider', required=True, choices=sorted(PROVIDER_TESTS))
    parser.add_argument('--snapshot', type=Path, required=True)
    parser.add_argument('--snapshot-receipt', type=Path, required=True)
    parser.add_argument('--evidence', type=Path, required=True)
    args = parser.parse_args()
    try:
        receipt = json.loads(args.snapshot_receipt.read_bytes(), object_pairs_hook=strict_keys)
        data = load_snapshot(args.snapshot, receipt, args.control, args.lane, args.provider)
        args.evidence.mkdir()
        passed = native_replay(args.provider, receipt['provider_version'], data, args.evidence)
        receipt.update(passed=passed, control=args.control, lane=args.lane, broker_publication_performed=False)
        (args.evidence / 'provider-replay.json').write_text(json.dumps(receipt, sort_keys=True) + '\n')
        return 0
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError, ET.ParseError) as error:
        message = str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else 'native replay inputs or execution unavailable'
        print(f'compatibility provider replay failed: {message}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
