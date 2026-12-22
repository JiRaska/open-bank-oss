#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Non-publishing context OCI rebuild with a conservative application-input equivalence proof."""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

TOOLS = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location('handoff', TOOLS / 'service-build-artifact.py')
HANDOFF = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(HANDOFF)
SERVICE = HANDOFF.SERVICE
RUNTIME_RECIPE = '.github/workflows/Dockerfile.deploy'
# Docs and GitOps manifests are not Gradle inputs. Everything else counts by default, including
# all service and shared-module source, Gradle config, augmentation recipe, and unknown paths.
# The handoff verifier/test and this PoC are packaging/evidence tools, outside compilation.
NON_BUILD_FILES = {RUNTIME_RECIPE, '.github/scripts/service-build-artifact.py',
                   '.github/scripts/test-service-build-artifact.py',
                   '.github/scripts/context-runtime-repackage-poc.py',
                   '.github/workflows/context-runtime-repackage-poc.yml'}
NON_BUILD_PREFIXES = ('docs/', 'openbank-infra/gitops/')
SHA = re.compile(r'[0-9a-f]{40}\Z')
DIGEST = re.compile(r'sha256:[0-9a-f]{64}\Z')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def git(root, *args):
    return subprocess.check_output(['git', '-C', str(root), *args])


def ancestor(root, older, newer):
    return subprocess.run(['git', '-C', str(root), 'merge-base', '--is-ancestor', older, newer],
                          capture_output=True).returncode == 0


def application_input_hash(root, sha):
    require(isinstance(sha, str) and SHA.fullmatch(sha), 'invalid source commit')
    # The NUL-delimited tree listing binds each Git mode, object ID and path without ambiguity.
    raw = git(root, 'ls-tree', '-r', '-z', sha)
    records = []
    for record in raw.split(b'\0'):
        if not record:
            continue
        _, path = record.split(b'\t', 1)
        name = path.decode('utf-8', errors='strict')
        if name in NON_BUILD_FILES or name.startswith(NON_BUILD_PREFIXES):
            continue
        records.append(record)
    require(bool(records), 'empty application build input inventory')
    return hashlib.sha256(b'\0'.join(records) + b'\0').hexdigest()


def runtime_identity(root, sha):
    recipe = git(root, 'show', f'{sha}:{RUNTIME_RECIPE}')
    base = re.search(rb'^FROM (\S+)\s*$', recipe, re.M)
    require(base and re.search(rb'@sha256:[0-9a-f]{64}$', base.group(1)), 'runtime recipe has no pinned base')
    return recipe, base.group(1).decode('ascii'), hashlib.sha256(recipe).hexdigest()


def plan(root, source, target):
    require(SHA.fullmatch(source) and SHA.fullmatch(target), 'source and runtime must be full commit SHAs')
    main = git(root, 'rev-parse', 'HEAD^{commit}').decode().strip()
    require(ancestor(root, target, main) and ancestor(root, source, target), 'commits must be on reviewed main ancestry')
    old_hash, target_hash = application_input_hash(root, source), application_input_hash(root, target)
    _, base, recipe_hash = runtime_identity(root, target)
    return {'schemaVersion': 1, 'applicationInputHashScheme': 'git-tree-records-v1',
            'candidateApplicationCommit': source, 'runtimeCommit': target,
            'candidateApplicationInputSha256': old_hash, 'applicationInputSha256': target_hash,
            'applicationInputsEquivalent': old_hash == target_hash,
            'runtimeRecipeSha256': recipe_hash, 'runtimeBase': base,
            'applicationArtifact': None, 'artifactReused': False, 'published': False,
            'deploymentPerformed': False, 'contractQualified': False, 'runtimeBootVerified': False}


def file_hash(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def payload_hash(build):
    files = sorted((build / 'quarkus-app').rglob('*'))
    files += [build / 'reports/bom.json', build / HANDOFF.RECEIPT]
    inventory = {}
    for path in files:
        require(not path.is_symlink(), 'symlink in packaged application')
        if path.is_dir():
            continue
        require(path.is_file(), 'missing packaged application file')
        inventory[path.relative_to(build).as_posix()] = file_hash(path)
    require('quarkus-app/quarkus-run.jar' in inventory, 'missing fast-jar')
    encoded = json.dumps(inventory, sort_keys=True, separators=(',', ':')).encode()
    return hashlib.sha256(encoded).hexdigest()


def verify_oci(path, expected_labels):
    with tarfile.open(path, 'r:') as archive:
        names = archive.getnames()
        require(len(names) <= 512 and len(set(names)) == len(names), 'invalid OCI archive inventory')
        index_member = archive.getmember('index.json')
        require(index_member.isfile() and index_member.size <= 1024 * 1024, 'invalid OCI index')
        index = json.load(archive.extractfile(index_member))
        require(index.get('schemaVersion') == 2 and len(index['manifests']) == 1, 'expected one OCI manifest')
        descriptor = index['manifests'][0]

        def verified_blob(item, metadata=False):
            digest = item['digest']
            require(DIGEST.fullmatch(digest), 'invalid OCI descriptor')
            member = archive.getmember('blobs/sha256/' + digest[7:])
            require(member.isfile() and member.size == item['size'], 'invalid OCI blob')
            with archive.extractfile(member) as stream:
                require('sha256:' + hashlib.file_digest(stream, 'sha256').hexdigest() == digest, 'OCI blob digest mismatch')
                if metadata:
                    require(member.size <= 1024 * 1024, 'oversize OCI metadata')
                    stream.seek(0)
                    return json.load(stream)
            return None

        manifest = verified_blob(descriptor, metadata=True)
        config = verified_blob(manifest['config'], metadata=True)
        require(config['os'] == 'linux' and config['architecture'] == 'arm64', 'unexpected image platform')
        require(all(config['config']['Labels'].get(k) == v for k, v in expected_labels.items()), 'OCI evidence labels mismatch')
        require(bool(manifest['layers']), 'empty OCI image')
        for layer in manifest['layers']:
            verified_blob(layer)
        return descriptor['digest']


def run_poc(root, repo, source, target, out):
    evidence = plan(root, source, target)
    out.mkdir(parents=True, exist_ok=False)
    (out / 'selection.json').write_text(json.dumps(evidence, sort_keys=True) + '\n')
    # Keep the working tree, Gradle outputs, and container packaging context separate from main.
    with tempfile.TemporaryDirectory(prefix='context-runtime-repackage-') as name:
        temporary = Path(name)
        checkout = temporary / 'source'
        git(root, 'worktree', 'add', '--detach', str(checkout), target)
        try:
            artifact = {}
            if evidence['applicationInputsEquivalent']:
                try:
                    evidence['artifactReused'] = HANDOFF.restore(repo, SERVICE, source, checkout, evidence=artifact)
                except Exception as exc:
                    print(f'Verified artifact miss ({type(exc).__name__}); compiling current target.')
            build = checkout / SERVICE / 'build'
            if evidence['artifactReused']:
                require(bool(artifact), 'restored artifact has no evidence receipt')
                evidence['applicationArtifact'] = artifact
            else:
                require(not build.exists(), 'incomplete restore cannot be used for fallback')
                env = {key: value for key, value in os.environ.items() if key not in ('GH_TOKEN', 'GITHUB_TOKEN')}
                env.update(ANALYTICS_SINK_TYPE='clickhouse', AGENT_SVID_NONCE_STORE='redis')
                subprocess.run(['./gradlew', f':{SERVICE}:verifyPackagedLibrarySbom',
                                '-Dquarkus.package.jar.type=fast-jar', '--no-daemon', '--no-build-cache', '--max-workers=2'],
                               cwd=checkout, env=env, check=True)
            evidence['applicationBuildCommit'] = source if evidence['artifactReused'] else target
            recipe, base, recipe_hash = runtime_identity(root, target)
            require(recipe_hash == evidence['runtimeRecipeSha256'], 'runtime recipe changed')
            quarkus = build / 'quarkus-app'
            inventory = build / 'reports/bom.json'
            receipt = build / HANDOFF.RECEIPT
            subprocess.run([sys.executable, str(TOOLS / 'verify-packaged-library-sbom.py'),
                            '--sbom', str(inventory), '--receipt', str(receipt), '--quarkus-app', str(quarkus)], check=True)
            subprocess.run([sys.executable, str(TOOLS / 'verify-image-native-libs.py'), str(quarkus / 'lib'),
                            '--arch', 'arm64', '--base', base], check=True)
            evidence['applicationPayloadSha256'] = payload_hash(build)
            context = temporary / 'context'
            shutil.copytree(quarkus, context / 'quarkus-app')
            subprocess.run(['chmod', '-R', 'a+r', str(context / 'quarkus-app')], check=True)
            (context / 'sbom').mkdir()
            shutil.copyfile(inventory, context / 'sbom/bom.json')
            port = subprocess.check_output([sys.executable, str(TOOLS / 'service-port.py'), str(checkout / SERVICE)], text=True).strip()
            require(port.isdecimal() and 0 < int(port) <= 65535, 'invalid context port')
            (context / 'Dockerfile').write_bytes(recipe + f'\nCOPY sbom/bom.json /app/sbom/bom.json\nENV OPENBANK_SBOM_PATH=/app/sbom/bom.json\nEXPOSE {port}\n'.encode())
            evidence['workflowRunId'] = os.environ.get('GITHUB_RUN_ID')
            evidence['workflowRunAttempt'] = os.environ.get('GITHUB_RUN_ATTEMPT')
            plan_bytes = (json.dumps(evidence, sort_keys=True) + '\n').encode()
            (out / 'plan.json').write_bytes(plan_bytes)
            labels = {'org.opencontainers.image.revision': evidence['applicationBuildCommit'],
                      'io.openbank.runtime.recipe.sha256': recipe_hash,
                      'io.openbank.runtime.repackage.plan.sha256': hashlib.sha256(plan_bytes).hexdigest()}
            archive = out / 'context.oci.tar'
            subprocess.run(['docker', 'buildx', 'build', '--platform=linux/arm64', '--provenance=false', '--sbom=false',
                            '--output', f'type=oci,dest={archive},compression=gzip',
                            *[f'--label={key}={value}' for key, value in labels.items()], str(context)], check=True)
            evidence['ociManifestDigest'] = verify_oci(archive, labels)
            evidence['ociArchiveSha256'] = file_hash(archive)
            evidence['planSha256'] = hashlib.sha256(plan_bytes).hexdigest()
            (out / 'identity.json').write_text(json.dumps(evidence, sort_keys=True) + '\n')
            shutil.copyfile(inventory, out / 'application-sbom.json')
            shutil.copyfile(receipt, out / 'library-verification-receipt.json')
        finally:
            git(root, 'worktree', 'remove', '--force', str(checkout))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', required=True)
    parser.add_argument('--source', default='')
    parser.add_argument('--target', default='')
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    root = TOOLS.parents[1]
    require(os.environ.get('GITHUB_EVENT_NAME') == 'workflow_dispatch' and os.environ.get('GITHUB_REF') == 'refs/heads/main'
            and os.environ.get('RUNNER_OS') == 'Linux' and os.environ.get('RUNNER_ARCH') == 'ARM64', 'requires manual main ARM runner')
    main_sha = git(root, 'rev-parse', 'HEAD^{commit}').decode().strip()
    require(main_sha == os.environ.get('GITHUB_SHA'), 'trusted workflow checkout mismatch')
    target = args.target or main_sha
    run_poc(root, args.repo, args.source or target, target, args.out.resolve())


if __name__ == '__main__':
    main()
