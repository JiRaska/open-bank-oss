#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Hermetic workflow/runner contracts; Docker is a local fake, never a workload."""
import hashlib
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

from gatelib import hermetic_git_env

ROOT = Path(__file__).resolve().parents[2]
WORKFLOW = ROOT / '.github/workflows/perf-baseline.yml'
RUNNER = ROOT / '.github/scripts/run-k6-advisory-baseline.py'


class AdvisoryBaselineTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.fake = self.root / 'docker'
        self.fake.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys
args = sys.argv[1:]
pathlib.Path('docker-args.json').write_text(json.dumps(args))
if '--no-thresholds-fail' in args:
    print('unknown flag: --no-thresholds-fail', file=sys.stderr)
    raise SystemExit(104)
summary = next((a.split('=', 1)[1] for a in args if a.startswith('--summary-export=')), None)
if summary is None and '--summary-export' in args:
    summary = args[args.index('--summary-export') + 1]
if os.environ.get('FAKE_SUMMARY') != 'ABSENT':
    pathlib.Path(summary).write_text(os.environ['FAKE_SUMMARY'])
raise SystemExit(int(os.environ.get('FAKE_EXIT', '0')))
''')
        self.fake.chmod(0o755)
        self.env = {**os.environ, 'PATH': str(self.root) + os.pathsep + os.environ['PATH'],
                    'BASE_URL': 'https://example.invalid', 'PERF_READ_TOKEN': 'synthetic-only',
                    'LEDGER_URL': 'https://example.invalid', 'TXN_URL': 'https://example.invalid',
                    'PERF_ACCOUNT_ID': '30000000-0000-0000-0000-000000000103',
                    'K6_IMAGE': 'synthetic-pinned-image', 'MODULE_DEF': 'fixture.js',
                    'GITHUB_OUTPUT': str(self.root / 'outputs'), 'FAKE_EXIT': '0',
                    'FAKE_SUMMARY': json.dumps({'metrics': {'checks': {'thresholds': {'rate==1': False}}}})}
        self.workflow = yaml.safe_load(WORKFLOW.read_text())

    def workflow_run(self, job='module-read-baselines'):
        step = next(x for x in self.workflow['jobs'][job]['steps'] if x.get('name') == ('Run k6 baseline' if job == 'k6' else 'Run k6 module read baseline'))
        command = step['run'].replace('${{ matrix.id }}', 'fixture').replace('${{ matrix.fixtures }}', '')
        # Execute the real checked-in shell step with a private fake Docker and real runner.
        command = command.replace('.github/scripts/run-k6-advisory-baseline.py', str(RUNNER))
        return subprocess.run(['bash', '-c', command], cwd=self.root, env=self.env, capture_output=True, text=True, check=False)

    def test_real_workflow_runs_supported_cli_for_both_lanes(self):
        for job in ['k6', 'module-read-baselines']:
            with self.subTest(job=job):
                result = self.workflow_run(job)
                self.assertEqual(result.returncode, 0, result.stderr)
                args = json.loads((self.root / 'docker-args.json').read_text())
                self.assertNotIn('--no-thresholds', args)
                self.assertNotIn('--no-thresholds-fail', args)

    def test_real_workflow_keeps_threshold_breach_advisory(self):
        self.env.update(FAKE_EXIT='99', FAKE_SUMMARY=json.dumps({'metrics': {'checks': {'thresholds': {'rate==1': True}}}}))
        result = self.workflow_run()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('::warning::', result.stdout)
        self.assertTrue(json.loads((self.root / 'fixture-summary.json').read_text())['metrics']['checks']['thresholds']['rate==1'])
        collected = subprocess.run(['python3', str(ROOT / '.github/scripts/collect-test-run-evidence.py'),
                                    '--service', str(self.root), '--component', 'openbank-account-service',
                                    '--performance-summary', str(self.root / 'fixture-summary.json'),
                                    '--out', str(self.root / 'run.json')], cwd=ROOT, env=self.env,
                                   capture_output=True, text=True, check=False)
        self.assertEqual(collected.returncode, 0, collected.stderr)
        rows = json.loads((self.root / 'run.json').read_text())['specializedEvidence']
        self.assertEqual(next(row['state'] for row in rows if row['kind'] == 'performance'), 'failed')

    def test_money_path_runs_nightly_without_rescheduling_advisory_module_reads(self):
        workflow = yaml.load(WORKFLOW.read_text(), Loader=yaml.BaseLoader)
        self.assertCountEqual(workflow['on']['schedule'], [
            {'cron': '0 4 * * 2'},
            {'cron': '0 4 * * 0,1,3,4,5,6'},
        ])
        self.assertFalse(workflow['on']['workflow_dispatch'])
        self.assertNotIn('if', workflow['jobs']['k6'])
        self.assertEqual(
            workflow['jobs']['module-read-baselines']['if'],
            "github.event_name == 'workflow_dispatch' || github.event.schedule == '0 4 * * 2'",
        )

    def test_money_path_manual_trigger_cannot_select_the_read_token_destinations(self):
        workflow = yaml.load(WORKFLOW.read_text(), Loader=yaml.BaseLoader)
        self.assertIn('workflow_dispatch', workflow['on'])
        self.assertFalse(workflow['on']['workflow_dispatch'])

        job = workflow['jobs']['k6']
        targets = {'LEDGER_URL': '${{ vars.PERF_LEDGER_URL }}', 'TXN_URL': '${{ vars.PERF_TXN_URL }}'}
        for name, binding in targets.items():
            self.assertEqual(job['env'][name], binding)
            for step in job['steps']:
                self.assertNotIn(name, step.get('env', {}), step.get('name'))
                self.assertNotIn(f'{name}=', step.get('run', ''), step.get('name'))

    def test_money_path_evidence_requires_a_successful_authenticated_read(self):
        job = self.workflow['jobs']['k6']
        self.assertEqual(job['env']['PERF_READ_TOKEN'], '${{ secrets.PERF_READ_TOKEN }}')
        step = next(item for item in job['steps'] if item.get('name') == 'Run k6 baseline')
        self.assertNotIn('PERF_READ_TOKEN', step.get('env', {}))
        self.assertEqual(step['if'], "steps.target.outputs.run == 'true'")
        self.assertIn('--definition perf/k6/money-path-smoke.js --fail-thresholds', step['run'])

        smoke = (ROOT / 'perf/k6/money-path-smoke.js').read_text()
        self.assertIn('http.expectedStatuses(200)', smoke)
        self.assertNotIn('http.expectedStatuses(200, 401)', smoke)
        self.assertIn('"checks": ["rate==1.0"]', smoke)
        self.assertIn('"ledger journals 200"', smoke)
        self.assertIn('"txn list 200"', smoke)
        self.assertNotIn('"ledger journals 200|401"', smoke)
        self.assertNotIn('"txn list 200|401"', smoke)
        self.assertIn('Authorization: `Bearer ${__ENV.PERF_READ_TOKEN || ""}`', smoke)

        result = self.workflow_run(job='k6')
        self.assertEqual(result.returncode, 0, result.stderr)
        args = json.loads((self.root / 'docker-args.json').read_text())
        env_names = [args[i + 1] for i, flag in enumerate(args[:-1]) if flag == '--env']
        self.assertIn('PERF_READ_TOKEN', env_names)
        self.assertNotIn(self.env['PERF_READ_TOKEN'], ' '.join(args) + result.stdout + result.stderr)

    def test_workflow_fails_on_measured_p95_regression_and_links_revision_range(self):
        definition = 'perf/k6/money-path-smoke.js'
        baseline = self.root / 'perf/baselines/k6-read-baseline.json'
        baseline.parent.mkdir(parents=True)
        baseline.write_text(json.dumps({'scenarios': {definition: {
            'declared_intent_p95_ms': {'ledger_journals_ms': 800},
            'measured_p95_ms': {'ledger_journals_ms': 100},
        }}}))
        env = {**hermetic_git_env(), 'GITHUB_SERVER_URL': 'https://github.example',
               'GITHUB_REPOSITORY': 'test/project'}

        def git(*args):
            return subprocess.check_output(
                ['git', *args], cwd=self.root, env=env, text=True, stderr=subprocess.PIPE,
            ).strip()

        git('init')
        git('add', str(baseline))
        git('-c', 'user.name=Test', '-c', 'user.email=test@example.invalid',
            'commit', '-m', 'Commit baseline')
        base = git('rev-parse', 'HEAD')
        git('-c', 'user.name=Test', '-c', 'user.email=test@example.invalid',
            'commit', '--allow-empty', '-m', 'Change under test')

        step = next(item for item in self.workflow['jobs']['k6']['steps']
                    if item.get('name') == 'Enforce committed p95 baseline')
        self.assertIn("steps.baseline.outcome == 'failure'", step['if'])
        command = step['run'].replace('.github/scripts/compare-k6-baseline.py',
                                      str(ROOT / '.github/scripts/compare-k6-baseline.py'))

        for p95, expected in ((110, 0), (111, 1)):
            with self.subTest(p95=p95):
                (self.root / 'perf-summary.json').write_text(json.dumps({
                    'metrics': {'ledger_journals_ms': {'p(95)': p95}},
                }))
                result = subprocess.run(['bash', '-c', command], cwd=self.root, env=env,
                                        capture_output=True, text=True, check=False)
                self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                if expected:
                    self.assertIn(f'https://github.example/test/project/compare/{base}...{git("rev-parse", "HEAD")}',
                                  result.stdout)

    def test_money_path_breach_fails_and_retains_summary(self):
        threshold = {'ledger_journals_ms': {'thresholds': {'p(95)<800': True}}}
        self.env.update(FAKE_EXIT='99', FAKE_SUMMARY=json.dumps({'metrics': threshold}))
        result = self.workflow_run(job='k6')
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn('ledger_journals_ms p(95)<800', result.stdout)
        self.assertEqual(json.loads((self.root / 'perf-summary.json').read_text())['metrics'], threshold)
        args = json.loads((self.root / 'docker-args.json').read_text())
        self.assertIn('PERF_ACCOUNT_ID', args)
        self.assertNotIn(self.env['PERF_ACCOUNT_ID'], args)

    def run_helper(self, *args):
        return subprocess.run(['python3', str(RUNNER), '--definition', 'fixture.js', '--summary', 'summary.json', *args], cwd=self.root, env=self.env, capture_output=True, text=True, check=False)

    def test_owned_read_workflow_requires_reviewed_target_and_exact_checkout(self):
        workflow = yaml.safe_load((ROOT / '.github/workflows/perf-owned-transaction-read.yml').read_text())
        steps = workflow['jobs']['owned-transaction-read']['steps']
        self.assertEqual(steps[0]['with'], {'ref': '${{ github.sha }}', 'persist-credentials': False})
        step = next(item for item in steps if item.get('name') == 'Run the fixed owned transaction read workload')
        self.assertIn('--target-env OWNED_READ_EDGE_URL', step['run'])
        self.assertIn('--target-origin-pin perf/profiles/adr-0356-owned-transaction-edge-origin.sha256', step['run'])

    def test_owned_read_refuses_unreviewed_origin_before_starting_k6(self):
        pin = self.root / 'origin.sha256'
        target = 'https://reviewed.example.invalid'
        digest = hashlib.sha256(target.encode()).hexdigest()
        self.env = hermetic_git_env(self.env)
        args = ('--target-env', 'BASE_URL', '--target-origin-pin', pin.name)
        self.env['BASE_URL'] = target
        pin.write_text(digest + '\n')
        self.assertNotEqual(self.run_helper(*args).returncode, 0)
        self.assertFalse((self.root / 'docker-args.json').exists())

        def git(*args):
            subprocess.run(['git', *args], cwd=self.root, env=self.env, check=True, capture_output=True)

        git('init', '-q')
        git('add', '--', pin.name)
        git('commit', '-q', '--no-gpg-sign', '-m', 'fixture origin')
        self.env['BASE_URL'] = 'https://elsewhere.example.invalid'
        pin.write_text(hashlib.sha256(self.env['BASE_URL'].encode()).hexdigest() + '\n')
        result = self.run_helper(*args)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('origin pin', result.stdout)
        self.assertNotIn(self.env['BASE_URL'], result.stdout + result.stderr)
        self.assertNotIn(self.env['PERF_READ_TOKEN'], result.stdout + result.stderr)
        self.assertFalse((self.root / 'docker-args.json').exists())

        self.env['BASE_URL'] = target
        result = self.run_helper(*args)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('PERF_READ_TOKEN', json.loads((self.root / 'docker-args.json').read_text()))

    def test_execution_errors_never_become_advisory_success(self):
        for code, summary in [('1', self.env['FAKE_SUMMARY']), ('99', self.env['FAKE_SUMMARY']),
                              ('0', 'ABSENT'), ('99', 'ABSENT'), ('0', '{invalid'),
                              ('0', '{}'), ('0', '{"metrics":{"checks":{"thresholds":{"rate==1":"false"}}}}')]:
            with self.subTest(code=code, summary=summary):
                self.env.update(FAKE_EXIT=code, FAKE_SUMMARY=summary)
                # A previous valid file must not make an absent current summary pass.
                (self.root / 'summary.json').write_text('{"metrics":{"checks":{"thresholds":{"rate==1":false}}}}')
                self.assertNotEqual(self.run_helper().returncode, 0)

    def test_required_configuration_skips_without_starting_docker(self):
        for missing in ['BASE_URL', 'PERF_READ_TOKEN', 'PERF_PARTY_ID', 'PERF_ACCOUNT_ID']:
            with self.subTest(missing=missing):
                self.env.update(PERF_PARTY_ID='fixture-party', PERF_ACCOUNT_ID='fixture-account')
                saved = self.env.pop(missing, None)
                result = self.run_helper('--check-config', '--required-fixtures', 'PERF_PARTY_ID PERF_ACCOUNT_ID')
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn('run=false', (self.root / 'outputs').read_text())
                self.assertIn('reason=', (self.root / 'outputs').read_text())
                self.assertFalse((self.root / 'docker-args.json').exists())
                if saved is not None:
                    self.env[missing] = saved

    def test_missing_fixture_produces_not_run_envelope_not_pass(self):
        self.env.pop('PERF_ACCOUNT_ID')
        result = self.run_helper('--check-config', '--required-fixtures', 'PERF_ACCOUNT_ID')
        self.assertEqual(result.returncode, 0, result.stderr)
        outputs = dict(line.split('=', 1) for line in (self.root / 'outputs').read_text().splitlines())
        self.assertEqual(outputs['run'], 'false')
        self.assertFalse((self.root / 'docker-args.json').exists())
        reject = next(step for step in self.workflow['jobs']['k6']['steps']
                      if step.get('name') == 'Require configured money-path target')
        self.assertEqual(reject['if'], "steps.target.outputs.run != 'true'")
        rejection = subprocess.run(['bash', '-c', reject['run']], cwd=self.root, env=self.env,
                                   capture_output=True, text=True, check=False)
        self.assertEqual(rejection.returncode, 1, rejection.stdout + rejection.stderr)
        reason = outputs['reason']
        result = subprocess.run(['python3', str(ROOT / '.github/scripts/collect-test-run-evidence.py'),
                                 '--service', str(self.root), '--component', 'openbank-account-service',
                                 '--performance-summary', str(self.root / 'summary.json'),
                                 '--performance-not-run-detail', reason, '--out', str(self.root / 'run.json')],
                                cwd=ROOT, env=self.env, capture_output=True, text=True, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        rows = json.loads((self.root / 'run.json').read_text())['specializedEvidence']
        self.assertEqual(next(row['state'] for row in rows if row['kind'] == 'performance'), 'not-run')

    def test_configured_fixture_names_reach_docker_without_printing_values(self):
        self.env.update(PERF_PARTY_ID='fixture-party', PERF_ACCOUNT_ID='fixture-account')
        result = self.run_helper('--required-fixtures', 'PERF_PARTY_ID PERF_ACCOUNT_ID', '--pass-env', 'PERF_CURRENCY')
        self.assertEqual(result.returncode, 0, result.stderr)
        args = json.loads((self.root / 'docker-args.json').read_text())
        names = [args[i + 1] for i, value in enumerate(args[:-1]) if value == '--env']
        self.assertTrue({'BASE_URL', 'PERF_READ_TOKEN', 'PERF_PARTY_ID', 'PERF_ACCOUNT_ID', 'PERF_CURRENCY'} <= set(names))
        for value in ['fixture-party', 'fixture-account', 'synthetic-only']:
            self.assertNotIn(value, result.stdout + result.stderr)

    def test_matrix_declares_all_required_seeded_fixture_names(self):
        expected = {'account': 'PERF_PARTY_ID PERF_ACCOUNT_ID', 'balance': 'PERF_ACCOUNT_ID',
                    'consent': 'PERF_PARTY_ID PERF_GRANTEE_ID', 'sca': 'PERF_PARTY_ID PERF_SCA_CHALLENGE_ID',
                    'sepa-instant': 'PERF_ACCOUNT_ID', 'transaction': 'PERF_ACCOUNT_ID'}
        job = self.workflow['jobs']['module-read-baselines']
        actual = {x['id']: x.get('fixtures', '') for x in job['strategy']['matrix']['include']}
        for key, fixtures in expected.items():
            self.assertEqual(actual[key], fixtures)
            for name in fixtures.split():
                self.assertIn(name, job['env'])


if __name__ == '__main__':
    unittest.main()
