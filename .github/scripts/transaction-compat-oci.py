#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build a local OCI archive from a protected-main, revalidated worker handoff."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

TOOLS = Path(__file__).resolve().parent
BROKER = runpy.run_path(str(TOOLS / 'transaction-compat-broker-qualification.py'))
HANDOFF = BROKER['HANDOFF']
REPO, SERVICE = BROKER['REPO'], BROKER['SERVICE']
LANES = BROKER['LANES']
ENTRY_POINT = '.github/workflows/transaction-worker-compatibility-image.yml'
CHECKOUT = Path('transaction-compat-image-source')
RECIPE = Path('.github/workflows/Dockerfile.deploy')
MANIFEST = 'application/vnd.oci.image.manifest.v1+json'
CONFIG = 'application/vnd.oci.image.config.v1+json'
LAYER = 'application/vnd.oci.image.layer.v1.tar+gzip'
LABEL = 'io.openbank.compatibility.'
METADATA_LIMIT = 1024 * 1024
BUILD_TASKS = {
    # The reviewed SDK 1.25.1 source predates the packaged-library receipt task.
    'legacy': ('quarkusBuild', 'cyclonedxBom'),
    'candidate': ('verifyPackagedLibrarySbom',),
}
require, git, exact_sha, json_object = (BROKER[k] for k in ('require', 'git', 'exact_sha', 'json_object'))


def control_identity(env):
    control = env.get('GITHUB_SHA')
    require(env.get('GITHUB_EVENT_NAME') == 'workflow_dispatch'
            and env.get('GITHUB_REF') == 'refs/heads/main'
            and env.get('GITHUB_REPOSITORY') == REPO
            and env.get('GITHUB_SERVER_URL') == 'https://github.com'
            and env.get('GITHUB_WORKFLOW_REF') == f'{REPO}/{ENTRY_POINT}@refs/heads/main'
            and exact_sha(control) and env.get('GITHUB_WORKFLOW_SHA') == control
            and git('rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == control,
            'requires the fixed protected-main OCI producer')
    return control


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def read_plan(control, lane, run_id, verified, items, env):
    require(set(verified) == set(items) == set(LANES) and lane in LANES,
            'both fixed worker handoff lanes are required')
    source = verified[lane]
    require(source['control'] == control and source['lane'] == lane
            and source['publication_ready'] is False
            and source['deployment_performed'] is False,
            'handoff receipt has incompatible source or publication identity')
    return {
        'lane': lane, 'source': source, 'control': control, 'workflow': ENTRY_POINT,
        'image_run': int(env['GITHUB_RUN_ID']), 'image_run_attempt': int(env['GITHUB_RUN_ATTEMPT']),
        'handoff_run': run_id, 'handoff_archives': {key: items[key]['digest'] for key in LANES},
        'dockerfile_sha256': sha256(git('show', f'{control}:{RECIPE}')),
        'inventory': 'packaged-library-verified' if lane == 'candidate' else 'legacy-resolution-only',
        'broker_qualified': False, 'published': False, 'deployment_performed': False,
    }


def prepare(control, lane, run_id, out):
    items = BROKER['locate_artifacts'](run_id, control)
    with tempfile.TemporaryDirectory(prefix='transaction-compat-oci-keys-') as name:
        temporary = Path(name)
        keys = temporary / 'keys'
        keys.mkdir(mode=0o700)
        HANDOFF['reviewed_keyring'](control, str(keys))
        verified = {}
        for member, item in items.items():
            reports = temporary / member
            reports.mkdir()
            files = BROKER['artifact_files'](item)
            verified[member] = BROKER['verify_handoff'](control, member, files, reports)
    plan = read_plan(control, lane, run_id, verified, items, os.environ)
    git('worktree', 'add', '--detach', str(CHECKOUT), plan['source']['source'])
    out.mkdir(mode=0o700)
    (out / 'plan.json').write_text(json.dumps(plan, sort_keys=True) + '\n')


def labels(plan, plan_bytes):
    return {
        'org.opencontainers.image.revision': plan['source']['source'],
        LABEL + 'lane': plan['lane'],
        LABEL + 'control': plan['control'],
        LABEL + 'inventory': plan['inventory'],
        LABEL + 'plan.sha256': sha256(plan_bytes),
    }


def verify_archive(path, expected_labels):
    # Read the OCI layout as data. Never extract paths or load an unverified image into Docker.
    with tarfile.open(path, 'r:') as archive:
        members = {}
        for member in archive:
            require(len(members) < 512 and member.name not in members,
                    'OCI archive has too many members or duplicate paths')
            require((member.isdir() and member.name in ('.', 'blobs', 'blobs/sha256'))
                    or (member.isfile() and (member.name in ('oci-layout', 'index.json')
                        or re.fullmatch(r'blobs/sha256/[a-f0-9]{64}', member.name))),
                    'OCI archive contains an unexpected path or file type')
            members[member.name] = member

        def metadata(name):
            require(members[name].isfile() and members[name].size <= METADATA_LIMIT,
                    'invalid OCI metadata file')
            with archive.extractfile(members[name]) as stream:
                return json_object(stream.read())

        def descriptor_path(descriptor, media_type):
            digest, size = descriptor['digest'], descriptor['size']
            require(descriptor['mediaType'] == media_type
                    and re.fullmatch(r'sha256:[a-f0-9]{64}', digest)
                    and type(size) is int and size > 0, 'invalid OCI descriptor')
            name = f'blobs/sha256/{digest[7:]}'
            require(members[name].size == size, 'OCI descriptor size does not match')
            with archive.extractfile(members[name]) as stream:
                require(hashlib.file_digest(stream, 'sha256').hexdigest() == digest[7:],
                        'OCI descriptor digest does not match')
            return name

        require(metadata('oci-layout') == {'imageLayoutVersion': '1.0.0'}, 'unexpected OCI layout version')
        index = metadata('index.json')
        require(index.get('schemaVersion') == 2 and len(index['manifests']) == 1,
                'expected one OCI image descriptor')
        descriptor = index['manifests'][0]
        manifest_path = descriptor_path(descriptor, MANIFEST)
        manifest = metadata(manifest_path)
        require(manifest.get('schemaVersion') == 2 and manifest.get('mediaType') == MANIFEST
                and manifest['layers'], 'expected one OCI image manifest with layers')
        config_path = descriptor_path(manifest['config'], CONFIG)
        config = metadata(config_path)
        require(config.get('architecture') == 'arm64' and config.get('os') == 'linux',
                'OCI config is not linux/arm64')
        actual = config['config']['Labels']
        require(all(actual.get(key) == value for key, value in expected_labels.items()),
                'OCI source, lane or handoff labels do not match')
        layers = {descriptor_path(layer, LAYER) for layer in manifest['layers']}
        require({name for name, member in members.items() if member.isfile()}
                == {'index.json', 'oci-layout', manifest_path, config_path, *layers},
                'OCI archive contains unreferenced blobs')
        return descriptor['digest']


def run(*args, cwd=None, env=None):
    subprocess.run(args, cwd=cwd, env=env, check=True)


def build(control, lane, out):
    plan_bytes = (out / 'plan.json').read_bytes()
    plan = json_object(plan_bytes)
    source = plan['source']['source']
    require(plan['control'] == control and plan['workflow'] == ENTRY_POINT and plan['lane'] == lane
            and plan['source']['lane'] == lane and exact_sha(source)
            and plan['source']['pact']['runtime_parent'] == source,
            'OCI build plan does not bind this workflow and runtime lane')
    checkout = CHECKOUT.resolve()
    require(git('-C', str(checkout), 'rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == source
            and not git('-C', str(checkout), 'status', '--porcelain', '--untracked-files=normal'),
            'OCI image source checkout is not the clean approved runtime')
    native = checkout / SERVICE
    report = native / 'build/reports'
    recipe = git('show', f'{control}:{RECIPE}')
    require(sha256(recipe) == plan['dockerfile_sha256'], 'trusted docker recipe changed')
    with tempfile.TemporaryDirectory(prefix='transaction-compat-oci-build-') as name:
        temporary = Path(name)
        gradle_env = {key: os.environ[key] for key in ('PATH', 'JAVA_HOME', 'LANG', 'LC_ALL', 'TMPDIR')
                      if key in os.environ}
        (temporary / 'home').mkdir()
        gradle_env.update(HOME=str(temporary / 'home'), GRADLE_USER_HOME=str(temporary / 'gradle'))
        tasks = [f':{SERVICE}:{task}' for task in BUILD_TASKS[lane]]
        run('./gradlew', *tasks, '-Dquarkus.package.jar.type=fast-jar',
            '--no-daemon', '--no-build-cache', '--max-workers=2', cwd=checkout, env=gradle_env)
        run('git', '-C', str(checkout), 'diff', '--quiet', 'HEAD', '--')
        quarkus = native / 'build/quarkus-app'
        require(git('-C', str(checkout), 'rev-parse', '--verify', 'HEAD^{commit}').decode().strip() == source
                and (quarkus / 'quarkus-run.jar').is_file(), 'approved fast-jar source or output is unavailable')
        inventory = report / 'bom.json'
        if lane == 'candidate':
            run(sys.executable, str(TOOLS / 'verify-packaged-library-sbom.py'),
                '--sbom', str(inventory), '--receipt', str(report / 'library-artifacts/verification.json'),
                '--quarkus-app', str(quarkus))
        else:
            report_data = json_object(inventory.read_bytes())
            require(report_data.get('bomFormat') == 'CycloneDX' and report_data.get('components'),
                    'legacy resolved CycloneDX inventory is missing or empty')
            shutil.copyfile(inventory, out / 'legacy-resolution-inventory.json')
        golden_oci = temporary / 'golden-oci'
        run('bash', str(TOOLS / 'build-golden-runtime.sh'),
            '--platform', 'linux/arm64', '--oci-dir', str(golden_oci))
        run(sys.executable, str(TOOLS / 'verify-image-native-libs.py'), str(quarkus / 'lib'), '--arch', 'arm64')
        port = subprocess.check_output([sys.executable, str(TOOLS / 'service-port.py'), str(native)], text=True).strip()
        require(port.isdecimal() and 0 < int(port) <= 65535, 'invalid worker HTTP port')
        context = temporary / 'context'
        shutil.copytree(quarkus, context / 'quarkus-app')
        run('chmod', '-R', 'a+r', str(context / 'quarkus-app'))
        suffix = f'\nEXPOSE {port}\n'
        if lane == 'candidate':
            (context / 'sbom').mkdir()
            shutil.copyfile(inventory, context / 'sbom/bom.json')
            suffix += 'COPY sbom/bom.json /app/sbom/bom.json\nENV OPENBANK_SBOM_PATH=/app/sbom/bom.json\n'
        (context / 'Dockerfile').write_bytes(recipe + suffix.encode())
        archive = out / 'worker.oci.tar'
        embedded = labels(plan, plan_bytes)
        options = [f'--label={key}={value}' for key, value in embedded.items()]
        run('docker', 'buildx', 'build', '--platform=linux/arm64', '--provenance=false', '--sbom=false',
            '--build-context', f'openbank-golden-runtime:local=oci-layout://{golden_oci}/runtime',
            '--output', f'type=oci,dest={archive},compression=gzip', *options, str(context))
    manifest = verify_archive(archive, embedded)
    with archive.open('rb') as stream:
        archive_sha = hashlib.file_digest(stream, 'sha256').hexdigest()
    identity = plan | {'manifest_digest': manifest, 'archive_sha256': archive_sha,
                       'plan_sha256': sha256(plan_bytes), 'platform': 'linux/arm64'}
    (out / 'identity.json').write_text(json.dumps(identity, sort_keys=True) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('stage', choices=('prepare', 'build'))
    parser.add_argument('lane', choices=LANES)
    parser.add_argument('handoff_run', type=int)
    args = parser.parse_args()
    try:
        require(args.handoff_run > 0, 'invalid handoff run ID')
        control = control_identity(os.environ)
        out = Path(os.environ['RUNNER_TEMP']) / 'transaction-compat-oci'
        if args.stage == 'prepare':
            prepare(control, args.lane, args.handoff_run, out)
        else:
            require(json_object((out / 'plan.json').read_bytes())['handoff_run'] == args.handoff_run,
                    'OCI plan handoff run differs from workflow input')
            build(control, args.lane, out)
        return 0
    except (ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError,
            tarfile.TarError, zipfile.BadZipFile) as error:
        detail = str(error) if isinstance(error, ValueError) and not isinstance(error, json.JSONDecodeError) else 'input or execution unavailable'
        print(f'compatibility OCI producer blocked: {detail}', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
