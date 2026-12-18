#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Replay reviewed worker Pacts offline and publish only attested native provider results."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile

TOOLS = Path(__file__).resolve().parent
PREFLIGHT = runpy.run_path(str(TOOLS / 'transaction-compat-publication-preflight.py'))
RESULT = runpy.run_path(str(TOOLS / 'transaction-compat-provider-result.py'))
BROKER, HANDOFF, SELECTOR = (PREFLIGHT[key] for key in ('BROKER', 'HANDOFF', 'SELECTOR'))
REPLAY = RESULT['REPLAY']
REPO, SERVICE, LANES = (PREFLIGHT[key] for key in ('REPO', 'SERVICE', 'LANES'))
require, json_object, git = (PREFLIGHT[key] for key in ('require', 'json_object', 'git'))
REPLAY_WORKFLOW = '.github/workflows/transaction-worker-compatibility-provider-replay.yml'
PUBLISH_WORKFLOW = '.github/workflows/transaction-worker-compatibility-provider-publish.yml'
WRITE_ENVIRONMENT = 'transaction-compat-provider-result-write'
WRITE_POLICY = '.github/transaction-worker-compatibility-provider-result-write.json'
SUBJECT_POLICY = '.github/transaction-worker-compatibility-provider-result-subjects.json'
WRAPPER = 'gradle/wrapper/gradle-wrapper.jar'
REPORT_LIMIT = 1024 * 1024
PROVIDERS = tuple(sorted(REPLAY['PROVIDER_TESTS']))
PAIRS = tuple((lane, provider) for lane in LANES for provider in PROVIDERS)


def handoff_evidence(control, run_id, directory):
    items = BROKER['locate_artifacts'](run_id, control)
    keys = directory / 'keys'
    keys.mkdir(mode=0o700)
    HANDOFF['reviewed_keyring'](control, str(keys))
    verified = {}
    files = {}
    for lane, item in items.items():
        reports = directory / lane
        reports.mkdir()
        files[lane] = BROKER['artifact_files'](item)
        verified[lane] = BROKER['verify_handoff'](control, lane, files[lane], reports)
    return verified, files, {lane: item['digest'] for lane, item in items.items()}


def public_receipt(control, handoff_run, archives, lane, provider, source, pins, files):
    snapshot, count = SELECTOR['canonical_contract'](files[f'{SERVICE}-{provider}.json'], provider)
    require(count == SELECTOR['PROVIDERS'][provider], 'replay snapshot has the wrong number of interactions')
    return snapshot, {
        'control': control, 'lane': lane, 'consumer': SERVICE, 'consumer_version': source['source'],
        'pact_companion': source['pact']['commit'], 'provider': provider, 'provider_version': pins[provider],
        'canonical_pact_sha256': hashlib.sha256(snapshot).hexdigest(), 'interaction_count': count,
        'handoff_run': handoff_run, 'handoff_archives': archives, 'broker_publication_performed': False,
    }


def replay(control, handoff_run, lane, provider, out, temporary):
    sources, files, archives = handoff_evidence(control, handoff_run, temporary)
    pins = BROKER['provider_pins'](control)
    provider_sha = pins[provider]
    require(git('show', f'{provider_sha}:{WRAPPER}') == git('show', f'{control}:{WRAPPER}'),
            'provider must use the wrapper validated by the trusted workflow')
    snapshot, receipt = public_receipt(control, handoff_run, archives, lane, provider, sources[lane], pins, files[lane])
    out.mkdir(mode=0o700)
    receipt['passed'] = REPLAY['native_replay'](provider, provider_sha, snapshot, out)
    (out / 'provider-replay.json').write_text(json.dumps(receipt, sort_keys=True) + '\n')


def attested_replays(control, handoff_run, replay_run, temporary):
    expected_jobs = {f'{lane} {provider} native replay' for lane, provider in PAIRS}
    expected_artifacts = {pair: f'transaction-compat-provider-replay-{pair[0]}-{pair[1]}' for pair in PAIRS}
    attempt, artifacts = PREFLIGHT['prior_artifacts'](replay_run, control, REPLAY_WORKFLOW,
                                                       expected_jobs, expected_artifacts)
    sources, files, archives = handoff_evidence(control, handoff_run, temporary)
    pins = BROKER['provider_pins'](control)
    replays = []
    subjects = {}
    for lane, provider in PAIRS:
        directory = temporary / f'{lane}-{provider}'
        directory.mkdir()
        item = artifacts[lane, provider]
        PREFLIGHT['unpack'](item, directory, {'provider-replay.json': REPORT_LIMIT, 'native-provider-junit.xml': REPORT_LIMIT})
        snapshot, receipt = public_receipt(control, handoff_run, archives, lane, provider, sources[lane], pins, files[lane])
        report = directory / 'native-provider-junit.xml'
        receipt['passed'] = REPLAY['verify_report'](report, provider, snapshot)
        delivered = json_object((directory / 'provider-replay.json').read_bytes())
        require(json.dumps(delivered, sort_keys=True) == json.dumps(receipt, sort_keys=True),
                'hosted replay does not match the reviewed provider, signed Pact or handoff run')
        replays.append((snapshot, receipt, report))
        subjects[f'{lane}-{provider}'] = item['digest']
    return attempt, replays, subjects, archives


def require_authorized_run(control, run_id, attempt, handoff_run, replay_run, authorization, fetch=BROKER['api']):
    require(run_id > 0 and attempt == 1, 'provider result authorization is only for the first attempt')
    run = json_object(fetch(f'actions/runs/{run_id}'))
    title = f'Transaction Pact provider results {handoff_run}/{replay_run}'
    require(run.get('id') == run_id and run.get('run_attempt') == attempt and run.get('event') == 'workflow_dispatch'
            and run.get('workflow_id') == authorization['workflow_id'] and run.get('run_number') == authorization['run_number']
            and run.get('head_branch') == 'main' and run.get('head_sha') == control and run.get('display_title') == title
            and run.get('path') in (PUBLISH_WORKFLOW, PUBLISH_WORKFLOW + '@refs/heads/main')
            and (run.get('head_repository') or {}).get('full_name') == REPO
            and (run.get('repository') or {}).get('full_name') == REPO,
            'this hosted run is not the reviewed one-shot authorization')


def writer_credentials(control, scoped):
    username_sha = BROKER['reviewed_environment'](control, WRITE_ENVIRONMENT, WRITE_POLICY)
    prefix = 'TRANSACTION_COMPAT_PROVIDER_RESULT_WRITER_'
    username, password = scoped.get(prefix + 'USERNAME'), scoped.get(prefix + 'PASSWORD')
    require(username and password and hashlib.sha256(username.encode()).hexdigest() == username_sha,
            'reviewed provider result writer unavailable')
    return {'PACT_BROKER_URL': scoped.get(prefix + 'URL'),
            'PACT_BROKER_USERNAME': username, 'PACT_BROKER_PASSWORD': password}


def native_subject_keys(subjects):
    keys = set()
    for key, value in subjects.items():
        pair = (SERVICE, key.split('-', 1)[1], value['provider_version'])
        keys.add((*pair, 'canonical', value['canonical_pact_sha256']))
        if 'pact_version' in value:
            require(PREFLIGHT['PACT_VERSION'].fullmatch(value['pact_version']), 'invalid immutable Broker Pact version')
            keys.add((*pair, 'immutable', value['pact_version']))
        else:
            keys.add((*pair, 'legacy', 'unresolved'))
    return keys


def authorized_subjects(control, replays):
    pin = json_object(git('show', f'{control}:{SUBJECT_POLICY}'))
    versions = {key: value['pact_version'] for key, value in pin['subjects'].items()}
    require(all(PREFLIGHT['PACT_VERSION'].fullmatch(version) for version in versions.values()),
            'approved subjects require immutable Broker Pact versions')
    subjects = {
        f'{receipt["lane"]}-{receipt["provider"]}': {
            'consumer_version': receipt['consumer_version'], 'provider_version': receipt['provider_version'],
            'canonical_pact_sha256': receipt['canonical_pact_sha256'],
            'pact_version': versions[f'{receipt["lane"]}-{receipt["provider"]}'],
        } for _, receipt, _ in replays
    }
    require(len(subjects) == len(PAIRS), 'expected four distinct approved provider results')
    digest = hashlib.sha256(json.dumps(subjects, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    authorization = pin.get('authorization') or {}
    require(pin == {'mode': 'exclusive-writer', 'subjects': subjects, 'subject_sha256': digest,
                    'authorization': authorization}
            and BROKER['positive_number'](authorization.get('workflow_id'))
            and BROKER['positive_number'](authorization.get('run_number')),
            'approved writer exclusion and one-shot authorization must bind the exact subject digest')
    require(git('rev-parse', '--is-shallow-repository').strip() == b'false',
            'complete protected-main history is required for subject authorization')
    history = git('log', '--full-history', '--first-parent', '--format=%H', control, '--', SUBJECT_POLICY).decode().split()
    require(bool(history) and git('show', f'{history[0]}:{SUBJECT_POLICY}') == git('show', f'{control}:{SUBJECT_POLICY}'),
            'reviewed subject authorization history is unavailable')
    subject_keys = native_subject_keys(subjects)
    earlier = []
    overlapping = False
    for commit in history[1:]:
        if not git('ls-tree', commit, '--', SUBJECT_POLICY):
            continue
        old = json_object(git('show', f'{commit}:{SUBJECT_POLICY}'))
        previous = old['subjects']
        previous_keys = native_subject_keys(previous)
        overlapping |= bool(subject_keys & previous_keys)
        # A legacy grant without an immutable version cannot prove that a new
        # canonical representation is distinct at the Broker.
        unresolved = {entry[:3] for entry in previous_keys if entry[3] == 'legacy'}
        overlapping |= any(entry[:3] in unresolved for entry in subject_keys)
        if old.get('subject_sha256') == digest or previous == subjects:
            earlier.append(old.get('authorization') or {})
    mode = authorization.get('mode')
    common = {'mode', 'workflow_id', 'run_number'}
    if mode == 'initial':
        require(set(authorization) == common and not overlapping,
                'exact subjects were previously authorized; a second initial write is forbidden')
    else:
        require(mode == 'readback-recovery'
                and set(authorization) == common | {'original_replay_run', 'original_replay_attempt'}
                and BROKER['positive_number'](authorization.get('original_replay_run'))
                and BROKER['positive_number'](authorization.get('original_replay_attempt'))
                and any(old.get('mode') == 'initial' for old in earlier)
                and all((old.get('workflow_id'), old.get('run_number'))
                        != (authorization['workflow_id'], authorization['run_number']) for old in earlier),
                'recovery requires a new reviewed run and original replay provenance; it can only read')
    return digest, authorization, versions


def receipt_base(origin, plan):
    immutable, _, _ = plan['publication_path'].rpartition('/metadata/')
    require(bool(immutable), 'publication path has no immutable Pact version')
    return origin + immutable


def readback(origin, plan, snapshot, location, env, request):
    immutable = receipt_base(origin, plan)
    require(re.fullmatch(re.escape(immutable) + r'/verification-results/[1-9][0-9]*', location),
            'Broker receipt is outside the exact immutable Pact')
    number = location.rsplit('/', 1)[1]
    result = json_object(request(f'{origin}{plan["publication_path"]}/{number}', env))
    links = result.get('_links') or {}
    bound_pact = origin + plan['publication_path'].removesuffix('/verification-results')
    require(result.get('success') is True and result.get('providerName') == plan['provider']
            and result.get('providerApplicationVersion') == plan['provider_version']
            and result.get('buildUrl') == plan['body']['buildUrl']
            and (links.get('self') or {}).get('href') == location
            and (links.get('pb:pact-version') or {}).get('href') == bound_pact,
            'Broker receipt names another provider, replay, result or consumer Pact')
    canonical, _ = SELECTOR['canonical_contract'](request(bound_pact, env), plan['provider'])
    require(canonical == snapshot, 'Broker result readback refers to different Pact content')
    return number


def matrix_result(origin, plan, env, request):
    provider, runtime = plan['provider'], plan['consumer_version']
    pair = {provider: plan['provider_version']}
    response = request(BROKER['matrix_url'](origin, runtime, pair), env)
    matrix = json_object(response)
    rows, summary = matrix['matrix'], matrix['summary']
    require(isinstance(rows, list) and len(rows) == 1, 'Broker matrix has no unambiguous exact pair')
    row = rows[0]
    consumer, selected = row['consumer'], row['provider']
    require(not row.get('ignored') and consumer['name'] == SERVICE and consumer['version']['number'] == runtime
            and selected['name'] == provider and 'verificationResult' in row,
            'Broker matrix selected another consumer or provider')
    if row['verificationResult'] is None:
        version = selected.get('version') or {}
        require(version.get('number') in (None, plan['provider_version']) and summary.get('deployable') is False
                and all(type(summary.get(key)) is int for key in ('failed', 'ignored', 'unknown'))
                and (summary['failed'], summary['ignored'], summary['unknown']) == (0, 0, 1),
                'Broker matrix cannot establish that the exact result is missing')
        return None
    version = BROKER['verify_matrix'](response, runtime, pair, origin)[provider]
    relation = row['verificationResult']['_links']['self']['href']
    match = re.fullmatch(re.escape(origin + plan['publication_path']) + r'/([1-9][0-9]*)', relation)
    require(version == plan['pact_version'] and match is not None, 'Broker matrix refers to another immutable result')
    return receipt_base(origin, plan) + '/verification-results/' + match[1]


def publish_four(origin, env, replay_run, attempt, replays, versions, request=BROKER['broker_request'], *, readback_only=False):
    require({(entry['lane'], entry['provider']) for _, entry, _ in replays} == set(PAIRS)
            and len(replays) == len(PAIRS), 'expected exactly four attested compatibility results')
    ready = []
    for snapshot, receipt, report in replays:
        provider, runtime = receipt['provider'], receipt['consumer_version']
        envelope = request(SELECTOR['exact_url'](origin, provider, runtime), env)
        version, relation = RESULT['publication_link'](origin, provider, runtime, envelope)
        require(versions[f'{receipt["lane"]}-{provider}'] == version,
                'Broker immutable Pact version differs from the reviewed subject')
        immutable = relation.split('/metadata/', 1)[0]
        plan = RESULT['make_plan'](origin, envelope, request(origin + immutable, env),
                                   snapshot, receipt, report, replay_run)
        require(plan['pact_version'] == version, 'immutable Pact version changed during preflight')
        plan['body']['buildUrl'] += f'/attempts/{attempt}'
        prior = matrix_result(origin, plan, env, request)
        if prior is not None:
            readback(origin, plan, snapshot, prior, env, request)
        require(not readback_only or prior is not None,
                'reviewed recovery is read-only and an exact original result is unresolved')
        ready.append((receipt['lane'], snapshot, plan, prior))
    published = {}
    completed = []
    completed_subjects = {}
    for lane, snapshot, plan, prior in ready:
        current = matrix_result(origin, plan, env, request)
        require(prior is None or prior == current, 'exact existing result changed after preflight')
        subject = (plan['provider'], plan['provider_version'], plan['pact_version'])
        if subject in completed_subjects:
            require(current == completed_subjects[subject],
                    'shared Pact result is not yet visible for this consumer; a second POST is forbidden')
        location = current
        if current is None:
            require(not readback_only, 'reviewed recovery cannot write a provider result')
            # An ambiguous POST consumes the reviewed run. Recovery can only read it back.
            location, _ = request(origin + plan['publication_path'], env,
                                  body=json.dumps(plan['body']).encode(), creation_receipt=True)
        number = readback(origin, plan, snapshot, location, env, request)
        completed.append((plan, location))
        completed_subjects[subject] = location
        published[f'{lane}-{plan["provider"]}'] = {
            'consumer_version': plan['consumer_version'], 'provider_version': plan['provider_version'],
            'pact_version': plan['pact_version'], 'canonical_pact_sha256': plan['canonical_pact_sha256'],
            'verification_number': number, 'reused': current is not None,
        }
    for plan, location in completed:
        require(matrix_result(origin, plan, env, request) == location,
                'exact positive matrix does not identify the read-back verification')
    return published


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='stage', required=True)
    replay_args = commands.add_parser('replay')
    replay_args.add_argument('handoff_run', type=int)
    replay_args.add_argument('lane', choices=LANES)
    replay_args.add_argument('provider', choices=PROVIDERS)
    publish_args = commands.add_parser('publish')
    publish_args.add_argument('handoff_run', type=int)
    publish_args.add_argument('replay_run', type=int)
    args = parser.parse_args()
    scoped = {key: os.environ.pop(key) for key in tuple(os.environ)
              if key.startswith('TRANSACTION_COMPAT_PROVIDER_RESULT_WRITER_')}
    workflow = REPLAY_WORKFLOW if args.stage == 'replay' else PUBLISH_WORKFLOW
    try:
        require(args.handoff_run > 0, 'invalid handoff run ID')
        control = BROKER['validate_workflow'](os.environ, workflow)
        with tempfile.TemporaryDirectory(prefix='transaction-compat-provider-pipeline-') as name:
            temporary = Path(name)
            if args.stage == 'replay':
                replay(control, args.handoff_run, args.lane, args.provider,
                       Path(os.environ['RUNNER_TEMP']) / 'transaction-compat-provider-replay', temporary)
                return 0
            require(args.replay_run > 0 and args.replay_run != args.handoff_run, 'invalid replay run ID')
            attempt, replays, artifacts, handoffs = attested_replays(control, args.handoff_run, args.replay_run, temporary)
            subjects_digest, authorization, versions = authorized_subjects(control, replays)
            require_authorized_run(control, int(os.environ['GITHUB_RUN_ID']), int(os.environ['GITHUB_RUN_ATTEMPT']),
                                   args.handoff_run, args.replay_run, authorization)
            env = writer_credentials(control, scoped)
            origin = SELECTOR['reviewed_broker'](control, env)
            recovering = authorization['mode'] == 'readback-recovery'
            build_run = authorization['original_replay_run'] if recovering else args.replay_run
            build_attempt = authorization['original_replay_attempt'] if recovering else attempt
            results = publish_four(origin, env, build_run, build_attempt, replays, versions, readback_only=recovering)
            print(json.dumps({'control': control, 'handoff_run': args.handoff_run, 'handoff_archives': handoffs,
                              'replay_run': args.replay_run, 'replay_attempt': attempt, 'replay_archives': artifacts,
                              'subject_sha256': subjects_digest, 'authorized_run_number': authorization['run_number'],
                              'authorization_mode': authorization['mode'], 'results': results,
                              'broker_publication_performed': any(not result['reused'] for result in results.values()),
                              'deployment_performed': False}, sort_keys=True))
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, OSError, subprocess.SubprocessError,
            zipfile.BadZipFile, ET.ParseError) as error:
        detail = str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else 'input or authenticated evidence unavailable'
        print(f'compatibility provider pipeline blocked: {detail}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
