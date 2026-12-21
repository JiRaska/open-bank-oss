#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
import copy
import json
import os
import tempfile
import subprocess
import importlib.util
import re
import unittest
from pathlib import Path

import yaml

spec = importlib.util.spec_from_file_location('guard', Path(__file__).with_name('check-workflow-supply-chain.py'))
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)


class SupplyChainTest(unittest.TestCase):
    def test_auto_deploy_pr_discloses_carried_pins_and_contract_verdict(self):
        workflow = yaml.safe_load((guard.ROOT / '.github/workflows/auto-deploy.yml').read_text())
        steps = workflow['jobs']['gitops-pr']['steps']
        rewrite = next(step for step in steps if step.get('id') == 'rewrite')['run']
        body = next(step for step in steps if step.get('id') == 'gitops_pr')['with']['body']

        def complete(rewrite_script, pr_body):
            return (all(token in rewrite_script for token in
                        ('CARRIED_PRS+=("#${n}")', 'carried_prs=${CARRIED_PRS[*]}',
                         'carried_prs=none'))
                    and 'needs.build-push.outputs.deployable_services' in pr_body
                    and 'needs.can-i-deploy.outputs.deployable' in pr_body
                    and 'steps.rewrite.outputs.carried_prs' in pr_body
                    and '**Deployed services:**' not in pr_body)

        self.assertTrue(complete(rewrite, body))
        self.assertFalse(complete(rewrite.replace('CARRIED_PRS+=("#${n}")', ':'), body))
        self.assertFalse(complete(rewrite, body.replace('steps.rewrite.outputs.carried_prs', 'none')))

    def test_personal_model_credential_is_rejected_in_every_workflow(self):
        for name in ('agent-review.yml', 'other.yml'):
            doc = {'jobs': {'test': {'steps': [{
                'run': 'echo ${{ secrets.CLAUDE_CODE_OAUTH_TOKEN }}',
            }]}}}
            self.assertIn('personal model subscription credential is forbidden in workflows',
                          guard.findings(name, doc))

    def test_tags_fail_for_steps_and_reusable_jobs(self):
        for job in ({'uses': 'owner/action@v1'}, {'steps': [{'uses': 'actions/checkout@v4'}]}):
            self.assertTrue(guard.findings('example.yml', {'permissions': {}, 'jobs': {'test': job}}))

    def test_pins_and_local_actions_pass(self):
        job = {'steps': [{'uses': './local'}, {'uses': 'actions/checkout@' + 'a' * 40}]}
        self.assertFalse(guard.findings('example.yml', {'permissions': {}, 'jobs': {'test': job}}))

    def test_top_level_permissions_must_be_declared_and_read_only(self):
        job = {'permissions': {'issues': 'write'}, 'steps': []}
        self.assertFalse(guard.findings('example.yml', {'permissions': {}, 'jobs': {'test': job}}))
        self.assertFalse(guard.findings('example.yml', {'permissions': 'read-all', 'jobs': {}}))
        for top in (None, {'contents': 'read', 'issues': 'write'}, 'write-all', {'id-token': 'write'}):
            doc = {'jobs': {'test': job}}
            if top is not None:
                doc['permissions'] = top
            with self.subTest(top=top):
                self.assertTrue(guard.top_level_findings(doc))
                self.assertTrue(guard.findings('example.yml', doc))

    def test_every_real_workflow_regresses_when_a_write_moves_to_the_top(self):
        for path in sorted((guard.ROOT / '.github/workflows').glob('*.y*ml')):
            original = yaml.safe_load(path.read_text())
            self.assertFalse(guard.top_level_findings(original), path.name)
            for mutation in ('drop', 'write'):
                doc = copy.deepcopy(original)
                if mutation == 'drop':
                    doc.pop('permissions')
                else:
                    doc['permissions'] = {'contents': 'write'}
                with self.subTest(name=path.name, mutation=mutation):
                    self.assertTrue(guard.top_level_findings(doc))

    def test_slsa_exception_cannot_spread(self):
        doc = {'permissions': {}, 'jobs': {'provenance': {'uses': guard.SLSA}}}
        self.assertFalse(guard.findings('release-please.yml', doc))
        self.assertTrue(guard.findings('other.yml', doc))
        doc['jobs']['provenance']['uses'] = guard.SLSA.replace('v2.1.0', 'main')
        self.assertTrue(guard.findings('release-please.yml', doc))

    def test_trigger_filter_regression(self):
        for name in ('main-red-watch.yml', 'admin-ui-deploy.yml'):
            self.assertTrue(guard.findings(name, {'permissions': {}, 'on': {'workflow_run': {}}, 'jobs': {}}))
            self.assertNotIn('workflow_run must reject non-main branches at the trigger',
                             guard.findings(name, {'permissions': {}, 'on': {'workflow_run': {'branches': ['main']}},
                                                   'jobs': {}}))

    def test_admin_ui_deploy_pin_uses_the_app_token(self):
        path = guard.ROOT / '.github/workflows/admin-ui-deploy.yml'
        original = yaml.safe_load(path.read_text())
        self.assertFalse(guard.findings(path.name, original))

        mutated = copy.deepcopy(original)
        step = next(
            step for job in mutated['jobs'].values() for step in job.get('steps', [])
            if step.get('id') == 'pin'
        )
        step['env']['DEPLOY_PIN_TOKEN'] = '${{ secrets.GITHUB_TOKEN }}'
        self.assertIn(
            'deploy pin must be written by publish-deploy-pin.py with the GitHub App token',
            guard.findings(path.name, mutated),
        )

    def test_admin_ui_deploy_without_build_push_job_fails(self):
        # A renamed job must not silently switch the pin-token check off.
        path = guard.ROOT / '.github/workflows/admin-ui-deploy.yml'
        mutated = yaml.safe_load(path.read_text())
        mutated['jobs']['renamed'] = mutated['jobs'].pop('build-push')
        self.assertIn('admin-ui-deploy.yml must keep its build-push job (the deploy pin check is keyed on it)',
                      guard.findings(path.name, mutated))

    def test_admin_ui_repin_app_token_only_on_main(self):
        path = guard.ROOT / '.github/workflows/admin-ui-repin.yml'
        original = yaml.safe_load(path.read_text())
        self.assertFalse(guard.findings(path.name, original))
        message = ('admin-ui-repin.yml: a job that mints the GitHub App token must declare the '
                   f'{guard.REPIN_ENVIRONMENT} environment and fail first on any ref but main')
        for mutation in ('no-environment', 'other-environment', 'no-guard', 'guard-skips',
                         'guard-not-first'):
            doc = copy.deepcopy(original)
            job = doc['jobs']['repin']
            if mutation == 'no-environment':
                job.pop('environment')
            elif mutation == 'other-environment':
                job['environment'] = 'copilot'
            elif mutation == 'no-guard':
                job['steps'].pop(0)
            elif mutation == 'guard-skips':
                job['steps'][0]['run'] = 'echo not main; exit 0'
            else:
                job['steps'].insert(0, job['steps'].pop(1))
            with self.subTest(mutation=mutation):
                self.assertIn(message, guard.findings(path.name, doc))

    def test_platform_pin_writers_require_main_only_environment(self):
        for file, job_name in (("platform-images.yml", "direct-pin"), ("platform-repin.yml", "repin")):
            original = yaml.safe_load((guard.ROOT / ".github/workflows" / file).read_text())
            self.assertFalse(guard.findings(file, original))
            for mutation in ("environment", "guard"):
                doc = copy.deepcopy(original)
                job = doc["jobs"][job_name]
                if mutation == "environment":
                    job.pop("environment")
                else:
                    job["steps"].pop(0)
                with self.subTest(file=file, mutation=mutation):
                    self.assertTrue(guard.findings(file, doc))

    def test_publish_older_pin_is_a_distinct_outcome(self):
        import os
        import tempfile
        spec = importlib.util.spec_from_file_location(
            'publish', Path(__file__).with_name('publish-deploy-pin.py'))
        publish = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(publish)
        with tempfile.TemporaryDirectory() as tmp:
            out, summary = Path(tmp) / 'out', Path(tmp) / 'summary'
            env = {'GITHUB_OUTPUT': str(out), 'GITHUB_STEP_SUMMARY': str(summary)}
            saved = {k: os.environ.get(k) for k in env}
            os.environ.update(env)
            try:
                rc = publish.on_contract_rejection(
                    'admin-ui', publish.pins.PinError('admin-ui image_source_sha moves backwards'))
                self.assertEqual(rc, 0)
                self.assertIn('outcome=skipped-older\n', out.read_text())
                self.assertIn('skipped-older', summary.read_text())
                out.unlink()
                rc = publish.on_contract_rejection('admin-ui', publish.pins.PinError('outside pins/'))
                self.assertEqual(rc, 1)
                self.assertIn('outcome=rejected\n', out.read_text())
            finally:
                for k, v in saved.items():
                    if v is None:
                        os.environ.pop(k, None)
                    else:
                        os.environ[k] = v

    def test_pull_request_workflow_requires_concurrency(self):
        path = guard.ROOT / '.github/workflows/dependency-review.yml'
        original = yaml.safe_load(path.read_text())
        self.assertFalse(guard.findings(path.name, original))
        mutated = copy.deepcopy(original)
        mutated.pop('concurrency')
        self.assertIn('pull_request workflow must bound superseded runs with concurrency',
                      guard.findings(path.name, mutated))

    def test_agent_regressions_against_real_workflows(self):
        for name, key in [('agent-issue-worker.yml', 'worker'), ('agent-pr-steward.yml', 'steward')]:
            original = yaml.safe_load((guard.ROOT / '.github/workflows' / name).read_text())
            self.assertFalse(guard.findings(name, original))
            for mutation in ('permission', 'pr-secret-job', 'floating-cli', 'admission'):
                if mutation == 'admission' and key != 'worker':
                    continue
                doc = copy.deepcopy(original)
                job = doc['jobs'][key]
                if mutation == 'permission':
                    job['permissions']['contents'] = 'write'
                elif mutation == 'pr-secret-job':
                    job.pop('if')
                elif mutation == 'floating-cli':
                    job['steps'].append({'run': 'npm install -g @anthropic-ai/claude-code'})
                else:
                    job.pop('needs')
                with self.subTest(name=name, mutation=mutation):
                    self.assertTrue(guard.findings(name, doc))

            concurrency_mutation = copy.deepcopy(original)
            concurrency_mutation['concurrency'] = {
                'group': name,
                'cancel-in-progress': False,
            }
            self.assertIn('agent PR validation must use a superseding per-PR concurrency lane',
                          guard.findings(name, concurrency_mutation))

    def test_steward_scope_uses_the_same_authority_as_admission(self):
        workflow = yaml.safe_load(
            (guard.ROOT / '.github/workflows/agent-pr-steward.yml').read_text())
        rules = yaml.safe_load(
            (guard.ROOT / 'openbank-libs/governance/rules.yaml').read_text())
        prompt = (guard.ROOT / '.github/agent-prompts/pr-steward.md').read_text()
        self.assertFalse(guard.steward_scope_findings(prompt, rules, workflow))

        bad_prompt = prompt.replace('openbank-libs/governance/rules.yaml', 'a-local-list')
        self.assertTrue(guard.steward_scope_findings(bad_prompt, rules, workflow))

        bad_workflow = copy.deepcopy(workflow)
        events = bad_workflow.get('on', bad_workflow.get(True))
        events['pull_request']['paths'].remove('.github/agent-prompts/pr-steward.md')
        self.assertTrue(guard.steward_scope_findings(prompt, rules, bad_workflow))

        # An emptied prefix scope is valid policy (owner decision 2026-10-14): this rules
        # document still fails closed, but only because max_open_prs is missing below.
        bad_rules = copy.deepcopy(rules)
        bad_rules['autonomous_agent_prs']['agent_branch_prefixes'] = 'agent/'
        self.assertTrue(guard.steward_scope_findings(prompt, bad_rules, workflow))

    def test_platform_refresh_selects_images_and_uses_immutable_attempt_tags(self):
        workflow = yaml.safe_load((guard.ROOT / '.github/workflows/platform-images.yml').read_text())
        events = workflow[True]
        self.assertIn('platform-image-refresh', events['repository_dispatch']['types'])
        self.assertEqual(events['schedule'][0]['cron'], '17 3 * * *')
        plan = next(step['run'] for step in workflow['jobs']['plan']['steps'] if step.get('id') == 'plan')

        catalog = json.loads(re.search(r"ALL='(.*?)'", plan, re.S).group(1))

        def select(event, image, run_id, attempt):
            with tempfile.TemporaryDirectory() as directory:
                fixture = Path(directory)
                for entry in catalog:
                    context = fixture / entry['context']
                    context.mkdir(parents=True)
                    (context / 'Dockerfile').write_text(f"ARG {entry['version_arg']}=1.2.3\n")
                output = fixture / 'output'
                fixture_env = {**{key: value for key, value in os.environ.items() if not key.startswith('GIT_')},
                               'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': os.devnull}
                before = ''
                if event in ('push', 'pull_request'):
                    workflow_file = fixture / '.github/workflows/platform-images.yml'
                    workflow_file.parent.mkdir(parents=True)
                    workflow_file.write_text('old workflow')
                    def git(*args):
                        return subprocess.check_output(['git', '-C', str(fixture), '-c', 'core.hooksPath=/dev/null',
                                                        '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.com',
                                                        '-c', 'commit.gpgsign=false', *args], env=fixture_env, text=True).strip()
                    git('init', '-q')
                    git('add', '.github/workflows/platform-images.yml')
                    git('commit', '-qm', 'base')
                    before = git('rev-parse', 'HEAD')
                    workflow_file.write_text('new workflow')
                    git('add', '.github/workflows/platform-images.yml')
                    git('commit', '-qm', 'workflow only')
                result = subprocess.run(['bash', '-c', plan], cwd=fixture, capture_output=True,
                                        text=True, env={**fixture_env, 'EVENT': event,
                                                        'INPUT_IMAGE': image, 'BEFORE': before, 'PR_BASE': before,
                                                        'GITHUB_SHA': 'a' * 40,
                                                        'GITHUB_RUN_ID': str(run_id),
                                                        'GITHUB_RUN_ATTEMPT': str(attempt),
                                                        'GITHUB_RUN_NUMBER': str(run_id),
                                                        'GITHUB_OUTPUT': str(output)})
                if result.returncode:
                    return result, []
                matrix = next(line for line in output.read_text().splitlines() if line.startswith('matrix='))
                return result, json.loads(matrix.removeprefix('matrix='))

        first, images = select('repository_dispatch', 'pyrra', 1, 1)
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual([image['name'] for image in images], ['pyrra'])
        self.assertTrue(images[0]['tag'].endswith('-aaaaaaaaaaaa-r1-1-n1'))
        retry, retry_images = select('repository_dispatch', 'pyrra', 1, 2)
        self.assertEqual(retry.returncode, 0, retry.stderr)
        self.assertNotEqual(images[0]['tag'], retry_images[0]['tag'])
        new_run, new_images = select('workflow_dispatch', 'pyrra', 2, 1)
        self.assertEqual(new_run.returncode, 0, new_run.stderr)
        self.assertNotEqual(images[0]['tag'], new_images[0]['tag'])
        invalid, _ = select('repository_dispatch', 'unknown', 3, 1)
        self.assertNotEqual(invalid.returncode, 0)
        scheduled, scheduled_images = select('schedule', '', 4, 1)
        self.assertEqual(scheduled.returncode, 0, scheduled.stderr)
        self.assertTrue(scheduled_images)
        self.assertTrue(all(image['refresh'] for image in scheduled_images))
        pushed, pushed_images = select('push', '', 5, 1)
        self.assertEqual(pushed.returncode, 0, pushed.stderr)
        self.assertEqual(pushed_images, [])
        pr, pr_images = select('pull_request', '', 6, 1)
        self.assertEqual(pr.returncode, 0, pr.stderr)
        self.assertEqual(len(pr_images), len(catalog))

    def test_platform_direct_selection_supports_independent_reviewed_components(self):
        workflow = yaml.safe_load((guard.ROOT / '.github/workflows/platform-images.yml').read_text())
        script = next(step['run'] for step in workflow['jobs']['direct-pin']['steps'] if step.get('id') == 'active')
        policy = json.loads((guard.ROOT / '.github/scripts/platform-direct-pin-policy.json').read_text())
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            config = root / '.github/scripts/platform-direct-pin-policy.json'
            config.parent.mkdir(parents=True)
            apps = root / 'openbank-infra/gitops/apps'; apps.mkdir(parents=True)
            for component, entry in policy.items():
                entry['enabled'] = component != 'presidio-anonymizer'
                app = apps / f"{entry['application']}.yaml"
                path = 'wrong' if component == 'apicurio-runtime' else component
                app.write_text(f'    targetRevision: deploy/sandbox\n    path: pins/{path}\n')
            config.write_text(json.dumps(policy))
            output = root / 'output'
            matrix = [{'repo': entry['image']} for entry in policy.values()]
            result = subprocess.run(['bash', '-c', script], cwd=root, capture_output=True, text=True,
                                    env={**os.environ, 'BUILD_MATRIX': json.dumps(matrix), 'GITHUB_OUTPUT': str(output)})
            self.assertEqual(result.returncode, 0, result.stderr)
            lines = dict(line.split('=', 1) for line in output.read_text().splitlines())
            self.assertEqual(lines['active'], 'true')
            self.assertEqual(set(lines['components'].split()), {'pyrra', 'presidio-analyzer'})

    def test_direct_pin_uses_build_name_and_isolates_failed_artifacts(self):
        workflow = yaml.safe_load((guard.ROOT / '.github/workflows/platform-images.yml').read_text())
        script = next(step['run'] for step in workflow['jobs']['direct-pin']['steps']
                      if step.get('name') == 'Verify and write the protected platform pin')
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            config = root / '.github/scripts/platform-direct-pin-policy.json'
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({
                'first': {'image': 'repo-first'},
                'second-runtime': {'image': 'repo-second'},
                'third': {'image': 'repo-third'},
            }))
            artifacts = root / 'platform-direct-pin'
            artifacts.mkdir()
            (artifacts / 'first.json').write_text('{"repo":"unexpected"}')
            (artifacts / 'second.json').write_text(json.dumps({
                'repo': 'repo-second', 'tag': 'version', 'digest': 'sha256:example',
                'scanReceiptSha256': 'receipt',
            }))
            writer = root / 'deploy-pin-venv/bin/python'
            writer.parent.mkdir(parents=True)
            writer.write_text('#!/bin/bash\nprintf "%s\\n" "$*" >> "$RUNNER_TEMP/writes"\n')
            writer.chmod(0o755)
            matrix = [{'name': name, 'repo': f'repo-{name}'} for name in ('first', 'second', 'third')]
            result = subprocess.run(['bash', '-c', script], cwd=root, capture_output=True, text=True,
                                    env={**os.environ, 'RUNNER_TEMP': str(root),
                                         'COMPONENTS': 'first second-runtime third',
                                         'BUILD_MATRIX': json.dumps(matrix), 'GITHUB_SHA': 'source',
                                         'GITHUB_SERVER_URL': 'https://github.com',
                                         'GITHUB_REPOSITORY': 'owner/repo', 'GITHUB_RUN_ID': '123'})
            self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
            self.assertIn('invalid successful candidate artifact for first', result.stdout)
            self.assertIn('missing successful candidate artifact for third', result.stdout)
            writes = (root / 'writes').read_text().splitlines()
            self.assertEqual(len(writes), 1)
            self.assertIn('--component second-runtime', writes[0])

    def test_platform_image_tag_follows_scan_and_attestation(self):
        workflow = yaml.safe_load((guard.ROOT / '.github/workflows/platform-images.yml').read_text())
        gate_manifest = yaml.safe_load((guard.ROOT / '.github/gates/gates.yaml').read_text())
        supply_chain_gate = next(gate for gate in gate_manifest['gates'] if gate['id'] == 'workflow-supply-chain')
        self.assertIn('.github/workflows/platform-images.yml', supply_chain_gate['selftest_inputs'])

        def defects(doc):
            steps = doc['jobs']['build']['steps']
            names = [step.get('name') for step in steps]
            required = ('Build + push', 'Trivy image scan (gate fixable CRITICAL, report HIGH)',
                        'Sign + attest (cosign + KMS, shared lib)', 'Tag attested image',
                        'Record result')
            if any(name not in names for name in required):
                return ['required release step missing']
            errors = []
            if [names.index(name) for name in required] != sorted(names.index(name) for name in required):
                errors.append('tag must follow scan and attestation')
            by_name = {step.get('name'): step for step in steps}
            def commands(name):
                return [line.strip() for line in by_name[name]['run'].splitlines()
                        if line.strip() and not line.lstrip().startswith('#')]

            push = '\n'.join(commands('Build + push'))
            scan = commands('Trivy image scan (gate fixable CRITICAL, report HIGH)')
            attest = commands('Sign + attest (cosign + KMS, shared lib)')
            tag = by_name['Tag attested image']['run']
            if 'push-by-digest=true' not in push or re.search(r'(^|\s)-t\s+', push):
                errors.append('build must push an untagged digest')
            gate = next((i for i, line in enumerate(scan) if '--exit-code 1' in line and '|| true' not in line), -1)
            receipt = next((i for i, line in enumerate(scan) if line.startswith('python3 .github/scripts/platform-scan-receipt.py ')), -1)
            if not scan or scan[0] != 'set -euo pipefail' or gate < 0 or receipt <= gate:
                errors.append('critical vulnerability scan must stop the release before receipt creation')
            signing = next((i for i, line in enumerate(attest) if line.startswith('cosign_sign_and_attest ') and '|| true' not in line), -1)
            scan_signing = next((i for i, line in enumerate(attest) if line.startswith('cosign_attest_platform_scan ') and '|| true' not in line), -1)
            if not attest or attest[0] != 'set -euo pipefail' or signing < 0 or scan_signing <= signing:
                errors.append('failed signing, attestation or scan receipt verification must stop the release')
            if 'scanReceiptSha256' not in by_name['Record result']['run']:
                errors.append('the promotion artifact must carry the signed scan receipt hash')
            promotion = next(step for step in doc['jobs']['gitops-pr']['steps'] if step.get('id') == 'gitops_pr')
            if 'steps.rewrite.outputs.summary' not in promotion['with']['commit-message']:
                errors.append('the signed promotion commit must bind the scan receipt hash, not only the PR body')
            if '--prefer-index=false' not in tag or '[ "$got" = "$DIGEST" ]' not in tag:
                errors.append('tag must preserve and verify the attested digest')
            return errors

        self.assertEqual(defects(workflow), [])
        for mutation in ('early-tag', 'tagged-build', 'scan-bypass', 'attest-bypass',
                         'scan-receipt-bypass', 'scan-receipt-no-hash', 'scan-receipt-pr-body-only', 'index-wrap', 'no-digest-check'):
            doc = copy.deepcopy(workflow)
            steps = doc['jobs']['build']['steps']
            named = {step.get('name'): step for step in steps}
            if mutation == 'early-tag':
                tag_step = named['Tag attested image']
                steps.remove(tag_step)
                steps.insert(steps.index(named['Trivy image scan (gate fixable CRITICAL, report HIGH)']), tag_step)
            elif mutation == 'tagged-build':
                named['Build + push']['run'] += '\ndocker buildx build -t "$IMAGE:$TAG" --push "$CONTEXT"'
            elif mutation == 'scan-bypass':
                named['Trivy image scan (gate fixable CRITICAL, report HIGH)']['run'] = (
                    named['Trivy image scan (gate fixable CRITICAL, report HIGH)']['run'].replace(
                        '--exit-code 1', '--exit-code 0'))
            elif mutation == 'attest-bypass':
                named['Sign + attest (cosign + KMS, shared lib)']['run'] = (
                    named['Sign + attest (cosign + KMS, shared lib)']['run'].replace('set -euo pipefail', 'set -uo pipefail') + '\necho attestation skipped')
            elif mutation == 'scan-receipt-bypass':
                named['Sign + attest (cosign + KMS, shared lib)']['run'] = (
                    named['Sign + attest (cosign + KMS, shared lib)']['run'].replace('cosign_attest_platform_scan', 'echo skip'))
            elif mutation == 'scan-receipt-no-hash':
                named['Record result']['run'] = named['Record result']['run'].replace('scanReceiptSha256', 'skipped')
            elif mutation == 'scan-receipt-pr-body-only':
                promotion = next(step for step in doc['jobs']['gitops-pr']['steps'] if step.get('id') == 'gitops_pr')
                promotion['with']['commit-message'] = 'chore(gitops): pin image'
            elif mutation == 'index-wrap':
                named['Tag attested image']['run'] = named['Tag attested image']['run'].replace(
                    '--prefer-index=false', '')
            else:
                named['Tag attested image']['run'] = named['Tag attested image']['run'].replace(
                    '[ "$got" = "$DIGEST" ]', 'true')
            with self.subTest(mutation=mutation):
                self.assertTrue(defects(doc))

    def test_services_ci_dispatch_and_fail_closed_contract(self):
        pr_lane = yaml.safe_load((guard.ROOT / '.github/workflows/services-ci-pr.yml').read_text())
        self.assertFalse(guard.findings('services-ci-pr.yml', pr_lane))
        pr_lane['jobs']['all-green']['steps'] = []
        self.assertTrue(guard.findings('services-ci-pr.yml', pr_lane))
        original = yaml.safe_load((guard.ROOT / '.github/workflows/services-ci.yml').read_text())
        self.assertFalse(guard.findings('services-ci.yml', original))
        for mutation in ('missing-plan-output', 'missing-matrix-output', 'unsharded-verifier',
                         'fail-fast-verifier', 'wrong-shard-target', 'unbounded-verifier',
                         'detector-failure-passes', 'missing-shard-verdict-passes'):
            doc = copy.deepcopy(original)
            if mutation == 'missing-plan-output':
                doc['jobs']['changes']['outputs'].pop('verification-modules')
            elif mutation == 'missing-matrix-output':
                doc['jobs']['changes']['outputs'].pop('verification-shards-json')
            elif mutation == 'unsharded-verifier':
                doc['jobs']['verification-metadata']['strategy']['matrix']['shard'] = '[]'
            elif mutation == 'fail-fast-verifier':
                doc['jobs']['verification-metadata']['strategy']['fail-fast'] = True
            elif mutation == 'wrong-shard-target':
                doc['jobs']['verification-metadata']['steps'][-1]['run'] = 'echo skipped'
            elif mutation == 'unbounded-verifier':
                doc['jobs']['verification-metadata']['if'] = 'always()'
            elif mutation == 'missing-shard-verdict-passes':
                step = next(step for step in doc['jobs']['all-green']['steps']
                            if step.get('name') == 'Verify no service failed')
                step['run'] = (
                    'if [ "${{ needs.changes.result }}" != "success" ]; then '
                    'echo "scope is unknown"; exit 1; fi')
            else:
                step = next(step for step in doc['jobs']['all-green']['steps']
                            if step.get('name') == 'Verify no service failed')
                step['run'] = 'echo green'
            with self.subTest(mutation=mutation):
                self.assertTrue(guard.findings('services-ci.yml', doc))


    def test_security_regression_partial_graphql_errors_fail_closed(self):
        workflow = yaml.safe_load(
            (guard.ROOT / '.github/workflows/security-regression-test.yml').read_text())
        script = workflow['jobs']['security-regression-test']['steps'][0]['with']['script']
        runner = r"""
const {script} = JSON.parse(require('node:fs').readFileSync(0, 'utf8'));
const run = new (Object.getPrototypeOf(async function() {}).constructor)(
  'github', 'context', 'core', script);
const clone = x => JSON.parse(JSON.stringify(x));
const connection = {nodes: [{path: 'src/main/Fix.kt'}],
  pageInfo: {hasNextPage: false, endCursor: null}};
const data = {repository: {issue0: null,
  issue1: {labels: {nodes: [{name: 'security'}]}},
  pullRequest: {files: connection}}};
const missing = {type: 'NOT_FOUND', path: ['repository', 'issue0']};
const fixtures = [];
function add(name, errors, mutate, expected) {
  const response = clone(data);
  mutate(response.repository);
  fixtures.push({name, errors, response, expected});
}
add('missing reference does not hide real security issue', [missing], () => {}, 'failed');
add('missing reference plus regression test', [missing], r => {
  r.pullRequest.files.nodes.push({path: 'src/test/FixTest.kt'});
}, 'passed');
for (const type of ['FORBIDDEN', 'RATE_LIMITED', 'INTERNAL', undefined]) {
  add(`partial ${type}`, [{...missing, type}], r => {r.issue1.labels.nodes = [];}, 'threw');
}
for (const path of [undefined, ['repository', 'issue9'],
  ['repository', 'issue0', 'labels'], ['repository', 'pullRequest', 'files']]) {
  add(`invalid error path ${path}`, [{type: 'NOT_FOUND', path}], () => {}, 'threw');
}
add('mixed errors', [missing, {...missing, type: 'FORBIDDEN'}], () => {}, 'threw');
add('empty errors', [], () => {}, 'threw');
add('non-null failed alias', [missing], r => {r.issue0 = r.issue1;}, 'threw');
add('missing labels', [missing], r => {r.issue1 = {};}, 'threw');
add('missing requested alias', [missing], r => {delete r.issue1;}, 'threw');
add('null alias without error', null, () => {}, 'threw');
add('ordinary security response', null, r => {r.issue0 = r.issue1;}, 'failed');
const pricingTest = 'openbank-infra/gitops/components/pricing/pricing_rest_ext_test.rego';
const pricingPolicy = 'openbank-infra/gitops/components/pricing/pricing_rest_ext.rego';
add('Rego regression test from pricing security fix', null, r => {
  r.issue0 = r.issue1;
  r.pullRequest.files.nodes.push({path: pricingTest});
}, 'passed');
add('production Rego policy is not a test', null, r => {
  r.issue0 = r.issue1;
  r.pullRequest.files.nodes.push({path: pricingPolicy});
}, 'failed');
add('arbitrary Rego file is not a test', null, r => {
  r.issue0 = r.issue1;
  r.pullRequest.files.nodes.push({path: 'openbank-infra/opa/policies/pricing.rego'});
}, 'failed');
(async () => {
  for (const fixture of fixtures) {
    let result = 'passed';
    try {
      await run({graphql: async () => {
        if (fixture.errors !== null) throw {errors: fixture.errors, data: fixture.response};
        return fixture.response;
      }}, {repo: {owner: 'example', repo: 'example'},
        payload: {pull_request: {number: 3, body: 'Closes #1, fixes #2'}}},
      {info() {}, setFailed() { result = 'failed'; }});
    } catch { result = 'threw'; }
    require('node:assert/strict').equal(result, fixture.expected, fixture.name);
  }
  console.log(`${fixtures.length} real workflow GraphQL cases passed`);
})().catch(error => {console.error(error); process.exitCode = 1;});
"""
        result = subprocess.run(['node', '-e', runner], input=json.dumps({'script': script}),
                                text=True, capture_output=True, timeout=20)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
