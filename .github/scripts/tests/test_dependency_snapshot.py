# SPDX-License-Identifier: Apache-2.0
import copy
import json
import os
import sys
import tempfile
import unittest
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import dependency_snapshot as subject

SHA = '1' * 40
IDENTITY = {'version': 0, 'sha': SHA, 'ref': 'refs/heads/example',
                'job': {'id': '123', 'correlator': 'Dependency submission-submit'},
                'detector': {'name': 'GitHub Dependency Graph Gradle Plugin', 'version': '1.5.1',
                              'url': 'https://github.com/gradle/github-dependency-graph-gradle-plugin'}}


def snapshot():
    return dict(copy.deepcopy(IDENTITY), scanned='2026-09-16T00:00:00Z', manifests={
        'example': {'name': 'example', 'file': {'source_location': 'settings.gradle.kts'}, 'resolved': {
            'a': {'package_url': 'pkg:maven/example/a@1', 'relationship': 'direct', 'dependencies': ['b']},
            'b': {'package_url': 'pkg:maven/example/b@1', 'relationship': 'indirect', 'dependencies': []},
        }}})


class MergeTests(unittest.TestCase):
    def merge(self, parts):
        return subject.merge_snapshots(parts, ['one', 'two'], IDENTITY)

    def test_merge_preserves_edges_and_direct_relationship(self):
        a, b = snapshot(), snapshot()
        b['manifests']['example']['resolved']['b']['relationship'] = 'direct'
        merged = self.merge({'one': a, 'two': b})
        self.assertEqual(merged['manifests']['example']['resolved']['a']['dependencies'], ['b'])
        self.assertEqual(merged['manifests']['example']['resolved']['b']['relationship'], 'direct')
        self.assertEqual(a, snapshot(), 'merge mutated its source')

    def test_incomplete_or_duplicate_inventory(self):
        for parts in ({}, {'one': snapshot()}, {'one': snapshot(), 'two': snapshot(), 'three': snapshot()}):
            with self.subTest(parts=list(parts)), self.assertRaises(ValueError):
                self.merge(parts)
        with self.assertRaises(ValueError):
            subject.merge_snapshots({'one': snapshot()}, ['one', 'one'], IDENTITY)

    def test_wrong_identity(self):
        for key in subject.IDENTITY:
            part = snapshot()
            part[key] = 'wrong'
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.merge({'one': snapshot(), 'two': part})

    def test_unexpected_detector_is_rejected(self):
        for detector in ({'name': 'other', 'version': '1.5.1', 'url': IDENTITY['detector']['url']},
                         {'name': IDENTITY['detector']['name'], 'version': 'latest', 'url': IDENTITY['detector']['url']},
                         {'name': IDENTITY['detector']['name'], 'version': '1.5.1', 'url': 'https://example.invalid'}):
            part = snapshot()
            part['detector'] = detector
            with self.subTest(detector=detector), self.assertRaisesRegex(ValueError, 'detector'):
                self.merge({'one': part, 'two': snapshot()})

    def test_nested_identity_changes_are_rejected(self):
        mutations = (
            lambda part: part.update(version=1),
            lambda part: part.update(sha='2' * 40),
            lambda part: part.update(ref='refs/heads/other'),
            lambda part: part['job'].update(id='124'),
            lambda part: part['job'].update(correlator='other'),
            lambda part: part['detector'].update(version='1.5.0'),
            lambda part: part['detector'].update(version='1.5.2'),
            # The GitHub snapshot schema has no repository field. Repository targeting
            # belongs to the caller's API endpoint, not a self-declared payload field.
            lambda part: part.update(repository='other/repository'),
        )
        for mutate in mutations:
            part = snapshot()
            mutate(part)
            with self.subTest(mutation=mutations.index(mutate)), self.assertRaises(ValueError):
                self.merge({'one': snapshot(), 'two': part})

    def test_explicit_historical_detector_identity_is_preserved(self):
        historical_identity = copy.deepcopy(IDENTITY)
        historical_identity['detector']['version'] = '1.5.0'
        historical = snapshot()
        historical['detector']['version'] = '1.5.0'
        result = subject.merge_snapshots({'one': historical}, ['one'], historical_identity)
        self.assertEqual(result['detector']['version'], '1.5.0')
        with self.assertRaises(ValueError):
            subject.merge_snapshots({'one': historical}, ['one'], IDENTITY)

    def test_conflicting_package_or_manifest(self):
        part = snapshot()
        part['manifests']['example']['resolved']['a']['package_url'] = 'pkg:maven/different/a@1'
        with self.assertRaises(ValueError):
            self.merge({'one': snapshot(), 'two': part})
        part = snapshot()
        part['manifests']['example']['file']['source_location'] = 'different.gradle'
        with self.assertRaises(ValueError):
            self.merge({'one': snapshot(), 'two': part})

    def test_dangling_edge_and_malformed_schema(self):
        for change in ('dangling', 'edges', 'scope', 'relationship', 'empty'):
            part = snapshot()
            node = part['manifests']['example']['resolved']['a']
            if change == 'dangling':
                node['dependencies'] = ['missing']
            elif change == 'edges':
                node['dependencies'] = 'b'
            elif change == 'empty':
                part['manifests'] = {}
            else:
                node[change] = 'invalid'
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.merge({'one': snapshot(), 'two': part})

    def test_duplicate_json_fields_are_rejected(self):
        with tempfile.NamedTemporaryFile(mode='w') as stream:
            stream.write('{"sha":"first","sha":"second"}')
            stream.flush()
            with self.assertRaises(ValueError):
                subject.load_snapshot(stream.name)


class RunnerTests(unittest.TestCase):
    def test_serial_shards_obey_total_resolution_budget(self):
        self.assertEqual(subject.shard_timeout(1200, 0, 240), 240)
        self.assertEqual(subject.shard_timeout(1200, 1195, 180), 5)
        with self.assertRaisesRegex(RuntimeError, '20-minute budget'):
            subject.shard_timeout(1200, 1200, 180)

    def run_case(self, case):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for i in range(17):
                module = root / f'openbank-test-{i}'
                module.mkdir()
                (module / 'build.gradle.kts').write_text('')
            output = root / 'output'
            env = dict(os.environ, GITHUB_DEPENDENCY_GRAPH_SHA=SHA,
                       GITHUB_DEPENDENCY_GRAPH_REF=IDENTITY['ref'],
                       GITHUB_REF='refs/pull/123/merge', GITHUB_HEAD_REF='example',
                       GITHUB_DEPENDENCY_GRAPH_JOB_ID='123',
                       GITHUB_DEPENDENCY_GRAPH_JOB_CORRELATOR=IDENTITY['job']['correlator'],
                       GITHUB_DEPENDENCY_GRAPH_WORKSPACE=str(root),
                       DEPENDENCY_GRAPH_EXCLUDE_CONFIGURATIONS='^(detachedConfiguration.*|classpath|quarkusDev.*)$',
                       DEPENDENCY_GRAPH_PLUGIN_VERSION='1.5.1')
            for key in ('DEPENDENCY_GRAPH_INCLUDE_PROJECTS', 'DEPENDENCY_GRAPH_EXCLUDE_PROJECTS',
                        'DEPENDENCY_GRAPH_INCLUDE_CONFIGURATIONS'):
                env.pop(key, None)
            if case == 'wrong-checkout':
                env['GITHUB_DEPENDENCY_GRAPH_SHA'] = '2' * 40
            if case == 'filtered':
                env['DEPENDENCY_GRAPH_INCLUDE_PROJECTS'] = ':only-one'
            if case == 'merge-ref':
                env['GITHUB_DEPENDENCY_GRAPH_REF'] = env['GITHUB_REF']
            if case == 'unpinned-plugin':
                env.pop('DEPENDENCY_GRAPH_PLUGIN_VERSION')
            if case == 'garbage-plugin-pin':
                env['DEPENDENCY_GRAPH_PLUGIN_VERSION'] = 'latest'
            calls = []

            timeouts = []

            def execute(command, repo, child_env, logfile, timeout=180):
                calls.append(command)
                timeouts.append(timeout)
                if case == 'second-fails' and len(calls) == 2:
                    raise RuntimeError('producer failed')
                coverage = Path(child_env['DEPENDENCY_GRAPH_COVERAGE_DIR'])
                tasks = [arg for arg in command if arg.endswith(':OpenBankResolveDependencyGraph')]
                for index, task in enumerate(tasks):
                    if case == 'missing-receipt' and index == 0:
                        continue
                    project = task.removesuffix(':OpenBankResolveDependencyGraph') or ':'
                    receipt = {'version': 1, 'sha': SHA, 'project': project, 'configurations': ['runtimeClasspath']}
                    if case == 'wrong-receipt':
                        receipt['sha'] = '2' * 40
                    (coverage / f'{index}.json').write_text(json.dumps(receipt))
                reports = Path(child_env['DEPENDENCY_GRAPH_REPORT_DIR'])
                part = snapshot()
                if case == 'mixed-detector' and len(calls) == 2:
                    part['detector']['version'] = '1.5.0'
                if case == 'wrong-snapshot':
                    part['sha'] = '2' * 40
                if case == 'wrong-detector':
                    part['detector']['version'] = 'unexpected'
                (reports / 'snapshot.json').write_text(json.dumps(part))
                if case == 'duplicate-snapshot':
                    (reports / 'other.json').write_text(json.dumps(part))

            clock = (patch('time.monotonic', side_effect=[0, 0, 0, 0, 1190, 1190, 1190])
                     if case == 'budget-truncated' else
                     patch('time.monotonic', side_effect=[0, 0, 0, 0, 1200, 1200])
                     if case == 'budget-expired' else nullcontext())
            with patch.object(subject, 'run_bounded', side_effect=execute), \
                    patch('subprocess.check_output', return_value=SHA+'\n'), clock:
                if case in ('success', 'budget-truncated'):
                    result = subject.generate(root, output, env)
                    self.assertEqual(result['sha'], SHA)
                    self.assertEqual(len(calls), 2)
                    self.assertEqual([sum(arg.endswith(':OpenBankResolveDependencyGraph')
                                              for arg in command) for command in calls], [17, 1])
                    self.assertCountEqual(
                        [arg for command in calls for arg in command
                         if arg.endswith(':OpenBankResolveDependencyGraph')],
                        [':OpenBankResolveDependencyGraph',
                         *(f':openbank-test-{i}:OpenBankResolveDependencyGraph' for i in range(17))],
                    )
                    self.assertEqual(timeouts, [600, 10] if case == 'budget-truncated' else [600, 300])
                    self.assertTrue((output / 'merged.json').is_file())
                    self.assertTrue(all('--continue' not in cmd for cmd in calls))
                    self.assertTrue(all('--stacktrace' in cmd for cmd in calls))
                    # Jandex 2.3.0 shares an unsynchronized Banner project list across
                    # projects; parallel application has failed twice on main.
                    self.assertTrue(all('--max-workers=1' in cmd for cmd in calls))
                    self.assertTrue(all('--configure-on-demand' in cmd for cmd in calls))
                    self.assertTrue(all('--no-configure-on-demand' not in cmd for cmd in calls))
                else:
                    with self.assertRaises((ValueError, RuntimeError)):
                        subject.generate(root, output, env)
                    self.assertFalse((output / 'merged.json').exists())
                    if case in ('unpinned-plugin', 'garbage-plugin-pin'):
                        # The pin guard must fire BEFORE any Gradle resolution; otherwise the
                        # later shard-identity check would raise too and the case is vacuous.
                        self.assertEqual(calls, [], 'refuse an unpinned plugin before resolving anything')
                    if case in ('wrong-snapshot', 'wrong-detector'):
                        self.assertEqual(len(calls), 1, 'reject the first bad shard before resolving the fleet')
                    if case == 'budget-expired':
                        self.assertEqual(len(calls), 1)
                        self.assertEqual(timeouts, [600])

    def test_real_failed_process_is_not_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaisesRegex(RuntimeError, r'failed \(7\)'):
                subject.run_bounded([sys.executable, '-c', 'raise SystemExit(7)'],
                                    root, os.environ, root / 'failed.log')

    def test_real_timeout_stops_owned_process(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with self.assertRaisesRegex(RuntimeError, 'timed out'):
                subject.run_bounded([sys.executable, '-c', 'import time; time.sleep(60)'],
                                    root, os.environ, root / 'timeout.log', timeout=0.05)

    def test_complete_generation(self):
        self.run_case('success')

    def test_serial_shards_share_one_deadline(self):
        self.run_case('budget-truncated')
        self.run_case('budget-expired')

    def test_failed_or_incomplete_generation_never_publishes_candidate(self):
        for case in ('second-fails', 'wrong-checkout', 'filtered', 'missing-receipt',
                     'wrong-receipt', 'wrong-snapshot', 'wrong-detector',
                     'duplicate-snapshot', 'merge-ref', 'mixed-detector',
                     'unpinned-plugin', 'garbage-plugin-pin'):
            with self.subTest(case=case):
                self.run_case(case)

    def test_workflow_only_submits_after_generator(self):
        source = (Path(__file__).resolve().parents[2] / 'workflows/dependency-submission.yml').read_text()
        self.assertIn('dependency-graph: generate\n', source)
        self.assertNotIn('dependency-graph: generate-and-submit', source)
        self.assertIn('ref: ${{ github.event.pull_request.head.sha || github.sha }}', source)
        self.assertIn("GITHUB_DEPENDENCY_GRAPH_REF: ${{ github.head_ref && format('refs/heads/{0}', github.head_ref) || github.ref }}", source)
        self.assertLess(source.index('name: Resolve and validate fleet'), source.index('name: Submit complete fleet'))
        submission = source.split('name: Submit complete fleet snapshot', 1)[1].split('\n      - name:', 1)[0]
        self.assertNotIn('always()', submission)
        self.assertNotIn('continue-on-error', submission)
        self.assertIn('/merged.json', submission)

    def test_workflow_pins_the_plugin_version_the_tests_expect(self):
        # The pin lives in the workflow; setup-gradle's init script and the generator both read
        # it. Drift between the pin and the fixture identity would make these tests vacuous.
        source = (Path(__file__).resolve().parents[2] / 'workflows/dependency-submission.yml').read_text()
        import re as _re
        pins = _re.findall(r'^\s+DEPENDENCY_GRAPH_PLUGIN_VERSION: "([0-9.]+)"$', source, _re.M)
        self.assertEqual(pins, [IDENTITY['detector']['version']])

    def test_configuration_exclusion_drops_dev_mode_but_keeps_shipped_classpaths(self):
        # The exclusion must remove only non-shipped surface. Shipped and test classpaths
        # staying IN the graph is the negative case that keeps this filter from hiding CVEs.
        import re as _re
        source = (Path(__file__).resolve().parents[2] / 'workflows/dependency-submission.yml').read_text()
        values = _re.findall(r"^\s+dependency-graph-exclude-configurations: '([^']+)'$", source, _re.M)
        self.assertEqual(len(values), 1)
        pattern = _re.compile(values[0])
        for excluded in ('detachedConfiguration11', 'classpath',
                         'quarkusDevRuntimeClasspathConfiguration',
                         'quarkusDevRuntimeClasspathConfigurationDeployment'):
            self.assertTrue(pattern.fullmatch(excluded), excluded)
        for kept in ('runtimeClasspath', 'compileClasspath', 'testRuntimeClasspath',
                     'testCompileClasspath', 'integrationTestRuntimeClasspath',
                     'quarkusProdRuntimeClasspathConfiguration',
                     'quarkusProdRuntimeClasspathConfigurationDeployment'):
            self.assertIsNone(pattern.fullmatch(kept), kept)


if __name__ == '__main__':
    unittest.main()
