#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Validate one immutable Transaction worker source against a committed control policy.

The caller must supply the trusted main workflow's checkout SHA and a trusted
OpenPGP keyring. The policy path is fixed within that commit. This command never
checks out or executes the selected source and grants no publishing authority.
"""

import argparse
import hashlib
import json
import re
import subprocess
import sys
import tomllib
from pathlib import Path

POLICY = '.github/transaction-worker-compatibility.json'
VERSIONS = 'openbank-libs/gradle/libs.versions.toml'
BUILD = 'openbank-transaction-service/build.gradle.kts'
MIGRATIONS = 'openbank-transaction-service/src/main/resources/db/migration'
SDK = {'legacy': '1.25.1', 'candidate': '1.40.0'}
PACT_JSON = 'pacts/openbank-transaction-service-openbank-balance-service.json'
PACT_PATHS = {
    'openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/BalanceCoverPactConsumerTest.kt',
    'openbank-transaction-service/src/test/kotlin/com/openbank/transaction/contract/LedgerPostJournalPactConsumerTest.kt',
    PACT_JSON,
    'pacts/openbank-transaction-service-openbank-ledger-service.json',
}
SHA = re.compile(r'[a-f0-9]{40}')
FINGERPRINT = re.compile(r'(?:[A-F0-9]{40}|[A-F0-9]{64})')
ALLOWED_PATH = re.compile(
    r'(?:docs/threat-models/openbank-transaction-service\.md|'
    r'openbank-transaction-service/src/(?:'
    r'(?:main|test)/kotlin/[\w./-]+\.kt|main/resources/docs/[\w./-]+\.md))',
    re.ASCII,
)


class InvalidSource(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise InvalidSource(reason)


def git(*args):
    return subprocess.run(['git', '--no-replace-objects', *args], capture_output=True, check=True).stdout


def strict_keys(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'duplicate policy key')
        result[key] = value
    return result


def exact_sha(value):
    return isinstance(value, str) and SHA.fullmatch(value) is not None


def validate_policy(control, lane):
    require(exact_sha(control), 'control must be a full lowercase commit SHA')
    require(git('rev-parse', '--verify', f'{control}^{{commit}}').decode().strip() == control,
            'control must resolve to itself as a commit')
    policy = json.loads(git('show', f'{control}:{POLICY}'), object_pairs_hook=strict_keys)
    require(isinstance(policy, dict) and set(policy) == set(SDK), 'policy must contain exactly both worker lanes')
    entry = policy[lane]
    fields = {'base', 'tree', 'commits', 'signer', 'paths'}
    require(isinstance(entry, dict) and set(entry) in (fields, fields | {'pact'}), 'invalid lane fields')
    require(exact_sha(entry['base']) and exact_sha(entry['tree']), 'invalid base or tree SHA')
    commits = entry['commits']
    require(isinstance(commits, list) and 1 <= len(commits) <= 2 and all(map(exact_sha, commits)),
            'lane must pin one or two full commit SHAs in order')
    require(len(set(commits)) == len(commits), 'candidate commits must be distinct')
    signer = entry['signer']
    require(isinstance(signer, str) and FINGERPRINT.fullmatch(signer) is not None,
            'invalid pinned OpenPGP fingerprint')
    paths = entry['paths']
    require(isinstance(paths, list) and paths and all(isinstance(p, str) and ALLOWED_PATH.fullmatch(p)
                                                     for p in paths), 'forbidden policy path')
    require(len(set(paths)) == len(paths), 'duplicate policy path')
    return entry


def check_signature(commit, fingerprint):
    result = subprocess.run(
        ['git', '--no-replace-objects', 'verify-commit', '--raw', commit], capture_output=True, check=True,
    )
    statuses = [line.split() for line in result.stderr.splitlines() if line.startswith(b'[GNUPG:] VALIDSIG ')]
    require(len(statuses) == 1 and statuses[0][2] == fingerprint.encode(), 'commit signer does not match policy')


def checked_paths(parent, commit, *, modifications_only=False):
    raw = git('diff-tree', '--no-commit-id', '-r', '--no-renames', '--raw', '-z', parent, commit)
    parts = raw.split(b'\0')[:-1]
    require(len(parts) % 2 == 0, 'malformed tree diff')
    paths = set()
    for metadata, path in zip(parts[::2], parts[1::2], strict=True):
        previous_mode, mode, _, _, status = metadata.split()
        require(previous_mode in {b':000000', b':100644'} and mode in {b'000000', b'100644'}
                and status in {b'A', b'M', b'D'}, 'source diff contains a nonregular file or unsupported edit')
        require(not modifications_only or status == b'M', 'Pact companion must modify existing regular files')
        paths.add(path.decode())
    return paths


def validate_pact(source, entry):
    require(isinstance(entry, dict) and set(entry) == {'commit', 'tree', 'signer'}, 'invalid Pact companion fields')
    commit, tree, signer = entry['commit'], entry['tree'], entry['signer']
    require(exact_sha(commit) and exact_sha(tree), 'invalid Pact companion commit or tree SHA')
    require(isinstance(signer, str) and FINGERPRINT.fullmatch(signer) is not None, 'invalid Pact signer fingerprint')
    require(git('rev-parse', '--verify', f'{commit}^{{tree}}').decode().strip() == tree,
            'Pact companion tree does not match policy')
    require(git('show', '-s', '--format=%P', commit).decode().split() == [source],
            'Pact companion is not a single direct child of the validated worker source')
    check_signature(commit, signer)
    require(checked_paths(source, commit, modifications_only=True) == PACT_PATHS,
            'Pact companion must change exactly the approved test and Pact files')
    return {'commit': commit, 'tree': tree, 'runtime_parent': source}


def declared_sdk(source, lane):
    build = git('show', f'{source}:{BUILD}').decode()
    if lane == 'legacy':
        versions = re.findall(r'^\s*implementation\("io\.temporal:temporal-sdk:([0-9.]+)"\)\s*$', build, re.MULTILINE)
        require(len(versions) == 1, 'Temporal SDK does not match lane build declaration')
        return versions[0]

    require(re.search(r'^\s*implementation\(libs\.temporal\.sdk\)\s*$', build, re.MULTILINE),
            'Temporal SDK does not match lane build declaration')
    catalog = tomllib.loads(git('show', f'{source}:{VERSIONS}').decode())
    versions, libraries = catalog.get('versions'), catalog.get('libraries')
    require(isinstance(versions, dict) and isinstance(libraries, dict), 'invalid Temporal version catalog')
    alias = libraries.get('temporal-sdk')
    require(alias == {'module': 'io.temporal:temporal-sdk', 'version': {'ref': 'temporal'}},
            'invalid Temporal SDK catalog alias')
    return versions.get('temporal')


def validate(control, lane, *, require_pact=False):
    entry = validate_policy(control, lane)
    base, source, tree = entry['base'], entry['commits'][-1], entry['tree']
    git('merge-base', '--is-ancestor', base, control)
    require(git('rev-parse', '--verify', f'{source}^{{tree}}').decode().strip() == tree,
            'source tree does not match policy')
    parent = base
    touched = set()
    for commit in entry['commits']:
        parents = git('show', '-s', '--format=%P', commit).decode().split()
        require(parents == [parent], 'commit is not the next single-parent revision from the approved base')
        check_signature(commit, entry['signer'])
        touched.update(checked_paths(parent, commit))
        parent = commit
    require(touched == set(entry['paths']), 'complete history path set differs from approved policy')
    migrations = git('ls-tree', '-r', '-z', '--name-only', source, '--', MIGRATIONS).split(b'\0')
    require(not any(p.rsplit(b'/', 1)[-1].startswith(b'V29__') for p in migrations),
            'compatibility source includes the paused V29 migration')
    version = declared_sdk(source, lane)
    require(version == SDK[lane], 'Temporal SDK does not match lane')
    receipt = {'lane': lane, 'source': source, 'tree': tree, 'base': base, 'sdk': version, 'control': control}
    if 'pact' in entry:
        receipt['pact'] = validate_pact(source, entry['pact'])
    else:
        require(not require_pact, 'policy has no Pact companion for this lane')
    return receipt


def publication_preflight(receipt, generated):
    pact = receipt['pact']
    committed = git('show', f"{pact['commit']}:{PACT_JSON}")
    require(generated == committed, 'generated Pact bytes differ from the approved companion')
    contract = json.loads(committed, object_pairs_hook=strict_keys)
    require(isinstance(contract, dict)
            and contract.get('consumer') == {'name': 'openbank-transaction-service'}
            and contract.get('provider') == {'name': 'openbank-balance-service'}, 'unexpected Balance Pact participants')
    receipt['pact'] = pact | {'sha256': hashlib.sha256(committed).hexdigest()}
    receipt['publication'] = {
        'ready': False,
        'reason': 'exact-runtime Pact qualification is unavailable for pre-V29 compatibility sources',
        'required_providers': ['openbank-balance-service', 'openbank-ledger-service'],
    }
    return receipt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--control', required=True, help='trusted full main workflow commit SHA')
    parser.add_argument('--lane', required=True, choices=SDK)
    parser.add_argument('--require-pact-companion', action='store_true', help='reject a lane without pinned Pact evidence')
    parser.add_argument('--publication-preflight', type=Path, metavar='GENERATED_PACT',
                        help='compare generated Pact bytes and emit a blocked publication record')
    args = parser.parse_args()
    try:
        result = validate(args.control, args.lane,
                          require_pact=args.require_pact_companion or args.publication_preflight is not None)
        if args.publication_preflight is not None:
            result = publication_preflight(result, args.publication_preflight.read_bytes())
    except subprocess.CalledProcessError as error:
        print(f'compatibility source rejected: git {error.cmd[2]} failed', file=sys.stderr)
        return 1
    except (ValueError, KeyError, OSError) as error:
        print(f'compatibility source rejected: {error}', file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True))
    return 3 if args.publication_preflight is not None else 0


if __name__ == '__main__':
    raise SystemExit(main())
