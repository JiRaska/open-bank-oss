#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Revalidate exact OCI and Pact qualification evidence without publication credentials."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import zipfile

OCI = runpy.run_path(str(Path(__file__).with_name('transaction-compat-oci.py')))
BROKER, HANDOFF = OCI['BROKER'], OCI['HANDOFF']
SELECTOR = BROKER['SELECTOR']
REPO, LANES, SERVICE = (OCI[key] for key in ('REPO', 'LANES', 'SERVICE'))
require, exact_sha, git, json_object = (OCI[key] for key in ('require', 'exact_sha', 'git', 'json_object'))
ENTRY_POINT = '.github/workflows/transaction-worker-compatibility-publication-preflight.yml'
ZIP_LIMIT = 2 * 1024**3
METADATA_LIMIT = OCI['METADATA_LIMIT']
ZIP_DIGEST = re.compile(r'sha256:[a-f0-9]{64}')
PACT_VERSION = re.compile(r'(?:[a-f0-9]{40}|[a-f0-9]{64})')


def control_identity(env):
    control = env.get('GITHUB_SHA')
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and env.get('GITHUB_REF') == 'refs/heads/main'
            and env.get('GITHUB_REPOSITORY') == REPO and env.get('GITHUB_SERVER_URL') == 'https://github.com'
            and env.get('GITHUB_WORKFLOW_REF') == f'{REPO}/{ENTRY_POINT}@refs/heads/main'
            and exact_sha(control) and env.get('GITHUB_WORKFLOW_SHA') == control
            and git('rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == control,
            'requires the fixed publication preflight on protected main')
    return control


def prior_artifacts(run_id, control, workflow, job_names, artifact_names, *, fetch=BROKER['api']):
    require(BROKER['positive_number'](run_id), 'invalid prior run ID')
    base = f'actions/runs/{run_id}'
    run = json_object(fetch(base))
    require(run.get('id') == run_id and run.get('event') == 'workflow_dispatch'
            and run.get('head_branch') == 'main' and run.get('head_sha') == control
            and run.get('path') in (workflow, workflow + '@refs/heads/main')
            and (run.get('head_repository') or {}).get('full_name') == REPO
            and (run.get('repository') or {}).get('full_name') == REPO
            and run.get('status') == 'completed' and run.get('conclusion') == 'success',
            'prior run is not successful for the exact protected-main workflow')
    attempt = run.get('run_attempt')
    require(BROKER['positive_number'](attempt), 'invalid prior run attempt')
    jobs = json_object(fetch(f'{base}/attempts/{attempt}/jobs?per_page=100'))
    require(jobs['total_count'] == len(jobs['jobs']) == len(job_names)
            and {job['name'] for job in jobs['jobs']} == job_names
            and all(job.get('run_attempt') == attempt and job.get('head_sha') == control
                    and job.get('status') == 'completed' and job.get('conclusion') == 'success' for job in jobs['jobs']),
            'exact jobs must succeed on the same prior run attempt')
    listing = json_object(fetch(f'{base}/artifacts?per_page=100'))
    require(listing['total_count'] == len(listing['artifacts']), 'incomplete prior artifact listing')
    selected = {}
    for key, name in artifact_names.items():
        matches = [item for item in listing['artifacts'] if item['name'] == f'{name}-{attempt}']
        require(len(matches) == 1, 'missing or duplicate exact prior artifact')
        item = matches[0]
        require(BROKER['positive_number'](item.get('id')) and item.get('expired') is False
                and BROKER['positive_number'](item.get('size_in_bytes')) and item['size_in_bytes'] <= ZIP_LIMIT
                and ZIP_DIGEST.fullmatch(item.get('digest') or ''), 'invalid prior artifact metadata')
        selected[key] = item
    require(len({item['id'] for item in selected.values()}) == len(selected), 'prior artifact IDs overlap')
    return attempt, selected


def material_digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def download(item, archive):
    path = f'repos/{REPO}/actions/artifacts/{item["id"]}/zip'
    with archive.open('xb') as stream:
        subprocess.run(['gh', 'api', '--hostname', 'github.com', path], stdout=stream, timeout=180, check=True)


def unpack(item, directory, names, *, fetch=download):
    archive = directory / 'download.zip'
    fetch(item, archive)
    require(archive.stat().st_size == item['size_in_bytes']
            and f'sha256:{material_digest(archive)}' == item['digest'],
            'prior artifact does not match GitHub size and digest')
    with zipfile.ZipFile(archive) as zipped:
        members = zipped.infolist()
        require(len(members) == len(names) and {member.filename for member in members} == set(names),
                'prior artifact has an unexpected file set')
        for member in members:
            require(stat.S_IFMT(member.external_attr >> 16) in (0, stat.S_IFREG)
                    and 0 < member.file_size <= names[member.filename], 'prior artifact member is oversized or nonregular')
            with zipped.open(member) as source, (directory / member.filename).open('xb') as target:
                shutil.copyfileobj(source, target, 1024**2)
    archive.unlink()


def verify_broker(receipt, control, handoff_run, sources, pins, handoff_digests, signed_pacts):
    require(set(receipt) == {'stage', 'control', 'handoff_run', 'runtime_sources', 'providers', 'qualified',
                             'qualified_pacts', 'handoff_archives'}
            and receipt['stage'] == 'verify' and receipt['qualified'] is True
            and receipt['control'] == control and receipt['handoff_run'] == handoff_run
            and receipt['runtime_sources'] == sources and receipt['providers'] == pins
            and receipt['handoff_archives'] == handoff_digests,
            'Broker evidence is not an exact positive qualification for both workers')
    rows = receipt['qualified_pacts']
    require(set(rows) == set(LANES), 'Broker qualification must cover both worker lanes')
    for lane, pairs in rows.items():
        require(set(pairs) == pins.keys(), 'Broker qualification must cover both exact providers')
        for provider, row in pairs.items():
            canonical, count = SELECTOR['canonical_contract'](signed_pacts[lane][f'{SERVICE}-{provider}.json'], provider)
            require(count == HANDOFF['PACT_FILES'][provider][1]
                    and set(row) == {'pact_version', 'canonical_sha256'}
                    and PACT_VERSION.fullmatch(row['pact_version'])
                    and row['canonical_sha256'] == OCI['sha256'](canonical),
                    'Broker qualification differs from the signed canonical Pact')
    return rows


def verify_oci(directory, expected):
    plan_bytes = (directory / 'plan.json').read_bytes()
    plan = json_object(plan_bytes)
    require(json.dumps(plan, sort_keys=True) == json.dumps(expected, sort_keys=True),
            'OCI plan differs from the protected runtime, handoff or producer run')
    archive = directory / 'worker.oci.tar'
    identity = expected | {
        'manifest_digest': OCI['verify_archive'](archive, OCI['labels'](expected, plan_bytes)),
        'archive_sha256': material_digest(archive), 'plan_sha256': OCI['sha256'](plan_bytes), 'platform': 'linux/arm64',
    }
    require(json.dumps(json_object((directory / 'identity.json').read_bytes()), sort_keys=True)
            == json.dumps(identity, sort_keys=True), 'OCI identity does not match the reverified archive')
    return {key: identity[key] for key in ('manifest_digest', 'archive_sha256', 'plan_sha256', 'platform')}


def preflight(control, oci_run, broker_run, temporary):
    oci_attempt, images = prior_artifacts(
        oci_run, control, OCI['ENTRY_POINT'], {f'{lane} worker OCI evidence' for lane in LANES},
        {lane: f'transaction-compat-oci-{lane}' for lane in LANES},
    )
    broker_attempt, qualification = prior_artifacts(
        broker_run, control, BROKER['VERIFY_WORKFLOW_PATH'], {'qualify'}, {'broker': 'transaction-compat-broker-verify'},
    )
    broker_dir = temporary / 'broker'
    broker_dir.mkdir()
    broker_name = 'transaction-compat-broker-evidence.json'
    unpack(qualification['broker'], broker_dir, {broker_name: METADATA_LIMIT})
    receipt = json_object((broker_dir / broker_name).read_bytes())
    handoff_run = receipt['handoff_run']
    require(BROKER['positive_number'](handoff_run) and len({handoff_run, oci_run, broker_run}) == 3,
            'expected distinct successful producer runs')
    handoffs = BROKER['locate_artifacts'](handoff_run, control)
    keys = temporary / 'keys'
    keys.mkdir(mode=0o700)
    HANDOFF['reviewed_keyring'](control, str(keys))
    signed_pacts, verified = {}, {}
    for lane, item in handoffs.items():
        reports = temporary / f'handoff-{lane}'
        reports.mkdir()
        signed_pacts[lane] = BROKER['artifact_files'](item)
        verified[lane] = BROKER['verify_handoff'](control, lane, signed_pacts[lane], reports)
    sources = {lane: value['source'] for lane, value in verified.items()}
    digests = {lane: item['digest'] for lane, item in handoffs.items()}
    pins = BROKER['provider_pins'](control)
    rows = verify_broker(receipt, control, handoff_run, sources, pins, digests, signed_pacts)
    candidates = {}
    for lane, item in images.items():
        directory = temporary / f'image-{lane}'
        directory.mkdir()
        expected = OCI['read_plan'](control, lane, handoff_run, verified, handoffs,
                                    {'GITHUB_RUN_ID': oci_run, 'GITHUB_RUN_ATTEMPT': oci_attempt})
        files = {'plan.json': METADATA_LIMIT, 'identity.json': METADATA_LIMIT, 'worker.oci.tar': ZIP_LIMIT}
        if lane == 'legacy':
            files['legacy-resolution-inventory.json'] = 8 * METADATA_LIMIT
        unpack(item, directory, files)
        candidates[lane] = verify_oci(directory, expected) | {
            'github_artifact_zip_digest': item['digest'], 'github_artifact_id': item['id'],
            'runtime': sources[lane], 'pact_companion': verified[lane]['pact']['commit'],
            'inventory': expected['inventory'], 'provider_pacts': rows[lane],
        }
    require(len({candidate['manifest_digest'] for candidate in candidates.values()}) == len(LANES),
            'worker manifests must be distinct across runtime lanes')
    return {
        'control': control, 'handoff_run': handoff_run, 'handoff_archives': digests,
        'oci_run': oci_run, 'oci_attempt': oci_attempt, 'broker_run': broker_run, 'broker_attempt': broker_attempt,
        'broker_artifact_zip_digest': qualification['broker']['digest'], 'providers': pins, 'images': candidates,
        'publication_ready': False, 'published': False, 'deployment_performed': False,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('oci_run', type=int)
    parser.add_argument('broker_run', type=int)
    args = parser.parse_args()
    try:
        control = control_identity(os.environ)
        with tempfile.TemporaryDirectory(prefix='transaction-compat-publication-') as name:
            result = preflight(control, args.oci_run, args.broker_run, Path(name))
        print(json.dumps(result, sort_keys=True))
        return 0
    except (ValueError, KeyError, TypeError, AttributeError, OSError, subprocess.SubprocessError,
            tarfile.TarError, zipfile.BadZipFile) as error:
        detail = str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else 'input or authenticated evidence unavailable'
        print(f'compatibility publication preflight blocked: {detail}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
