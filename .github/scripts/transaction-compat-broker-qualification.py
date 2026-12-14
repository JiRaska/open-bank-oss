#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Revalidate immutable hosted Transaction evidence and operate on exact Broker versions."""

import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import re
import runpy
import stat
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile

TOOLS = Path(__file__).resolve().parent
HANDOFF = runpy.run_path(str(TOOLS / 'transaction-compat-hosted-handoff.py'))
SELECTOR = runpy.run_path(str(TOOLS / 'transaction-compat-provider-pact.py'))
REPO, SERVICE = HANDOFF['REPO'], HANDOFF['MODULE']
LANES = ('legacy', 'candidate')
WORKFLOW_PATH = '.github/workflows/transaction-worker-compatibility-broker.yml'
VERIFY_WORKFLOW_PATH = '.github/workflows/transaction-worker-compatibility-broker-verify.yml'
READ_ENVIRONMENT = 'transaction-compat-broker-read'
READ_POLICY = '.github/transaction-worker-compatibility-broker-read.json'
PRODUCER_PATH = '.github/workflows/transaction-worker-compatibility.yml'
POLICY = '.github/transaction-worker-compatibility-providers.json'
WRITER_POLICY = '.github/transaction-worker-compatibility-broker-writer.json'
LIMIT = 8 * 1024 * 1024
require, exact_sha, git = (HANDOFF[name] for name in ('require', 'exact_sha', 'git'))


def positive_number(value):
    return type(value) is int and value > 0


def json_object(data):
    value = json.loads(data, object_pairs_hook=HANDOFF['VALIDATOR']['strict_keys'])
    require(isinstance(value, dict), 'expected a JSON object')
    return value


def api(path):
    return subprocess.check_output(['gh', 'api', '--hostname', 'github.com', f'repos/{REPO}/{path}'], timeout=60)


def validate_control(env, stage='preflight'):
    return validate_workflow(env, VERIFY_WORKFLOW_PATH if stage == 'verify' else WORKFLOW_PATH)


def validate_workflow(env, workflow):
    control = env.get('GITHUB_SHA')
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and env.get('GITHUB_REF') == 'refs/heads/main'
            and env.get('GITHUB_REPOSITORY') == REPO and env.get('GITHUB_SERVER_URL') == 'https://github.com'
            and env.get('GITHUB_WORKFLOW_REF') == f'{REPO}/{workflow}@refs/heads/main',
            'requires the fixed protected-main Broker workflow')
    require(exact_sha(control) and env.get('GITHUB_WORKFLOW_SHA') == control
            and git('rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == control,
            'Broker control does not match the trusted main checkout')
    return control


def reviewed_read_environment(control, fetch=api):
    return reviewed_environment(control, READ_ENVIRONMENT, READ_POLICY, fetch)


def reviewed_environment(control, environment, policy, fetch=api):
    pin = json_object(git('show', f'{control}:{policy}'))
    require(set(pin) == {'environment_id', 'reviewers', 'username_sha256'}
            and positive_number(pin['environment_id'])
            and isinstance(pin['reviewers'], list) and 1 <= len(pin['reviewers']) <= 6
            and re.fullmatch(r'[a-f0-9]{64}', pin['username_sha256']),
            'invalid reviewed Broker read environment policy')
    expected_reviewers = set()
    for reviewer in pin['reviewers']:
        require(set(reviewer) == {'type', 'id'} and reviewer['type'] in ('User', 'Team')
                and positive_number(reviewer['id']), 'invalid reviewed Broker environment reviewer')
        expected_reviewers.add((reviewer['type'], reviewer['id']))
    require(len(expected_reviewers) == len(pin['reviewers']), 'duplicate reviewed Broker environment reviewer')
    path = f'environments/{environment}'
    live = json_object(fetch(path))
    require(live.get('name') == environment and live.get('id') == pin['environment_id']
            and live.get('deployment_branch_policy') == {'protected_branches': False, 'custom_branch_policies': True},
            'Broker verify environment identity or branch policy changed')
    require(live.get('can_admins_bypass') is False, 'Broker environment must disable administrator bypass')
    rules = [rule for rule in live['protection_rules'] if rule.get('type') == 'required_reviewers']
    require(len(rules) == 1 and rules[0].get('prevent_self_review') is True,
            'Broker verify environment requires independent approval')
    reviewers = [(value['type'], value['reviewer']['id']) for value in rules[0]['reviewers']]
    require(len(reviewers) == len(expected_reviewers) and set(reviewers) == expected_reviewers,
            'Broker verify environment reviewers differ from the approved list')
    branches = json_object(fetch(f'{path}/deployment-branch-policies?per_page=100'))
    require(branches.get('total_count') == 1 and len(branches['branch_policies']) == 1
            and branches['branch_policies'][0].get('type') == 'branch'
            and branches['branch_policies'][0].get('name') == 'main',
            'Broker verify environment must allow branch main only')
    return pin['username_sha256']


def reviewed_read_credentials(username_sha, env):
    username = env.get('TRANSACTION_COMPAT_BROKER_READ_USERNAME')
    password = env.get('TRANSACTION_COMPAT_BROKER_READ_PASSWORD')
    require(username and password and hashlib.sha256(username.encode()).hexdigest() == username_sha,
            'reviewed read-only Broker principal unavailable')
    return {'PACT_BROKER_USERNAME': username, 'PACT_BROKER_PASSWORD': password,
            'PACT_BROKER_URL': env.get('TRANSACTION_COMPAT_BROKER_READ_URL')}


def locate_artifacts(run_id, control, fetch=api):
    require(positive_number(run_id), 'invalid handoff run ID')
    run_path = f'actions/runs/{run_id}'
    run = json_object(fetch(run_path))
    require(run.get('id') == run_id and run.get('event') == 'workflow_dispatch'
            and run.get('head_branch') == 'main' and run.get('head_sha') == control
            and run.get('path') in (PRODUCER_PATH, PRODUCER_PATH + '@refs/heads/main')
            and (run.get('head_repository') or {}).get('full_name') == REPO
            and (run.get('repository') or {}).get('full_name') == REPO
            and run.get('status') == 'completed' and run.get('conclusion') == 'success',
            'handoff run is not successful for the exact protected-main producer')
    attempt = run.get('run_attempt')
    require(positive_number(attempt), 'invalid handoff run attempt')
    jobs = json_object(fetch(f'{run_path}/attempts/{attempt}/jobs?per_page=100'))
    expected_jobs = {f'{lane} worker Pact evidence' for lane in LANES}
    require(jobs.get('total_count') == 2 and len(jobs.get('jobs', [])) == 2
            and {job.get('name') for job in jobs['jobs']} == expected_jobs
            and all(job.get('run_attempt') == attempt and job.get('head_sha') == control
                    and job.get('status') == 'completed' and job.get('conclusion') == 'success' for job in jobs['jobs']),
            'both exact handoff lanes must succeed on the same attempt')
    artifacts = json_object(fetch(f'{run_path}/artifacts?per_page=100'))
    require(artifacts.get('total_count') == len(artifacts.get('artifacts', [])), 'incomplete artifact listing')
    selected = {}
    for lane in LANES:
        matches = [item for item in artifacts['artifacts']
                   if item.get('name') == f'transaction-compat-handoff-{lane}-{attempt}']
        require(len(matches) == 1, 'missing or duplicate handoff artifact')
        item = matches[0]
        require(positive_number(item.get('id')) and item.get('expired') is False
                and positive_number(item.get('size_in_bytes')) and item['size_in_bytes'] <= LIMIT
                and re.fullmatch(r'sha256:[a-f0-9]{64}', item.get('digest') or '') is not None,
                'handoff artifact is unavailable or lacks its GitHub digest')
        selected[lane] = item
    require(selected['legacy']['id'] != selected['candidate']['id'], 'lane artifacts cannot share an ID')
    return selected


def artifact_files(item, fetch=api):
    binary = fetch(f"actions/artifacts/{item['id']}/zip")
    require(len(binary) == item['size_in_bytes'] and hashlib.sha256(binary).hexdigest() == item['digest'][7:],
            'handoff archive does not match the GitHub size and digest')
    expected = {'handoff.json'}
    for provider, (test, _) in HANDOFF['PACT_FILES'].items():
        expected.update((f'{SERVICE}-{provider}.json', f'TEST-com.openbank.transaction.contract.{test}.xml'))
    with zipfile.ZipFile(io.BytesIO(binary)) as archive:
        entries = archive.infolist()
        require(len(entries) == len(expected) and {entry.filename for entry in entries} == expected,
                'handoff archive has an unexpected file set')
        require(sum(entry.file_size for entry in entries) <= LIMIT
                and all(stat.S_IFMT(entry.external_attr >> 16) in (0, stat.S_IFREG) for entry in entries),
                'handoff archive contains an oversized or nonregular member')
        return {entry.filename: archive.read(entry) for entry in entries}


def verify_handoff(control, lane, files, temporary):
    HANDOFF['obtain_source'](control, lane)
    runtime = HANDOFF['validate'](control, lane, require_pact=True)
    contracts = {}
    for provider, (test, count) in HANDOFF['PACT_FILES'].items():
        name = f'{SERVICE}-{provider}.json'
        commit = runtime['pact']['commit']
        expected = git('show', f'{commit}:pacts/{name}')
        require(files[name] == expected, 'handoff Pact bytes differ from signed source')
        _, actual_count = SELECTOR['canonical_contract'](expected, provider)
        require(actual_count == count, 'handoff Pact interaction count does not match the fixed provider contract')
        report = f'TEST-com.openbank.transaction.contract.{test}.xml'
        (temporary / report).write_bytes(files[report])
        HANDOFF['verify_junit'](temporary, test, count)
        contracts[provider] = {'sha256': hashlib.sha256(expected).hexdigest(), 'interactions': count}
    expected = runtime | {'contracts': contracts, 'publication_ready': False, 'deployment_performed': False}
    supplied = json_object(files['handoff.json'])
    require(supplied.get('publication_ready') is False and supplied.get('deployment_performed') is False
            and supplied == expected, 'handoff manifest does not match the exact reverified runtime and contracts')
    return expected


def provider_pins(control):
    pins = json_object(git('show', f'{control}:{POLICY}'))
    require(set(pins) == SELECTOR['PROVIDERS'].keys() and all(exact_sha(value) for value in pins.values()),
            'both reviewed exact provider pins are required')
    for version in pins.values():
        git('merge-base', '--is-ancestor', version, control)
    return pins


def publication_body(receipt, files, run_id):
    lane = receipt['lane']
    require(lane in LANES and exact_sha(receipt['source']), 'invalid publication runtime')
    branch = f'adr-0355-compat-{lane}'
    contracts = []
    for provider in sorted(HANDOFF['PACT_FILES']):
        data = files[f'{SERVICE}-{provider}.json']
        _, count = SELECTOR['canonical_contract'](data, provider)
        require(count == SELECTOR['PROVIDERS'][provider], 'signed Pact interaction count does not match the fixed provider contract')
        contracts.append({'consumerName': SERVICE, 'providerName': provider, 'specification': 'pact',
                          'contentType': 'application/json', 'content': base64.b64encode(data).decode()})
    return {'pacticipantName': SERVICE, 'pacticipantVersionNumber': receipt['source'], 'branch': branch,
            'tags': [branch], 'buildUrl': f'https://github.com/{REPO}/actions/runs/{run_id}', 'contracts': contracts}


def verify_matrix(data, source, pins, broker):
    matrix = json_object(data)
    summary = matrix.get('summary') or {}
    require(summary.get('deployable') is True and all(type(summary.get(k)) is int and summary[k] == 0
                for k in ('failed', 'unknown', 'ignored')), 'Pact Broker matrix is not completely qualified')
    expected = {(SERVICE, source, provider, version) for provider, version in pins.items()}
    observed = set()
    pact_versions = {}
    rows = matrix.get('matrix')
    require(isinstance(rows, list) and len(rows) == len(expected), 'matrix lacks the required exact provider rows')
    for row in rows:
        consumer, provider = row.get('consumer') or {}, row.get('provider') or {}
        key = (consumer.get('name'), (consumer.get('version') or {}).get('number'),
               provider.get('name'), (provider.get('version') or {}).get('number'))
        verification = row.get('verificationResult') or {}
        require(key in expected and key not in observed and not row.get('ignored')
                and verification.get('success') is True,
                'matrix includes a wrong, duplicate, ignored or unsuccessful exact row')
        provider_name = provider['name']
        match = re.fullmatch(
            re.escape(f'{broker}/pacts/provider/{provider_name}/consumer/{SERVICE}/pact-version/')
            + r'([a-f0-9]{40}|[a-f0-9]{64})/metadata/[A-Za-z0-9_-]+/verification-results/[0-9]+',
            ((verification.get('_links') or {}).get('self') or {}).get('href', ''),
        )
        require(match is not None, 'matrix verification does not identify an immutable Pact at the reviewed origin')
        pact_versions[provider_name] = match[1]
        observed.add(key)
    require(observed == expected, 'matrix does not qualify every required contract')
    return pact_versions


def matrix_url(broker, source, pins):
    base = SELECTOR['https_origin'](broker)
    query = [('latestby', 'cvpv')]
    for participant, version in [(SERVICE, source), *sorted(pins.items())]:
        query.extend((('q[][pacticipant]', participant), ('q[][version]', version)))
    return f'{base}/matrix?{urllib.parse.urlencode(query)}'


def broker_request(url, env, *, body=None, allow_missing=False, creation_receipt=False):
    username, password = env.get('PACT_BROKER_USERNAME'), env.get('PACT_BROKER_PASSWORD')
    require(username and password, 'approved Broker credentials unavailable')
    token = base64.b64encode(f'{username}:{password}'.encode()).decode()
    headers = {'Authorization': f'Basic {token}', 'Accept': 'application/json'}
    if body is not None:
        headers['Content-Type'] = 'application/json'
    request = urllib.request.Request(url, data=body, headers=headers)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), SELECTOR['NoRedirect']())
    try:
        with opener.open(request, timeout=30) as response:
            data = response.read(LIMIT + 1)
            location = response.headers.get('Location') if creation_receipt else None
            if creation_receipt:
                require(response.status == 201 and location, 'Broker result creation did not return a receipt')
    except urllib.error.HTTPError as error:
        if allow_missing and error.code == 404:
            return None
        raise ValueError(f'Broker request rejected (HTTP {error.code})') from None
    except (TimeoutError, urllib.error.URLError):
        raise ValueError('Broker transport failed; reconcile exact versions before retrying') from None
    require(len(data) <= LIMIT, 'Broker response exceeds size limit')
    return (location, data) if creation_receipt else data


def require_writer_exclusion(control, verified):
    approval = json_object(git('show', f'{control}:{WRITER_POLICY}'))
    expected = {receipt['lane']: receipt['source'] for receipt, _ in verified}
    require(approval == {'mode': 'exclusive-writer', 'runtime_versions': expected},
            'Broker write requires reviewed exclusion of other writers for these exact runtime versions')


def read_existing(receipt, files, broker, env, read, *, allow_missing):
    missing = []
    for provider in sorted(HANDOFF['PACT_FILES']):
        expected, _ = SELECTOR['canonical_contract'](files[f'{SERVICE}-{provider}.json'], provider)
        url = SELECTOR['exact_url'](broker, provider, receipt['source'])
        data = read(url, env, allow_missing=allow_missing)
        if data is None:
            missing.append(provider)
        else:
            actual, _ = SELECTOR['canonical_contract'](data, provider)
            require(expected == actual, 'Broker already has different content for a protected runtime version')
    return missing


def publish_exact(verified, run_id, env, broker, *, request=broker_request):
    # Inspect all four existing versions before any write. The reviewed exclusion
    # is still required: the Broker's consumer-version publish API has no CAS here.
    candidates = [(receipt, files, publication_body(receipt, files, run_id),
                   read_existing(receipt, files, broker, env, request, allow_missing=True))
                  for receipt, files in verified]
    for receipt, files, body, missing in candidates:
        if missing:
            body['contracts'] = [pact for pact in body['contracts'] if pact['providerName'] in missing]
            request(broker + '/contracts/publish', env, body=json.dumps(body).encode())
        require(not read_existing(receipt, files, broker, env, request, allow_missing=False),
                'Broker readback is missing a published exact contract')


def broker_action(operation, verified, pins, run_id, env, control, broker):
    if operation == 'publish':
        require_writer_exclusion(control, verified)
        publish_exact(verified, run_id, env, broker)
        return {}
    evidence = {}
    for receipt, files in verified:
        source = receipt['source']
        evidence[receipt['lane']] = {}
        for provider in sorted(pins):
            pair = {provider: pins[provider]}
            matrix = broker_request(matrix_url(broker, source, pair), env)
            version = verify_matrix(matrix, source, pair, broker)[provider]
            # Never follow a broker-provided link. Fetch the exact version named by the
            # approved-origin verification row through the fixed immutable content route.
            url = f'{broker}/pacts/provider/{provider}/consumer/{SERVICE}/pact-version/{version}'
            expected, _ = SELECTOR['canonical_contract'](files[f'{SERVICE}-{provider}.json'], provider)
            actual, _ = SELECTOR['canonical_contract'](broker_request(url, env), provider)
            require(expected == actual, 'verified immutable Broker Pact differs from the signed handoff')
            evidence[receipt['lane']][provider] = {'pact_version': version,
                                                    'canonical_sha256': hashlib.sha256(actual).hexdigest()}
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', choices=('preflight', 'publish', 'verify'))
    parser.add_argument('run_id', type=int)
    args = parser.parse_args()
    broker_env = {name: os.environ.pop(name) for name in ('PACT_BROKER_URL', 'PACT_BROKER_USERNAME',
                                                         'PACT_BROKER_PASSWORD') if name in os.environ}
    read_env = {name: os.environ.pop(name) for name in ('TRANSACTION_COMPAT_BROKER_READ_URL',
                                                        'TRANSACTION_COMPAT_BROKER_READ_USERNAME',
                                                        'TRANSACTION_COMPAT_BROKER_READ_PASSWORD') if name in os.environ}
    try:
        control = validate_control(os.environ, args.stage)
        if args.stage == 'verify':
            principal = reviewed_read_environment(control)
            broker_env = reviewed_read_credentials(principal, read_env)
        pins = provider_pins(control)
        artifacts = locate_artifacts(args.run_id, control)
        with tempfile.TemporaryDirectory(prefix='transaction-compat-broker-') as name:
            temporary = Path(name)
            keyring = temporary / 'keyring'
            keyring.mkdir(mode=0o700)
            HANDOFF['reviewed_keyring'](control, str(keyring))
            verified = []
            for lane, item in artifacts.items():
                files = artifact_files(item)
                reports = temporary / lane
                reports.mkdir()
                verified.append((verify_handoff(control, lane, files, reports), files))
            qualified_pacts = {}
            if args.stage != 'preflight':
                broker = SELECTOR['reviewed_broker'](control, broker_env)
                qualified_pacts = broker_action(args.stage, verified, pins, args.run_id, broker_env, control, broker)
        print(json.dumps({'stage': args.stage, 'control': control, 'handoff_run': args.run_id,
                          'runtime_sources': {receipt['lane']: receipt['source'] for receipt, _ in verified},
                          'providers': pins, 'qualified': args.stage == 'verify', 'qualified_pacts': qualified_pacts,
                          'handoff_archives': {lane: item['digest'] for lane, item in artifacts.items()}}, sort_keys=True))
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, OSError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        detail = str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else 'qualification input unavailable or invalid'
        print(f'compatibility Broker stage rejected: {detail}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
