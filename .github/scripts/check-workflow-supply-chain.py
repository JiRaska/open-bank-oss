#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Prevent action tag drift and ratchet GitHub workflow write capabilities."""
import re
import sys
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
WRITE_BASELINE = ROOT / '.github/gates/workflow-write-permissions-baseline.txt'
# The SLSA builder verifies its identity using a version tag (see release-please.yml).
SLSA = 'slsa-framework/slsa-github-generator/.github/workflows/generator_generic_slsa3.yml@v2.1.0'


def write_grants(name, doc):
    """Return stable workflow|owner|permission coordinates for every write grant."""
    grants = set()
    owners = [('top', doc), *[(f'job:{key}', job) for key, job in doc.get('jobs', {}).items()]]
    for owner, value in owners:
        permissions = value.get('permissions')
        if permissions == 'write-all':
            grants.add(f'{name}|{owner}|write-all')
        elif isinstance(permissions, dict):
            grants.update(
                f'{name}|{owner}|{permission}'
                for permission, access in permissions.items()
                if access == 'write'
            )
    return grants


READ_ONLY_ACCESS = ('read', 'none')


def top_level_findings(doc):
    """The workflow-level token must be declared and read-only (OpenSSF Scorecard TokenPermissions).

    A missing block inherits the repository default, which GitHub lets an admin flip to
    read/write without any diff here; a write at the top reaches every job, including the
    ones that never use it. Writes therefore belong to the job that calls the write API.
    """
    if 'permissions' not in doc:
        return ['missing top-level permissions: (declare `permissions: {}` or read-only scopes)']
    permissions = doc['permissions']
    if permissions in ({}, None, 'read-all'):
        return []
    if not isinstance(permissions, dict):
        return [f'top-level permissions must be read-only, got {permissions!r}; grant writes per job']
    return [f'top-level permission {scope}: {access} must move to the job that uses it'
            for scope, access in permissions.items() if access not in READ_ONLY_ACCESS]


def grant_drift(actual, expected):
    errors = []
    for grant in sorted(actual - expected):
        errors.append(f'unexpected workflow write grant: {grant}')
    for grant in sorted(expected - actual):
        errors.append(f'stale workflow write baseline entry: {grant}')
    return errors


# ADR-0358: admin-ui-repin.yml is workflow_dispatch-able from any ref, and a dispatched ref
# runs ITS OWN copy of the YAML. A job that mints the GitOps App token (which writes
# deploy/sandbox, synced by ArgoCD without review) must therefore (a) sit in the main-only
# environment that holds the credential, and (b) fail - not skip - as its first step on any
# other ref, so a run that somehow reaches the job still mints nothing.
REPIN_ENVIRONMENT = 'deploy-pin-sandbox'
MAIN_ONLY_GUARD = "github.ref != 'refs/heads/main'"


def repin_findings(jobs, workflow="admin-ui-repin.yml"):
    errors = []
    for job in jobs.values():
        steps = job.get('steps', [])
        if not any('create-github-app-token' in step.get('uses', '') for step in steps):
            continue
        environment = job.get('environment')
        if isinstance(environment, dict):
            environment = environment.get('name')
        first = steps[0] if steps else {}
        guarded = (MAIN_ONLY_GUARD in str(first.get('if', ''))
                   and re.search(r'(^|\n)\s*exit 1\s*$', first.get('run', ''), re.M) is not None)
        if environment != REPIN_ENVIRONMENT or not guarded:
            errors.append(f'{workflow}: a job that mints the GitHub App token must declare the '
                          f'{REPIN_ENVIRONMENT} environment and fail first on any ref but main')
    return errors


def findings(name, doc):
    errors = list(top_level_findings(doc))
    # A personal subscription credential must never be wired into CI, even if
    # an agent workflow is accidentally re-enabled or the reference moves.
    if 'CLAUDE_CODE_OAUTH_TOKEN' in str(doc):
        errors.append('personal model subscription credential is forbidden in workflows')
    jobs = doc.get('jobs', {})
    events = doc.get('on', doc.get(True, {}))
    if isinstance(events, dict) and 'pull_request' in events and not doc.get('concurrency'):
        errors.append('pull_request workflow must bound superseded runs with concurrency')
    for key, job in jobs.items():
        for item in [job, *job.get('steps', [])]:
            uses = item.get('uses', '')
            if uses and not (uses.startswith('./') or re.fullmatch(r'.+@[0-9a-f]{40}', uses)
                             or (name in ('release-please.yml', 'backfill-release-evidence.yml')
                                 and item is job and uses == SLSA)):
                errors.append(f'{key}: action must use a full commit SHA: {uses}')
    if name in ('main-red-watch.yml', 'admin-ui-deploy.yml'):
        events = doc.get('on', doc.get(True, {}))
        if events.get('workflow_run', {}).get('branches') != ['main']:
            errors.append('workflow_run must reject non-main branches at the trigger')
    if name == 'admin-ui-deploy.yml' and 'build-push' not in jobs:
        errors.append('admin-ui-deploy.yml must keep its build-push job (the deploy pin check is keyed on it)')
    if name in ('admin-ui-repin.yml', 'platform-repin.yml'):
        errors.extend(repin_findings(jobs, name))
    if name == 'platform-images.yml':
        direct = jobs.get('direct-pin', {})
        if not direct or not any('publish-deploy-pin.py deploy' in step.get('run', '')
                                 for step in direct.get('steps', [])):
            errors.append('platform-images.yml must promote opted-in runtime through the protected pin writer')
        errors.extend(repin_findings({'direct-pin': direct}, name))
    if name == 'admin-ui-deploy.yml' and 'build-push' in jobs:
        steps = [step for job in jobs.values() for step in job.get('steps', [])]
        # ADR-0358: the pin is written to deploy/sandbox only as a signed App commit; the
        # ruleset admits nothing else, and GitHub signs createCommitOnBranch only for an App.
        pin = next((step for step in steps if step.get('id') == 'pin'), {})
        if 'publish-deploy-pin.py deploy' not in pin.get('run', '') or \
                pin.get('env', {}).get('DEPLOY_PIN_TOKEN') != '${{ steps.app_token.outputs.token }}':
            errors.append('deploy pin must be written by publish-deploy-pin.py with the GitHub App token')
    if name in ('agent-issue-worker.yml', 'agent-pr-steward.yml'):
        worker = jobs.get('worker', jobs.get('steward', {}))
        if "github.event_name != 'pull_request'" not in worker.get('if', ''):
            errors.append('credential-bearing agent job must exclude pull_request')
        for owner in [doc, *jobs.values()]:
            permissions = owner.get('permissions', {})
            if permissions == 'write-all' or (isinstance(permissions, dict) and 'write' in permissions.values()):
                errors.append('agent workflows must use read-only GITHUB_TOKEN permissions')
        scripts = '\n'.join(step.get('run', '') for step in worker.get('steps', []))
        if 'npm install' in scripts or 'npm ci --prefix .github/scripts/agent-review-claude-cli' not in scripts:
            errors.append('agent CLI must use the shared integrity-locked npm ci installation')
        concurrency = doc.get('concurrency', {})
        if ('github.event.pull_request.number' not in str(concurrency.get('group', '')) or
                'pull_request' not in str(concurrency.get('cancel-in-progress', ''))):
            errors.append('agent PR validation must use a superseding per-PR concurrency lane')
        if name == 'agent-issue-worker.yml':
            if worker.get('needs') != 'admission' or "needs.admission.outputs.proceed == 'true'" not in worker.get('if', ''):
                errors.append('issue worker must depend on successful queue admission')
    if name in ('services-ci.yml', 'services-ci-pr.yml'):  # one workflow, one file per lane
        changes = jobs.get('changes', {})
        verification = jobs.get('verification-metadata', {})
        aggregate = jobs.get('all-green', {})
        output = changes.get('outputs', {}).get('verification-modules', '')
        if 'steps.detect.outputs.verification-modules' not in output:
            errors.append('changes must export the module verification plan from its detector')
        matrix_output = changes.get('outputs', {}).get('verification-shards-json', '')
        strategy = verification.get('strategy', {})
        matrix = strategy.get('matrix', {})
        if ('steps.detect.outputs.verification-shards-json' not in matrix_output
                or 'fromJSON(needs.changes.outputs.verification-shards-json)' not in matrix.get('shard', '')):
            errors.append('verification metadata must shard the changed module plan')
        if strategy.get('fail-fast') is not False:
            errors.append('verification metadata must report every shard, even after one fails')
        verification_if = verification.get('if', '')
        if ("needs.changes.result == 'success'" not in verification_if
                or "needs.changes.outputs.verification-modules != ''" not in verification_if):
            errors.append('verification metadata must allocate a runner only for a successful non-empty plan')
        verification_run = '\n'.join(step.get('run', '') for step in verification.get('steps', []))
        if '--modules "${{ matrix.shard.modules }}" --enforce' not in verification_run:
            errors.append('each metadata shard must verify its selected modules')
        aggregate_run = '\n'.join(step.get('run', '') for step in aggregate.get('steps', []))
        if ('needs.changes.result' not in aggregate_run or 'scope is unknown' not in aggregate_run):
            errors.append('all-green must fail closed when changed-service detection has no verdict')
        if ("needs.changes.outputs.verification-modules" not in aggregate_run
                or 'needs.verification-metadata.result' not in aggregate_run
                or '!= "success"' not in aggregate_run):
            errors.append('all-green must reject a missing metadata shard verdict for changed build files')
    return errors


def steward_scope_findings(prompt, rules, workflow):
    errors = []
    prefixes = ((rules or {}).get('autonomous_agent_prs') or {}).get('agent_branch_prefixes')
    # 2026-10-14 (owner decision): the live scope may legitimately be empty — the guard then
    # covers agent PRs via declared agent accounts only. Missing or mistyped is still a defect.
    if not isinstance(prefixes, list):
        errors.append('authoritative autonomous branch prefixes must be readable')
    required = ('openbank-libs/governance/rules.yaml', 'agent_branch_prefixes',
                'never fall back to a hard-coded branch prefix')
    if any(text not in prompt for text in required):
        errors.append('steward prompt must fail closed on the authoritative branch-prefix list')
    events = workflow.get('on', workflow.get(True, {}))
    paths = (events.get('pull_request') or {}).get('paths', [])
    if '.github/agent-prompts/pr-steward.md' not in paths:
        errors.append('steward prompt changes must trigger workflow validation')
    return errors


def main():
    if '--self-test' in sys.argv:
        fixture = {
            'permissions': {'contents': 'read', 'issues': 'write'},
            'jobs': {
                'safe': {'permissions': {'contents': 'read'}},
                'oidc': {'permissions': {'id-token': 'write'}},
                'all': {'permissions': 'write-all'},
            },
        }
        expected = {
            'fixture.yml|top|issues',
            'fixture.yml|job:oidc|id-token',
            'fixture.yml|job:all|write-all',
        }
        actual = write_grants('fixture.yml', fixture)
        if actual != expected:
            print(f'::error::write-permission self-test failed: {sorted(actual)}')
            return 1
        if grant_drift(actual | {'new.yml|top|contents'}, expected) != [
            'unexpected workflow write grant: new.yml|top|contents'
        ]:
            print('::error::write-permission self-test did not reject a new grant')
            return 1
        if grant_drift(actual - {'fixture.yml|top|issues'}, expected) != [
            'stale workflow write baseline entry: fixture.yml|top|issues'
        ]:
            print('::error::write-permission self-test did not reject stale debt')
            return 1
        top_cases = [
            ({'jobs': {}}, 1),
            ({'permissions': {'contents': 'read', 'issues': 'write'}}, 1),
            ({'permissions': 'write-all'}, 1),
            ({'permissions': {}}, 0),
            ({'permissions': 'read-all'}, 0),
            ({'permissions': {'contents': 'read', 'checks': 'none'}}, 0),
        ]
        for doc, want in top_cases:
            if len(top_level_findings(doc)) != want:
                print(f'::error::top-level permission self-test misjudged {doc}')
                return 1
        print('self-test ok: write grants are owner-scoped; new and stale grants both fail; '
              'top level must be declared and read-only')
        return 0

    paths = sorted((ROOT / '.github/workflows').glob('*.yml')) + sorted((ROOT / '.github/workflows').glob('*.yaml'))
    print(f'SUBJECTS={len(paths)}')
    errors = []
    for path in paths:
        doc = yaml.safe_load(path.read_text())
        errors.extend(f'{path.name}: {error}' for error in findings(path.name, doc))
    actual_grants = set().union(*(write_grants(path.name, yaml.safe_load(path.read_text())) for path in paths))
    if not WRITE_BASELINE.is_file():
        errors.append(f'{WRITE_BASELINE.relative_to(ROOT)}: write-permission baseline is missing')
    else:
        expected_grants = {
            line.strip() for line in WRITE_BASELINE.read_text().splitlines()
            if line.strip() and not line.lstrip().startswith('#')
        }
        errors.extend(grant_drift(actual_grants, expected_grants))

    steward_path = ROOT / '.github/workflows/agent-pr-steward.yml'
    steward = yaml.safe_load(steward_path.read_text())
    rules = yaml.safe_load((ROOT / 'openbank-libs/governance/rules.yaml').read_text())
    prompt = (ROOT / '.github/agent-prompts/pr-steward.md').read_text()
    errors.extend(f'agent-pr-steward.yml: {error}'
                  for error in steward_scope_findings(prompt, rules, steward))
    for error in errors:
        print(f'::error::{error}')
    return bool(errors)


if __name__ == '__main__':
    sys.exit(main())
