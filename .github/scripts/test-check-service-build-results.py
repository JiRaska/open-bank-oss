#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Offline result, partial-rerun and generated-capacity controls; no runner execution."""
import copy
import importlib.util
import json
import shutil
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from typing import ClassVar

SPEC = importlib.util.spec_from_file_location('results', Path(__file__).with_name('check-service-build-results.py'))
results = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(results)
graph = results.service_jobs
MODULES = ['openbank-a', 'openbank-b']


def fixture(selected=None, event='pull_request', ref='refs/pull/1/merge', modules=None):
    modules = MODULES if modules is None else modules
    selected = modules if selected is None else selected
    lane = 'pr' if event == 'pull_request' else 'other'
    needs = {'changes': {'result': 'success', 'outputs': {
        'any': 'true' if selected else 'false', 'renderer-changed': 'false'}},
        'renderer-tests': {'result': 'skipped'}}
    for branch in (lane,):
        for module in modules:
            active = branch == lane and module in selected
            key = graph.job_id(module, branch)
            def record(child, enabled):
                return {
                    'result': 'success' if enabled else 'skipped',
                    'outputs': {'platform_results': json.dumps({
                        child: {'result': 'success', 'outputs': {}},
                    })} if enabled else {},
                }
            needs[key] = record('build', active)
            if lane == 'other':
                contract_active = active and event in {'push', 'workflow_dispatch'} and ref == 'refs/heads/main'
                needs[f'contract_{key}'] = record('contract', contract_active)
    return needs


def change_result(needs, module, lane, job, value):
    outputs = needs[graph.job_id(module, lane)]['outputs']
    body = json.loads(outputs['platform_results'])
    body[job]['result'] = value
    outputs['platform_results'] = json.dumps(body)


class ResultsTest(unittest.TestCase):
    def check(self, needs, selected=None, event='pull_request', ref='refs/pull/1/merge'):
        return results.verify(MODULES if selected is None else selected, needs, event, ref, MODULES)

    def test_renderer_changed_scope_requires_successful_direct_result(self):
        for value in ['success', 'failure', 'cancelled', 'skipped', '', None]:
            with self.subTest(value=value):
                needs = fixture()
                needs['changes']['outputs']['renderer-changed'] = 'true'
                needs['renderer-tests']['result'] = value
                self.assertEqual(bool(self.check(needs)), value != 'success')
        needs = fixture()
        needs['changes']['outputs']['renderer-changed'] = 'true'
        del needs['renderer-tests']
        self.assertTrue(self.check(needs))

    def test_renderer_scope_and_unselected_result_fail_closed(self):
        for value in ['success', 'failure', 'cancelled', '', None]:
            needs = fixture()
            needs['renderer-tests']['result'] = value
            self.assertTrue(self.check(needs))
        needs = fixture()
        del needs['renderer-tests']
        self.assertTrue(self.check(needs))
        for value in ['True', '', None, True, 1, [], {}]:
            needs = fixture()
            needs['changes']['outputs']['renderer-changed'] = value
            self.assertTrue(self.check(needs))
        needs = fixture()
        del needs['changes']['outputs']['renderer-changed']
        self.assertTrue(self.check(needs))

    def test_cancelled_before_runner_rejects_even_when_wrapper_says_success(self):
        needs = fixture()
        change_result(needs, MODULES[0], 'pr', 'build', 'cancelled')
        self.assertTrue(self.check(needs))

    def test_missing_output_never_uses_old_success_artifact(self):
        needs = fixture()
        needs[graph.job_id(MODULES[0], 'pr')]['outputs'] = {}
        self.assertTrue(self.check(needs))

    def test_all_non_success_selected_results_reject(self):
        for value in ['failure', 'cancelled', 'skipped', '', None]:
            for field in ['wrapper', 'build']:
                with self.subTest(value=value, field=field):
                    needs = fixture()
                    record = needs[graph.job_id(MODULES[0], 'pr')]
                    if field == 'wrapper':
                        record['result'] = value
                    else:
                        change_result(needs, MODULES[0], 'pr', 'build', value)
                    self.assertTrue(self.check(needs))

    def test_missing_foreign_and_malformed_rosters_reject(self):
        needs = fixture()
        del needs[graph.job_id(MODULES[0], 'pr')]
        self.assertTrue(self.check(needs))
        needs = fixture()
        needs['build_pr_foreign'] = {'result': 'success'}
        self.assertTrue(self.check(needs))
        self.assertTrue(self.check([]))

    def test_invalid_selected_scope_rejects(self):
        for selected in ['a', ['openbank-foreign'], [MODULES[0], MODULES[0]], [{}]]:
            self.assertTrue(self.check(fixture(), selected))
        needs = fixture()
        needs['changes']['outputs']['any'] = 'false'
        self.assertTrue(self.check(needs))
        needs['changes']['result'] = 'failure'
        self.assertTrue(self.check(needs))

    def test_empty_valid_scope_passes_but_selected_skip_does_not(self):
        self.assertEqual(self.check(fixture([]), []), [])
        self.assertTrue(self.check(fixture([])))

    def test_exact_results_pass(self):
        self.assertEqual(self.check(fixture()), [])

    def test_partial_rerun_carries_forward_authoritative_success(self):
        # GitHub's needs context resolves both carried-forward and retried direct results.
        # No attempt-number filter rejects the valid carried-forward dependency.
        old = fixture()
        retried = copy.deepcopy(old)
        retried[graph.job_id(MODULES[1], 'pr')] = fixture()[graph.job_id(MODULES[1], 'pr')]
        self.assertEqual(self.check(retried), [])
        retried[graph.job_id(MODULES[1], 'pr')]['result'] = 'cancelled'
        self.assertTrue(self.check(retried))

    def test_main_contract_required_and_other_events_keep_skip(self):
        for event, ref, required in [('push', 'refs/heads/main', True),
                                     ('workflow_dispatch', 'refs/heads/main', True),
                                     ('schedule', 'refs/heads/main', False),
                                     ('workflow_dispatch', 'refs/heads/feature', False)]:
            needs = fixture(event=event, ref=ref)
            self.assertEqual(self.check(needs, event=event, ref=ref), [])
            needs[f"contract_{graph.job_id(MODULES[0], 'other')}"]['result'] = 'skipped' if required else 'success'
            self.assertTrue(self.check(needs, event=event, ref=ref))

    def test_inactive_branch_and_unselected_callers_must_skip(self):
        needs = fixture([MODULES[0]])
        self.assertEqual(self.check(needs, [MODULES[0]]), [])
        needs[graph.job_id(MODULES[1], 'pr')]['result'] = 'success'
        self.assertTrue(self.check(needs, [MODULES[0]]))
        # The other lane lives in the other workflow file: its callers are foreign to this run.
        needs = fixture()
        needs[graph.job_id(MODULES[0], 'other')] = {'result': 'skipped', 'outputs': {}}
        self.assertTrue(self.check(needs))

    def test_duplicate_json_fails_closed(self):
        with self.assertRaises(ValueError):
            json.loads('{"result":"failure","result":"success"}', object_pairs_hook=results.unique_object)

    def test_each_lane_requires_its_exact_native_child_roster(self):
        for event, ref, lane in [('pull_request', 'refs/pull/1/merge', 'pr'),
                                 ('push', 'refs/heads/main', 'other')]:
            with self.subTest(event=event):
                needs = fixture(event=event, ref=ref)
                record = needs[graph.job_id(MODULES[0], lane)]
                body = json.loads(record['outputs']['platform_results'])
                self.assertEqual(set(body), {'build'})
                body['build'] = {}
                record['outputs']['platform_results'] = json.dumps(body)
                self.assertTrue(self.check(needs, event=event, ref=ref))
                body.pop('build')
                record['outputs']['platform_results'] = json.dumps(body)
                self.assertTrue(self.check(needs, event=event, ref=ref))
        needs = fixture()
        record = needs[graph.job_id(MODULES[0], 'pr')]
        body = json.loads(record['outputs']['platform_results'])
        body['contract'] = {'result': 'skipped', 'outputs': {}}
        record['outputs']['platform_results'] = json.dumps(body)
        self.assertTrue(self.check(needs))

    def test_unknown_event_rejects(self):
        self.assertTrue(self.check(fixture(), event='unknown'))

    def test_negative_control_detects_removed_build_result_check(self):
        text = Path(results.__file__).read_text().replace("if jobs != {child: {'result': 'success', 'outputs': {}}}:", 'if False:')
        self.assertNotEqual(text, Path(results.__file__).read_text())
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'mutant.py'
            path.write_text(text)
            shutil.copyfile(graph.__file__, Path(tmp) / 'generate-service-ci-jobs.py')
            spec = importlib.util.spec_from_file_location('mutant', path)
            mutant = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mutant)
            needs = fixture()
            change_result(needs, MODULES[0], 'pr', 'build', 'cancelled')
            self.assertEqual(mutant.verify(MODULES, needs, 'pull_request', 'refs/pull/1/merge', MODULES), [])
            self.assertTrue(self.check(needs))

    def test_platform_schema_rejects_unknown_jobs_states_and_child_outputs(self):
        for mutation in ['foreign-job', 'private-output', 'unknown-state', 'duplicate-json', 'not-object']:
            needs = fixture()
            outputs = needs[graph.job_id(MODULES[0], 'pr')]['outputs']
            jobs = json.loads(outputs['platform_results'])
            if mutation == 'foreign-job':
                jobs['foreign'] = {'result': 'success', 'outputs': {}}
            elif mutation == 'private-output':
                jobs['build']['outputs'] = {'private': 'canary-must-not-log'}
            elif mutation == 'unknown-state':
                jobs['build']['result'] = 'unknown'
            outputs['platform_results'] = json.dumps(jobs)
            if mutation == 'duplicate-json':
                outputs['platform_results'] = '{"build":{},"build":{}}'
            elif mutation == 'not-object':
                outputs['platform_results'] = '[]'
            self.assertTrue(self.check(needs))


class RendererSelectionTest(unittest.TestCase):
    def test_renderer_source_dependency_test_and_proof_paths_select(self):
        for event in ['pull_request', 'push']:
            for path in ['openbank-document-renderer/app.py',
                         'openbank-document-renderer/requirements.in',
                         'openbank-document-renderer/requirements.txt',
                         'openbank-document-renderer/Dockerfile',
                         'openbank-document-renderer/tests/test_app.py',
                         'openbank-document-renderer/tests/test_woff2.py',
                         *results.RENDERER_PROOF_PATHS]:
                self.assertTrue(results.renderer_selected([path], event), (event, path))

    def test_unrelated_paths_do_not_select(self):
        for paths in [[], ['docs/guide.md'], ['openbank-document-service/src/main/App.kt'],
                      ['openbank-document-renderer-notes.md'],
                      ['.github/scripts/check-service-build-results.py.backup']]:
            self.assertFalse(results.renderer_selected(paths, 'pull_request'), paths)

    def test_scheduled_and_manual_runs_always_select(self):
        for event in ['schedule', 'workflow_dispatch']:
            self.assertTrue(results.renderer_selected([], event))
            self.assertTrue(results.renderer_selected(['docs/guide.md'], event))

    def test_unknown_event_and_malformed_inventory_reject(self):
        with self.assertRaises(ValueError):
            results.renderer_selected([], 'unknown')
        for paths in ['openbank-document-renderer/app.py', [None], [''],
                      ['/openbank-document-renderer/app.py'], ['a/../app.py'],
                      ['a//app.py'], ['a/\x00app.py']]:
            with self.subTest(paths=paths), self.assertRaises(ValueError):
                results.renderer_selected(paths, 'pull_request')

    def test_cli_selection_and_missing_environment(self):
        import os
        import subprocess
        import sys
        env = dict(os.environ, FILES='openbank-document-renderer/tests/test_woff2.py',
                   GITHUB_EVENT_NAME='pull_request')
        command = [sys.executable, results.__file__, '--select-renderer']
        selected = subprocess.run(command, env=env, capture_output=True, text=True, check=False)
        self.assertEqual(selected.returncode, 0, selected.stderr)
        self.assertEqual(selected.stdout, 'renderer-changed=true\n')
        env['FILES'] = 'docs/guide.md'
        unselected = subprocess.run(command, env=env, capture_output=True, text=True, check=False)
        self.assertEqual(unselected.returncode, 0, unselected.stderr)
        self.assertEqual(unselected.stdout, 'renderer-changed=false\n')
        del env['FILES']
        missing = subprocess.run(command, env=env, capture_output=True, text=True, check=False)
        self.assertNotEqual(missing.returncode, 0)
        self.assertNotIn('renderer-changed=', missing.stdout)


class GraphTest(unittest.TestCase):
    def test_required_graph_includes_direct_renderer_result(self):
        import yaml
        needs = yaml.safe_load(graph.needs_block(MODULES))['needs']
        self.assertIn('renderer-tests', needs)
        self.assertEqual(needs.count('renderer-tests'), 1)

    def test_inactive_names_do_not_classify_small_scope_as_full_fleet(self):
        spec = importlib.util.spec_from_file_location('updater', graph.ROOT / '.github/scripts/auto-update-armed-prs.py')
        updater = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(updater)
        modules = graph.inventory(graph.ROOT)
        checks = {f'Not selected (pr, {module})': 'skipped' for module in modules[1:]}
        checks[f'build ({modules[0]}) / {modules[0]} (build)'] = 'success'
        self.assertEqual(updater.classify(checks, 20), ('small', False))
        unsafe = {f'build ({module})': 'skipped' for module in modules}
        self.assertEqual(updater.classify(unsafe, 20), ('full-fleet', False))

    def test_callee_output_guard_rejects_sensitive_child_output(self):
        graph.validate_callee(graph.ROOT)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / graph.CANONICAL_CALLEE
            path.parent.mkdir(parents=True)
            import yaml
            document = yaml.safe_load((graph.ROOT / graph.CANONICAL_CALLEE).read_text())
            document['jobs']['build']['outputs'] = {'sensitive': '${{ steps.x.outputs.value }}'}
            path.write_text(yaml.safe_dump(document))
            with self.assertRaises(ValueError):
                graph.validate_callee(root)

    def test_new_module_rejects_old_roster_until_canonical_regeneration(self):
        import yaml
        modules = graph.inventory(graph.ROOT)
        self.assertIn('openbank-products', modules)
        previous = [module for module in modules if module != 'openbank-products']
        old_needs = fixture(selected=['openbank-libs'], modules=previous)
        findings = results.verify(['openbank-libs'], old_needs,
                                  'pull_request', 'refs/pull/1/merge', modules)
        self.assertTrue(findings)
        self.assertIn('build_pr_openbank_products', str(findings))
        push_findings = results.verify(['openbank-libs'], fixture(selected=['openbank-libs'], modules=previous,
                                                                  event='push', ref='refs/heads/main'),
                                       'push', 'refs/heads/main', modules)
        self.assertIn('build_other_openbank_products', str(push_findings))
        source = (graph.ROOT / graph.WORKFLOW).read_text()
        old_graph = graph.generated(source, previous)
        regenerated = graph.generated(old_graph, modules)
        self.assertNotEqual(graph.pr_workflow_source(source, previous), graph.pr_workflow_source(source, modules))
        self.assertNotEqual(old_graph, regenerated)
        self.assertEqual(graph.generated(regenerated, modules), regenerated)
        callers = yaml.safe_load(graph.caller_block(modules))
        self.assertEqual(len(callers), 4 * len(modules) + 2 * len(graph.LANES))
        for lane in graph.LANES:
            self.assertIn(graph.job_id('openbank-products', lane), callers)
        self.assertEqual(results.verify(['openbank-libs'],
                                       fixture(selected=['openbank-libs'], modules=modules),
                                       'pull_request', 'refs/pull/1/merge', modules), [])

    def test_finite_caller_permissions_match_reviewed_baseline(self):
        import yaml
        spec = importlib.util.spec_from_file_location(
            'supply_chain', Path(__file__).with_name('check-workflow-supply-chain.py'))
        policy = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(policy)
        modules = graph.inventory(graph.ROOT)
        jobs = yaml.safe_load(graph.caller_block(modules))
        for key, job in jobs.items():
            if key.startswith('coverage_plan_'):
                self.assertEqual(job['permissions'], {'actions': 'read'})
            elif key.startswith('codecov_'):
                self.assertEqual(job['permissions'], {'contents': 'read', 'actions': 'read'})
            elif key.startswith(('publish_', 'contract_')):
                self.assertEqual(job['permissions'], {'contents': 'read', 'id-token': 'write'})
            else:
                self.assertEqual(job['permissions'], {'contents': 'read', 'actions': 'read', 'id-token': 'write'})
        files = {'pr': 'services-ci-pr.yml', 'other': 'services-ci.yml'}
        self.assertEqual({lane: str(path.name) for lane, path in graph.WORKFLOWS.items()}, files)
        expected = {line for line in policy.WRITE_BASELINE.read_text().splitlines()
                    if any(line.startswith(f'{name}|job:build') for name in files.values())
                    or line.startswith(('services-ci.yml|job:publish_build_other_', 'services-ci.yml|job:contract_build_other_'))}
        def grants(callers):
            found = set()
            for lane, name in files.items():
                found |= policy.write_grants(name, {'jobs': {k: v for k, v in callers.items()
                                                             if k.startswith(f'build_{lane}_')
                                                             or (lane == 'other' and k.startswith(('publish_build_other_', 'contract_build_other_')))}})
            return found
        actual = grants(jobs)
        self.assertEqual(len(expected), 4 * len(modules))
        self.assertEqual(policy.grant_drift(actual, expected), [])
        unexpected = 'services-ci.yml|job:foreign|id-token'
        self.assertEqual(policy.grant_drift(actual | {unexpected}, expected),
                         [f'unexpected workflow write grant: {unexpected}'])
        removed = min(actual)
        self.assertEqual(policy.grant_drift(actual - {removed}, expected),
                         [f'stale workflow write baseline entry: {removed}'])
        expanded = yaml.safe_load(graph.caller_block(modules + ['openbank-zz-fixture']))
        new_grants = grants(expanded)
        self.assertEqual(len(policy.grant_drift(new_grants, expected)), 4)
        changed = copy.deepcopy(jobs)
        changed[next(iter(changed))]['permissions']['contents'] = 'write'
        self.assertEqual(len(policy.grant_drift(
            grants(changed), expected)), 1)

    def test_exact_pr_projection_and_forbidden_drift(self):
        import yaml
        graph.validate_callee(graph.ROOT)
        full_path = graph.ROOT / graph.CANONICAL_CALLEE
        pr_path = graph.ROOT / graph.CALLEES['pr']
        full = yaml.safe_load(full_path.read_text())
        projected = yaml.safe_load(pr_path.read_text())
        self.assertEqual(set(projected['jobs']), {'build'})
        self.assertEqual(projected['jobs']['build'], full['jobs']['build'])
        self.assertEqual(projected.get('on', projected.get(True)), full.get('on', full.get(True)))
        self.assertEqual(projected['permissions'], full['permissions'])
        for mutation in ['timeout', 'runner', 'permissions', 'steps', 'extra-job', 'output']:
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                directory = root / '.github/workflows'
                directory.mkdir(parents=True)
                (root / graph.CANONICAL_CALLEE).write_text(full_path.read_text())
                for path in (graph.EVIDENCE_CALLEE, graph.CALLEES['other'], '.github/workflows/_service-ci-contract.yml'):
                    (root / path).write_bytes((graph.ROOT / path).read_bytes())
                candidate = copy.deepcopy(projected)
                build = candidate['jobs']['build']
                if mutation == 'timeout':
                    build['timeout-minutes'] = 1
                elif mutation == 'runner':
                    build['runs-on'] = 'untrusted-runner'
                elif mutation == 'permissions':
                    build['permissions']['id-token'] = 'write'
                elif mutation == 'steps':
                    build['steps'].pop()
                elif mutation == 'extra-job':
                    candidate['jobs']['foreign'] = {'runs-on': 'ubuntu-latest'}
                else:
                    trigger = candidate.get('on', candidate.get(True))
                    trigger['workflow_call']['outputs']['platform_results']['value'] = 'success'
                (root / graph.CALLEES['pr']).write_text(yaml.safe_dump(candidate))
                with self.assertRaises(ValueError):
                    graph.validate_callee(root)

    def test_contract_caller_overrides_implicit_success_and_fails_closed(self):
        import ast
        import yaml
        module = MODULES[0]
        source = graph.job_id(module, 'other')
        callers = yaml.safe_load(graph.caller_block(MODULES))
        caller = callers[f'contract_{source}']
        self.assertEqual(caller['needs'], [source, 'changes'])
        condition = caller['if']
        self.assertIn('!cancelled()', condition)
        self.assertIn("needs.changes.result == 'success'", condition)
        self.assertIn(f"needs.{source}.result == 'success'", condition)

        expression = condition.removeprefix('${{ ').removesuffix(' }}')
        for original, replacement in {
            '!cancelled()': 'not_cancelled',
            'github.event_name': 'event_name',
            'github.ref': 'ref',
            'needs.changes.result': 'changes_result',
            f'needs.{source}.result': 'build_result',
            '&&': 'and',
            '||': 'or',
        }.items():
            expression = expression.replace(original, replacement)
        tree = ast.parse(expression, mode='eval')
        allowed = (ast.Expression, ast.BoolOp, ast.And, ast.Or, ast.Compare, ast.Eq,
                   ast.Name, ast.Load, ast.Constant)
        self.assertTrue(all(isinstance(node, allowed) for node in ast.walk(tree)))

        def permits(event='push', ref='refs/heads/main', changes='success', build='success', cancelled=False):
            variables = {'event_name': event, 'ref': ref, 'changes_result': changes,
                         'build_result': build, 'not_cancelled': not cancelled}
            return bool(eval(compile(tree, '<caller-if>', 'eval'), {'__builtins__': {}}, variables))

        self.assertTrue(permits())
        self.assertTrue(permits(event='workflow_dispatch'))
        for build in ['skipped', 'failure', 'cancelled']:
            self.assertFalse(permits(build=build))
        for changes in ['skipped', 'failure', 'cancelled']:
            self.assertFalse(permits(changes=changes))
        self.assertFalse(permits(cancelled=True))
        self.assertFalse(permits(event='schedule'))
        self.assertFalse(permits(ref='refs/heads/feature'))

    def test_full_canonical_inventory(self):
        modules = graph.inventory(graph.ROOT)
        self.assertEqual(results.verify(modules, fixture(modules=modules), 'pull_request', 'refs/pull/1/merge', modules), [])

    def test_generator_new_module_and_repeat_controls(self):
        self.assertEqual(graph.self_test(), 0)

    def test_fixed_lane_graph_preserves_caps_and_status_overrides(self):
        import yaml
        modules = graph.inventory(graph.ROOT)
        jobs = yaml.safe_load(graph.caller_block(modules))
        self.assertEqual(len(jobs), 4 * len(modules) + 2 * len(graph.LANES))
        for module in modules:
            build = graph.job_id(module, 'other')
            evidence = jobs['publish_' + build]
            self.assertEqual(evidence['needs'], [build, 'changes'])
            self.assertEqual(evidence['with'], {'service': module})
            self.assertEqual(evidence['uses'], './' + graph.EVIDENCE_CALLEE)
            self.assertIn("github.event_name == 'push'", evidence['if'])
            self.assertIn("github.ref == 'refs/heads/main'", evidence['if'])
            self.assertIn(f"needs.{build}.result != 'skipped'", evidence['if'])
        for branch, width in graph.LANES.items():
            for i, module in enumerate(modules):
                job = jobs[graph.job_id(module, branch)]
                self.assertIn('!cancelled()', job['if'])
                self.assertEqual(job['with']['service'], module)
                expected_callee = graph.CALLEES[branch]
                self.assertEqual(job['uses'], './' + expected_callee)
                self.assertEqual(job['needs'][:2], ['changes', 'publication-ready'])
                self.assertLessEqual(len(job['needs']), 4)
                if branch == 'other':
                    expected = [graph.job_id(modules[i-width], branch)] if i >= width else []
                    self.assertEqual(job['needs'][2:], expected + [f'contract_{k}' for k in expected])
                self.assertIn("|| 'Not selected (", job['name'])
                self.assertNotIn('strategy', job)
            # Reconstruct the actual emitted paths. No fork, cycle, orphan or
            # cross-lane dependency may slip through regardless of timing weights.
            ids = {graph.job_id(module, branch) for module in modules}
            roots = []
            successor = {}
            for caller in ids:
                deps = jobs[caller]['needs'][2:]
                if deps:
                    self.assertIn(deps[0], ids)
                    self.assertNotIn(deps[0], successor)
                    successor[deps[0]] = caller
                else:
                    roots.append(caller)
            self.assertEqual(len(roots), min(width, len(modules)))
            visited = set()
            for caller in roots:
                while caller is not None:
                    self.assertNotIn(caller, visited)
                    visited.add(caller)
                    caller = successor.get(caller)
            self.assertEqual(visited, ids)

    def test_pr_assigns_long_builds_first_and_new_modules_by_median(self):
        weights = {'a': 10, 'b': 6, 'c': 4, 'd': 2}
        expected = {'a': None, 'b': None, 'new': 'b', 'c': 'a', 'd': 'new'}
        for modules in (list(expected), list(reversed(expected))):
            self.assertEqual(graph.pr_predecessors(modules, 2, weights), expected)
        self.assertEqual(graph.pr_predecessors(['c', 'b', 'a'], 2, {'old': 1}),
                         {'a': None, 'b': None, 'c': 'a'})



@contextmanager
def preserve_fixture_outputs(*names):
    saved = {}
    for name in names:
        path = Path(name)
        if path.is_symlink():
            raise AssertionError('fixture output must not be a symlink')
        saved[path] = (path.read_bytes(), path.stat().st_mode) if path.exists() else None
    try:
        yield
    finally:
        for path, previous in saved.items():
            if previous is None:
                path.unlink(missing_ok=True)
            else:
                path.write_bytes(previous[0])
                path.chmod(previous[1])


class ThinCalleeTest(unittest.TestCase):
    # Preserve PR12587 profiling/provider/HAL bodies together with current main
    # context-only deployment options and coverage discovery. Unrelated helpers stay fixed.
    BODIES: ClassVar[dict] = {'build-test.sh': ('build', 'Build + test (:${{ inputs.service }})', '65fed32ffa372784ddf440955c0b65a6323159b5fc37695646357c9f86f692aa', {'SERVICE': '${{ inputs.service }}', 'DEPLOY_ARTIFACT_PILOT': "${{ inputs.service == 'openbank-context-service' && github.event_name == 'push' && github.ref == 'refs/heads/main' && inputs.ref == '' }}"}), 'checkout-provider-ref.sh': ('contract', 'Check out a requested provider version only after proving it is on main', '09a2769432631372580a086b02d11c52913d32d48fddb9ef11dfb71119c22d06', {}), 'prepare-provider-overlay.sh': ('contract', 'Check out P and overlay the provider test tree from F (equivalence-proven)', '0f445699cbeda8ff0dbad68672a9a71bc53219d33bbf96b23a43f4c9371708f0', {}), 'prewarm-images.sh': ('contract', 'Pre-warm Testcontainers image cache via ECR', '36f9392b6a9fd8ab7df2d878ba0b936420502a88fccfa77085755f22103b0bfc', {'ECR_LOGIN_OUTCOME': '${{ steps.ecr_login.outcome }}'}), 'configure-maven-mirror.sh': ('contract', 'Configure CodeArtifact Maven mirror', 'c310d9da8dd6241f785c27784ddb2a1d2447e814f5706651b885416274cf71e0', {}), 'warm-gradle-cache.sh': ('contract', 'Warm Gradle dependency cache (self-heal corrupted entries)', 'd34b7783f113651bdbf88431aceec68318d0a8d5a5df0b478f1eb709f4a805a9', {'SERVICE': '${{ inputs.service }}'}), 'publish-consumer-pacts.sh': ('contract', 'Publish consumer pacts to broker', 'cb1be3de4581e75bca542a3fbd55d02019e12ec6fcc1ee6332324de7ac7c81c3', {'SERVICE': '${{ inputs.service }}'}), 'discover-provider-task.sh': ('contract', 'Discover provider Pact task', '0e74a3f67a9bc2cb9cd3823873aba2afcc051093cfc66355ae75ede4d0b7c9ec', {'REQUIRE_PROVIDER_PACT_TEST': '${{ inputs.require_provider_pact_test }}'}), 'preflight-pact-broker.sh': ('contract', 'Preflight Pact Broker selector/HAL response', '3c0cc41a6127180ce4a2e4d305c8108adbbbea707ea59032117f7a76517dac25', {})}

    BODIES['compile-provider-pact-test.sh'] = ('build', 'Compile providerPactTest (:${{ inputs.service }})', 'c4aa4401517837eb90861555057d956e4dad709eed91bab280fd0f665061be27', {'SERVICE': '${{ inputs.service }}'})
    BODIES['render-coverage-report.sh'] = ('build', 'Generate Kover XML report', '4b082884e67f8c0dc025e49383f8edb2f7147f944f3d00798b99b3657635bdbd', {'SERVICE': '${{ inputs.service }}'})
    BODIES['remote-build-cache.sh'] = ('build', 'Remote build cache', '43cb4b6590ef527c4abce2ec83f6e83d4ef6ee83e627f01341af44f32911b9db', {'W': '${{ secrets.GRADLE_CACHE_WRITE_PASSWORD }}', 'R': '${{ vars.GRADLE_CACHE_READ_PASSWORD }}', 'U': "${{ (runner.environment != 'github-hosted' || vars.GRADLE_CACHE_HOST) && vars.GRADLE_CACHE_URL || '' }}", 'H': '${{ inputs.ref }}'})
    # ADR-0363: moved out of _service-ci.yml to keep the expanded workflow under GitHub's size cap.
    BODIES['normalize-docker-host.sh'] = ('build', 'Normalize DOCKER_HOST for Testcontainers (#873)', 'cf2a15eb444b685022dee8e51ff33ee6e272deff6c0cf3906ef6bed59896d40d', {})
    BODIES['prewarm-public-images.sh'] = (
        'build', 'Pre-warm pinned public images for hosted PR builds',
        'a5c1fb822d515b2146ef7a6903079348b0c0dbfe4df5e98678055377f8204a43',
        {'SERVICE': '${{ inputs.service }}'},
    )
    BODIES['raise-aio-max-nr.sh'] = ('build', 'Raise fs.aio-max-nr for Testcontainers (best-effort, Linux)', 'cf7efcaf05b267fefc5391618ff23635c488646e3c7f6453a24b6655695d4f9b', {})
    BODIES['prepare-context-test-ordering.sh'] = ('build', 'Prepare optional context test ordering', 'a592149ff7072b1be28d542bbbb4ff2550d7e239846b38bf3bb14fcbb9b594cb', {'GH_TOKEN': '${{ github.token }}'})
    BODIES['package-context-deployment.sh'] = ('build', 'Package verified context deployment build', '1e6347bdc66a8cb96f6e440a68ce73ef2ccd693f2099646d9e675e9361ce8a55', {'ANALYTICS_SINK_TYPE': 'clickhouse', 'AGENT_SVID_NONCE_STORE': 'redis'})
    BODIES['check-test-intelligence-compat.sh'] = ('build', 'Check Test Intelligence compatibility evidence', '2ca2fa47888f38f3ee6f0092d0264cff200a3f2ef9a606f499d02ca3fd272e9c', {'SERVICE': '${{ inputs.service }}', 'EXPECTED_BRANCH': '${{ github.head_ref || github.ref_name }}'})
    BODIES['install-gradle-distribution.sh'] = ('contract', 'Install pinned Gradle distribution', '3e72727d7089b248bb9626273d9edab7e4f09ea4842c28b8b7059a2319c07bef', {})
    BODIES['configure-gradle-cache-retention.sh'] = ('contract', 'Configure Gradle cache retention', 'e1723e664fca37880d92c9fa5d00abfc6b4c13aefe8fca1aa759c99eba58b49e', {})
    BODIES['probe-reposilite-mirror.sh'] = ('contract', 'Probe Reposilite in-cluster Maven mirror', '11a1849437afe770229d0aee273f835e1d7035efcbfdcd8d2c4561f78f7c9383', {})
    BODIES['stage-handed-off-pacts.sh'] = ('contract', 'Stage handed-off consumer pacts into pacts/', '09b69efe1750bb05cb4d8d2d647840a2c76c4f257dc74aaa3783e08da0aaf196', {'SERVICE': '${{ inputs.service }}'})

    BODIES['consumer-pact-handoff.sh'] = ('build', 'Collect consumer pacts for hand-off to the contract job', '7d716b91874e1793c69f537e0a7a58593033a79d48b05d310b2b6d5da691babe', {'SERVICE': '${{ inputs.service }}'})

    BODIES['verify-provider.sh'] = (
        'contract', 'Provider verification (:${{ inputs.service }}:providerPactTest)',
        '5926ee757155cb1953d50f453e0bf65ce7b92f567785b56d6618123c50123f82',
        {
            'BRANCH': '${{ github.head_ref || github.ref_name }}',
            'PACT_CONSUMER': '${{ inputs.consumer }}',
            'SERVICE': '${{ inputs.service }}',
        },
    )

    BODIES['prepare-hosted-arm-java.sh'] = (
        'build', 'Verify the hosted ARM Temurin cache',
        'a65b51070ae9f630d1a869eb474e87eff008e090ed92a20ccfbdfb0425446681', {},
    )

    def test_exact_bodies_and_explicit_environment(self):
        import hashlib
        import subprocess

        import yaml
        workflow = yaml.safe_load((graph.ROOT / graph.CANONICAL_CALLEE).read_text())
        folder = graph.ROOT / '.github/scripts/service-ci-steps'
        self.assertEqual({p.name for p in folder.glob('*.sh')}, set(self.BODIES) | {'coverage-evidence.sh', 'diagnostic-actions.sh'})
        shared = folder / 'coverage-evidence.sh'
        self.assertEqual(hashlib.sha256(shared.read_bytes()).hexdigest(), '64062707a69e5f92bb18eae0eaaa8492935cd21cb8fa056b0de35587dbfc9f89')
        subprocess.run(['bash', '-n', str(shared)], check=True)
        diagnostics = folder / 'diagnostic-actions.sh'
        self.assertEqual(hashlib.sha256(diagnostics.read_bytes()).hexdigest(), '860f5df9ff1cc9f7a3d829e437d0dfb903189d4a9cb5984c8d834444e2048a79')
        subprocess.run(['bash', '-n', str(diagnostics)], check=True)
        for filename, (job, name, digest, bindings) in self.BODIES.items():
            with self.subTest(helper=filename):
                path = folder / filename
                body = path.read_text().split('\n', 2)[2]
                self.assertEqual(hashlib.sha256(body.encode()).hexdigest(), digest)
                self.assertNotIn('${{', body)
                subprocess.run(['bash', '-n', str(path)], check=True)
                step = next(s for s in workflow['jobs'][job]['steps'] if s.get('name') == name)
                expected = f'bash -e "$SERVICE_CI_HELPERS/{filename}"'
                if filename == 'prewarm-public-images.sh':
                    self.assertIn("github.event_name == 'pull_request'", step['if'])
                    self.assertIn("runner.environment == 'github-hosted'", step['if'])
                    self.assertEqual(step['env'], bindings)
                if filename == 'consumer-pact-handoff.sh':
                    expected += ' collect'
                if filename == 'render-coverage-report.sh':
                    expected = 'timeout --kill-after=10s 600s ' + expected
                    self.assertTrue(step['continue-on-error'])
                self.assertEqual(step['run'], expected)
                for key, expression in bindings.items():
                    self.assertEqual(step['env'][key], expression)

    def test_provider_pact_compile_skips_modules_without_verification_tests(self):
        import os
        import subprocess

        helper = graph.ROOT / '.github/scripts/service-ci-steps/compile-provider-pact-test.sh'
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            gradle = root / 'gradlew'
            calls = root / 'gradle-calls'
            gradle.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "' + str(calls) + '"\n')
            gradle.chmod(0o700)
            env = {**os.environ, 'SERVICE': 'openbank-client-account'}
            skipped = root / 'openbank-client-account' / 'src' / 'test'
            skipped.mkdir(parents=True)
            (skipped / 'ClientTest.kt').write_text('class ClientTest\n')
            result = subprocess.run(['bash', '-e', str(helper)], cwd=root, env=env, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('skipping providerPactTest compilation', result.stdout)
            self.assertFalse(calls.exists())

            provider = root / 'openbank-ledger-service' / 'src' / 'test' / 'kotlin'
            provider.mkdir(parents=True)
            (provider / 'LedgerPactFolderProviderVerificationTest.kt').write_text('class LedgerPactFolderProviderVerificationTest\n')
            env['SERVICE'] = 'openbank-ledger-service'
            compiled = subprocess.run(['bash', '-e', str(helper)], cwd=root, env=env, capture_output=True, text=True)
            self.assertEqual(compiled.returncode, 0, compiled.stderr)
            self.assertEqual(calls.read_text(), ':openbank-ledger-service:compileProviderPactTestKotlin --build-cache --console=plain --stacktrace\n')

            env['SERVICE'] = '../openbank-ledger-service'
            rejected = subprocess.run(['bash', '-e', str(helper)], cwd=root, env=env, capture_output=True, text=True)
            self.assertNotEqual(rejected.returncode, 0)
            self.assertIn('module directory name', rejected.stderr)

    def test_build_recipe_pilot_is_context_only_and_default_recipe_is_preserved(self):
        import os
        import subprocess
        import sys

        helper = graph.ROOT / '.github/scripts/service-ci-steps/build-test.sh'
        for service, pilot in [('openbank-context-service', 'true'),
                               ('openbank-context-service', 'false'),
                               ('openbank-context-service', None),
                               ('openbank-ledger-service', 'false'),
                               ('openbank-ledger-service', 'true')]:
            with self.subTest(service=service, pilot=pilot), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                commands = root / 'commands'
                commands.mkdir()
                docker = commands / 'docker'
                docker.write_text('#!/bin/sh\nexit 0\n')
                docker.chmod(0o700)
                scripts = root / '.github/scripts'
                scripts.mkdir(parents=True)
                for name in ['retry-testcontainers-ebusy.sh', 'retry-gradle-verification-cache.sh']:
                    (scripts / name).write_text('shift\nexec "$@"\n')
                capture = root / 'invocation.json'
                gradle = root / 'gradlew'
                gradle.write_text(f'#!{sys.executable}\nimport json,os,pathlib,sys\n'
                                  'pathlib.Path(os.environ["CAPTURE"]).write_text(json.dumps({\n'
                                  ' "args":sys.argv[1:],\n'
                                  ' "sink":os.environ.get("ANALYTICS_SINK_TYPE"),\n'
                                  ' "nonce":os.environ.get("AGENT_SVID_NONCE_STORE") }))\n'
                                  'pathlib.Path(os.environ["OPENBANK_COVERAGE_TASK_PLAN"]).write_text(json.dumps([":" + os.environ["SERVICE"] + ":test"]))\n')
                gradle.chmod(0o700)
                env = dict(os.environ, SERVICE=service, CAPTURE=str(capture),
                           PATH=str(commands) + os.pathsep + os.environ['PATH'])
                for key in ('DEPLOY_ARTIFACT_PILOT', 'ANALYTICS_SINK_TYPE', 'AGENT_SVID_NONCE_STORE'):
                    env.pop(key, None)
                if pilot is not None:
                    env['DEPLOY_ARTIFACT_PILOT'] = pilot
                result = subprocess.run(['bash', '-e', str(helper)], cwd=root, env=env,
                                        capture_output=True, text=True, timeout=10)
                if pilot == 'true' and service != 'openbank-context-service':
                    self.assertNotEqual(result.returncode, 0)
                    self.assertFalse(capture.exists(), 'invalid pilot must not invoke Gradle')
                    continue
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                observed = json.loads(capture.read_text())
                expected = ['--configure-on-demand', f':{service}:build']
                if pilot == 'true':
                    expected.append(f':{service}:verifyPackagedLibrarySbom')
                expected.extend(['--build-cache', '--console=plain', '--stacktrace'])
                if pilot == 'true':
                    expected.append('-Dquarkus.package.jar.type=fast-jar')
                expected.append('-Dquarkus.smallrye-openapi.store-schema-directory=build/openapi-generated')
                self.assertEqual(observed['args'][0], '--init-script')
                self.assertTrue(observed['args'][1].endswith('/tasks.init.gradle'))
                self.assertFalse(Path(observed['args'][1]).exists(), 'temporary plan must be cleaned')
                self.assertEqual(observed['args'][2:], expected)
                plan = root / service / 'build/kover/report-test-tasks.json'
                self.assertEqual(json.loads(plan.read_text()), [f':{service}:test'])
                self.assertEqual(observed['sink'], 'clickhouse' if pilot == 'true' else None)
                self.assertEqual(observed['nonce'], 'redis' if pilot == 'true' else None)

    def test_helpers_staged_before_historical_checkout(self):
        import yaml
        workflow = yaml.safe_load((graph.ROOT / graph.CANONICAL_CALLEE).read_text())
        for job in ['build', 'contract']:
            steps = workflow['jobs'][job]['steps']
            stage = next(i for i, s in enumerate(steps)
                         if s.get('name') == 'Stage trusted service CI step helpers')
            self.assertNotIn('if', steps[stage])
            self.assertIn('mktemp -d "${RUNNER_TEMP}/service-ci-helpers.XXXXXX"', steps[stage]['run'])
            self.assertIn('chmod 600', steps[stage]['run'])
            self.assertIn('>> "$GITHUB_ENV"', steps[stage]['run'])
            for i, s in enumerate(steps):
                if 'git checkout' in s.get('run', '') or '$SERVICE_CI_HELPERS/' in s.get('run', ''):
                    self.assertLess(stage, i)
            checkout = next(s for s in steps[:stage] if 'actions/checkout@' in s.get('uses', ''))
            self.assertIn('github.sha', checkout['with']['ref'])
        self.assertEqual(set(workflow['jobs']), {'build', 'contract'})

    def test_staged_helpers_survive_historical_workspace_replacement(self):
        import os
        import subprocess

        import yaml
        workflow = yaml.safe_load((graph.ROOT / graph.CANONICAL_CALLEE).read_text())
        stage = next(s['run'] for s in workflow['jobs']['contract']['steps']
                     if s.get('name') == 'Stage trusted service CI step helpers')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / 'workspace/.github/scripts/service-ci-steps'
            source.mkdir(parents=True)
            for filename in self.BODIES:
                shutil.copyfile(graph.ROOT / '.github/scripts/service-ci-steps' / filename,
                                source / filename)
            shutil.copyfile(graph.ROOT / '.github/scripts/heal-gradle-verification-failure.sh',
                            source.parent / 'heal-gradle-verification-failure.sh')
            runner = root / 'runner'
            runner.mkdir()
            environment = root / 'environment'
            subprocess.run(['bash', '-e', '-c', stage], cwd=root / 'workspace',
                           env=dict(os.environ, RUNNER_TEMP=str(runner), GITHUB_ENV=str(environment)),
                           check=True, capture_output=True)
            staged = Path(environment.read_text().strip().removeprefix('SERVICE_CI_HELPERS='))
            self.assertEqual(staged.parent, runner)
            self.assertEqual(staged.stat().st_mode & 0o777, 0o700)
            for filename in self.BODIES:
                before = (source / filename).read_bytes()
                (source / filename).write_text('exit 99\n')
                self.assertEqual((staged / filename).read_bytes(), before)
                self.assertEqual((staged / filename).stat().st_mode & 0o777, 0o600)
            (source.parent / 'heal-gradle-verification-failure.sh').unlink()
            missing = subprocess.run(['bash', '-e', '-c', stage], cwd=root / 'workspace',
                                     env=dict(os.environ, RUNNER_TEMP=str(runner), GITHUB_ENV=str(environment)),
                                     capture_output=True, check=False)
            self.assertNotEqual(missing.returncode, 0)

    def test_build_failure_preserves_exit_and_cleans_owned_observer(self):
        import os
        import subprocess
        import sys
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            commands = root / 'commands'
            commands.mkdir()
            docker = commands / 'docker'
            docker.write_text(f'#!{sys.executable}\nimport os,pathlib,signal\n'
                              'pathlib.Path(os.environ["OBSERVER_PID"]).write_text(str(os.getpid()))\n'
                              'signal.pause()\n')
            docker.chmod(0o700)
            scripts = root / '.github/scripts'
            scripts.mkdir(parents=True)
            for name in ['retry-testcontainers-ebusy.sh', 'retry-gradle-verification-cache.sh']:
                (scripts / name).write_text('shift\nexec "$@"\n')
            gradle = root / 'gradlew'
            gradle.write_text(f'#!{sys.executable}\nimport os,pathlib,time\n'
                              'deadline=time.monotonic()+2\n'
                              'while not pathlib.Path(os.environ["OBSERVER_PID"]).exists():\n'
                              ' if time.monotonic()>deadline: raise SystemExit(98)\n'
                              ' time.sleep(0.001)\n'
                              'raise SystemExit(7)\n')
            gradle.chmod(0o700)
            pidfile = root / 'observer'
            env = dict(os.environ, PATH=str(commands) + os.pathsep + os.environ['PATH'],
                       SERVICE='openbank-fixture', OBSERVER_PID=str(pidfile))
            result = subprocess.run(['bash', '-e', str(graph.ROOT / '.github/scripts/service-ci-steps/build-test.sh')],
                                    cwd=root, env=env, capture_output=True, text=True, check=False, timeout=5)
            self.assertEqual(result.returncode, 7, result.stderr)
            with self.assertRaises(ProcessLookupError):
                os.kill(int(pidfile.read_text()), 0)

    def test_warmup_uses_trusted_healer_not_historical_workspace(self):
        import os
        import subprocess
        with tempfile.TemporaryDirectory() as tmp, preserve_fixture_outputs('/tmp/gradle-warmup.log'):
            root = Path(tmp)
            commands = root / 'commands'
            commands.mkdir()
            timeout = commands / 'timeout'
            timeout.write_text('#!/bin/sh\necho unrelated-fixture-failure\nexit 1\n')
            timeout.chmod(0o700)
            historical = root / '.github/scripts'
            historical.mkdir(parents=True)
            poison = root / 'historical-executed'
            (historical / 'heal-gradle-verification-failure.sh').write_text(f'touch "{poison}"\nexit 0\n')
            trusted = root / 'trusted'
            trusted.mkdir()
            shutil.copyfile(graph.ROOT / '.github/scripts/heal-gradle-verification-failure.sh',
                            trusted / 'heal-gradle-verification-failure.sh')
            env = dict(os.environ, PATH=str(commands) + os.pathsep + os.environ['PATH'],
                       SERVICE='openbank-fixture', SERVICE_CI_HELPERS=str(trusted))
            result = subprocess.run(['bash', '-e', str(graph.ROOT / '.github/scripts/service-ci-steps/warm-gradle-cache.sh')],
                                    cwd=root, env=env, capture_output=True, text=True, check=False, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('reason other than cache corruption', result.stdout)
            self.assertFalse(poison.exists())

    def test_consumer_publication_zero_and_exact_selected_files(self):
        from consumer_pact_handoff_test import ConsumerPactSourceTest, SERVICE
        for nonempty in [False, True]:
            with self.subTest(nonempty=nonempty):
                fixture = ConsumerPactSourceTest()
                fixture.setUp()
                try:
                    fixture.env.update(PACT_BROKER_PASSWORD='secret-canary', BRANCH='fixture')
                    (fixture.root / 'pacts/openbank-foreign-contract.json').write_text('{}')
                    if not nonempty:
                        fixture.pact.unlink()
                        (fixture.root / 'pact-handoff' / fixture.pact.name).unlink()
                        fixture.run_helper('consumer-pact-handoff.sh', 'collect')
                    fixture.run_helper('stage-handed-off-pacts.sh')
                    result = fixture.run_helper('publish-consumer-pacts.sh')
                    self.assertNotIn('secret-canary', result.stdout + result.stderr)
                    capture = fixture.root / 'published.json'
                    self.assertEqual(capture.exists(), nonempty)
                    if nonempty:
                        body = json.loads(capture.read_text())
                        self.assertEqual(body['pacticipantName'], SERVICE)
                        self.assertEqual(body['pacticipantVersionNumber'], fixture.source)
                        self.assertEqual(body['branch'], 'fixture')
                        self.assertEqual(len(body['contracts']), 1)
                finally:
                    fixture.doCleanups()

    def test_provider_discovery_success_absence_and_failure(self):
        import os
        import subprocess
        script = graph.ROOT / '.github/scripts/service-ci-steps/discover-provider-task.sh'
        for owns_test, has_task, required, expected in [
                (True, True, False, 0), (True, False, False, 1),
                (False, True, False, 0), (False, True, True, 1)]:
            with self.subTest(owns_test=owns_test, has_task=has_task, required=required), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                tests = root / 'openbank-fixture/src/test'
                tests.mkdir(parents=True)
                if owns_test:
                    (tests / 'FixtureProviderVerificationTest.kt').touch()
                gradle = root / 'gradlew'
                gradle.write_text('#!/bin/sh\n' + ('echo providerPactTest\n' if has_task else 'echo tasks\n'))
                gradle.chmod(0o700)
                output = root / 'output'
                runner = root / 'runner'
                runner.mkdir()
                for helper in ['service-ci-discover-provider-pact-task.sh', 'service-ci-provider-task-list.sh']:
                    shutil.copyfile(graph.ROOT / '.github/scripts' / helper, runner / helper)
                    (runner / helper).chmod(0o700)
                env = dict(os.environ, RUNNER_TEMP=str(runner), SERVICE='openbank-fixture', PACT_PROVIDER_VERSION='fixture',
                           REQUIRE_PROVIDER_PACT_TEST=str(required).lower(), GITHUB_OUTPUT=str(output))
                result = subprocess.run(['bash', '-e', str(script)], cwd=root, env=env,
                                        capture_output=True, text=True, check=False)
                self.assertEqual(result.returncode, expected, result.stderr)
                if expected == 0:
                    self.assertEqual(output.read_text().strip(),
                                     'available=' + str(owns_test and has_task).lower())


class CoverageReportTaskDiscoveryTests(unittest.TestCase):
    def run_report(self, tasks, *, module='openbank-libs-runtime', raw=True, missing_plan=False, invalid_json=False, report_rc=0, warning=None, stale=False, covered=90, malformed=False, kill_signal=None, staging_symlink=False):
        import os
        import subprocess
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        root = Path(self.temp.name)
        raw_file = root / module / 'build/kover/bin-reports/test.ic'
        if raw:
            raw_file.parent.mkdir(parents=True)
            raw_file.write_bytes(b'immutable-enforcing-coverage')
        report = root / module / 'build/reports/kover/report.xml'
        if stale:
            report.parent.mkdir(parents=True, exist_ok=True)
            report.write_text('<stale/>')
        if staging_symlink:
            report.parent.mkdir(parents=True, exist_ok=True)
            sentinel = root / 'must-not-overwrite'
            sentinel.write_bytes(b'private-sentinel')
            report.with_name('.validated-report.xml').symlink_to(sentinel)
        plan = root / module / 'build/kover/report-test-tasks.json'
        if not missing_plan:
            plan.parent.mkdir(parents=True, exist_ok=True)
            plan.write_text('{broken' if invalid_json else json.dumps(tasks))
        fake = root / 'gradlew'
        fake.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys, time
log = pathlib.Path('calls.json')
calls = json.loads(log.read_text()) if log.exists() else []
calls.append(sys.argv[1:]); log.write_text(json.dumps(calls))
init = pathlib.Path(sys.argv[sys.argv.index('--init-script') + 1])
pathlib.Path('report-init.gradle').write_text(init.read_text())
output = pathlib.Path(os.environ.get('OPENBANK_KOVER_REPORT', str(pathlib.Path(os.environ['SERVICE']) / 'build/reports/kover/report.xml')))
output.parent.mkdir(parents=True, exist_ok=True)
output.write_text('<broken' if os.environ['MALFORMED'] == 'true' else '<report><counter type="LINE" covered="' + os.environ['COVERED'] + '" missed="10"/><counter type="BRANCH" covered="0" missed="2"/></report>')
if os.environ['HOLD'] == 'true':
    pathlib.Path('render-started').touch()
    time.sleep(60)
if os.environ['WARNING']:
    print('(Coverage  WARN): Failed to load coverage data from file: ' + str(pathlib.Path(os.environ['SERVICE']) / 'build/kover/bin-reports/test.ic') + ': java.io.EOFException', file=sys.stdout if os.environ['WARNING'] == 'stdout' else sys.stderr)
sys.exit(int(os.environ['REPORT_RC']))
''')
        fake.chmod(0o700)
        env = dict(os.environ, SERVICE=module, TASK_PLAN=json.dumps(tasks),
                   REPORT_RC=str(report_rc), RUNNER_TEMP=str(root),
                   WARNING=warning or '', COVERED=str(covered), MALFORMED=str(malformed).lower(),
                   HOLD=str(kill_signal is not None).lower())
        helper = graph.ROOT / '.github/scripts/service-ci-steps/render-coverage-report.sh'
        if kill_signal is None:
            result = subprocess.run(['bash', str(helper)], cwd=root, env=env, capture_output=True, text=True, check=False)
        else:
            import time
            process = subprocess.Popen(['bash', str(helper)], cwd=root, env=env,
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                       text=True, start_new_session=True)
            deadline = time.monotonic() + 5
            while not (root / 'render-started').exists() and process.poll() is None and time.monotonic() < deadline:
                time.sleep(0.02)
            try:
                self.assertTrue((root / 'render-started').exists(), 'fixture must reach report write')
                self.assertFalse(report.exists(), 'partial report must not be canonical even before termination')
            finally:
                os.killpg(process.pid, kill_signal)
                stdout, stderr = process.communicate(timeout=5)
            result = subprocess.CompletedProcess(process.args, process.returncode, stdout, stderr)
        calls_file = root / 'calls.json'
        calls = json.loads(calls_file.read_text()) if calls_file.exists() else []
        if raw:
            self.assertEqual(raw_file.read_bytes(), b'immutable-enforcing-coverage')
        if kill_signal is None:
            self.assertFalse(list(root.glob('coverage-report.*')), 'temporary discovery scripts must be removed')
        return result, calls, root

    def test_library_does_not_exclude_nonexistent_provider_or_native_tasks(self):
        result, calls, root = self.run_report([':openbank-libs-runtime:test'])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(calls), 1)
        exclusions = [calls[0][i + 1] for i, arg in enumerate(calls[0]) if arg == '--exclude-task']
        self.assertEqual(exclusions, [':openbank-libs-runtime:test'])
        self.assertIn('graph.allTasks.any', (root / 'report-init.gradle').read_text())
        self.assertIn(':openbank-libs-runtime:koverXmlReport', calls[0])

    def test_service_excludes_every_discovered_test_variant_without_running_tests(self):
        tasks = [f':openbank-document-service:{name}' for name in
                 ['test', 'providerPactTest', 'quarkusIntTest', 'testNative', 'customDatabaseTest']]
        result, calls, _ = self.run_report(tasks, module='openbank-document-service')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(calls), 1)
        self.assertEqual([calls[0][i + 1] for i, arg in enumerate(calls[0]) if arg == '--exclude-task'], tasks)
        self.assertNotIn('--rerun-tasks', calls[0])

    def test_missing_coverage_data_never_starts_gradle(self):
        result, calls, _ = self.run_report([':openbank-libs-runtime:test'], raw=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(calls, [])

    def test_invalid_discovery_never_renders_empty_or_foreign_evidence(self):
        for tasks in [[], [':other:test'], [':openbank-libs-runtime:test'] * 2,
                      [':openbank-libs-runtime:providerPactTest'],
                      [':openbank-libs-runtime:test', ':openbank-libs-runtime:test;touch marker']]:
            with self.subTest(tasks=tasks):
                result, calls, _ = self.run_report(tasks)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(calls, [])

    def test_missing_or_malformed_plan_never_starts_gradle(self):
        for kwargs in [{'missing_plan': True}, {'invalid_json': True}]:
            with self.subTest(kwargs=kwargs):
                result, calls, _ = self.run_report([':openbank-libs-runtime:test'], **kwargs)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(calls, [])

    def test_report_failure_is_propagated(self):
        result, calls, _ = self.run_report([':openbank-libs-runtime:test'], report_rc=24)
        self.assertEqual(result.returncode, 24)
        self.assertEqual(len(calls), 1)

    def actual_coverage(self, root, module='openbank-libs-runtime', outcome=None):
        import os
        from unittest.mock import patch
        spec = importlib.util.spec_from_file_location('collector', graph.ROOT / '.github/scripts/collect-test-run-evidence.py')
        collector = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(collector)
        with patch.dict(os.environ):
            os.environ.pop('OPENBANK_COVERAGE_REPORT_OUTCOME', None)
            if outcome is not None:
                os.environ['OPENBANK_COVERAGE_REPORT_OUTCOME'] = outcome
            return collector.coverage(root / module)

    def test_warning_with_successful_gradle_never_publishes_partial_percentage(self):
        for channel in ['stdout', 'stderr']:
            with self.subTest(channel=channel):
                result, _, root = self.run_report([':openbank-libs-runtime:test'], warning=channel, stale=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((root / 'openbank-libs-runtime/build/reports/kover/report.xml').exists())
                self.assertIsNone(self.actual_coverage(root))
                raw = root / 'openbank-libs-runtime/build/coverage-diagnostics/report/test.ic'
                self.assertEqual(raw.read_bytes(), b'immutable-enforcing-coverage')
                reason = json.loads(raw.with_name('invalid.json').read_text())
                self.assertEqual(reason['reason'], 'kover-coverage-load-failed')
                self.assertEqual(reason['files'][0]['bytes'], len(raw.read_bytes()))

    def test_clean_zero_coverage_is_valid_not_unknown(self):
        result, _, root = self.run_report([':openbank-libs-runtime:test'], covered=0)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.actual_coverage(root, outcome='success')['lines']['percentage'], 0.0)

    def test_failed_or_unknown_render_never_reports_stale_percentage(self):
        result, _, root = self.run_report([':openbank-libs-runtime:test'])
        self.assertEqual(result.returncode, 0, result.stderr)
        for outcome in ['failure', 'cancelled', 'skipped', '', 'unknown']:
            with self.subTest(outcome=outcome):
                self.assertIsNone(self.actual_coverage(root, outcome=outcome))

    def test_failed_or_malformed_render_drops_stale_canonical_report(self):
        for kwargs, expected in [({'report_rc': 24}, 24), ({'missing_plan': True}, 1),
                                 ({'malformed': True}, 1)]:
            with self.subTest(kwargs=kwargs):
                result, _, root = self.run_report([':openbank-libs-runtime:test'], stale=True, **kwargs)
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertIsNone(self.actual_coverage(root))

    def test_report_is_generated_outside_canonical_path_and_published_only_after_success(self):
        result, calls, root = self.run_report([':openbank-libs-runtime:test'])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('--init-script', calls[0])
        init = (root / 'report-init.gradle').read_text()
        self.assertIn("reports.total.xml.xmlFile.set(new File(System.getenv('OPENBANK_KOVER_REPORT')))", init)
        self.assertEqual(self.actual_coverage(root)['lines']['percentage'], 90.0)

    def test_signal_or_hard_kill_never_publishes_partial_report(self):
        import signal
        for signum in [signal.SIGTERM, signal.SIGKILL]:
            with self.subTest(signum=signum):
                result, _, root = self.run_report([':openbank-libs-runtime:test'], stale=True, kill_signal=signum)
                self.assertNotEqual(result.returncode, 0)
                self.assertIsNone(self.actual_coverage(root))
                self.assertEqual((root / 'openbank-libs-runtime/build/kover/bin-reports/test.ic').read_bytes(),
                                 b'immutable-enforcing-coverage')

    def test_invalid_coverage_keeps_actual_junit_envelope(self):
        import os
        import subprocess
        import sys
        result, _, root = self.run_report([':openbank-libs-runtime:test'], warning='stderr')
        self.assertNotEqual(result.returncode, 0)
        service = root / 'openbank-libs-runtime'
        junit = service / 'build/test-results/test/TEST-Example.xml'
        junit.parent.mkdir(parents=True)
        contents = b'<testsuite name="ExampleTest" tests="1" failures="0" errors="0" skipped="0" time="0.1"><testcase classname="ExampleTest" name="works" time="0.1"/></testsuite>'
        junit.write_bytes(contents)
        output = root / 'run.json'
        env = dict(os.environ, OPENBANK_COVERAGE_REPORT_OUTCOME='failure',
                   GITHUB_SERVER_URL='https://github.com', GITHUB_REPOSITORY='JiRaska/open-bank-oss',
                   GITHUB_RUN_ID='12345', GITHUB_RUN_ATTEMPT='1', GITHUB_SHA='a' * 40,
                   GITHUB_REF_NAME='fixture', GITHUB_WORKFLOW='Services CI')
        run = subprocess.run([sys.executable, str(graph.ROOT / '.github/scripts/collect-test-run-evidence.py'),
                              '--service', str(service), '--out', str(output)], env=env,
                             capture_output=True, text=True, check=False)
        self.assertEqual(run.returncode, 0, run.stderr)
        envelope = json.loads(output.read_text())
        self.assertIsNone(envelope['coverage'])
        self.assertEqual(envelope['suites'][0]['passed'], 1)
        self.assertEqual(junit.read_bytes(), contents)

    def test_mandatory_build_preserves_failure_and_rejects_load_warning(self):
        import os
        import subprocess
        helper = graph.ROOT / '.github/scripts/service-ci-steps/build-test.sh'
        for warning, code, expected in [('', 0, 0), ('stdout', 0, 65), ('stderr', 0, 65),
                                        ('', 24, 24), ('stderr', 24, 24)]:
            with self.subTest(warning=warning, code=code), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                commands = root / 'commands'
                commands.mkdir()
                docker = commands / 'docker'
                docker.write_text('#!/bin/sh\nexit 0\n')
                docker.chmod(0o700)
                scripts = root / '.github/scripts'
                scripts.mkdir(parents=True)
                for filename in ['retry-testcontainers-ebusy.sh', 'retry-gradle-verification-cache.sh']:
                    (scripts / filename).write_text('#!/bin/sh\n[ "$1" = -- ] || exit 98\nshift\nexec "$@"\n')
                service = root / 'openbank-fixture'
                raw = service / 'build/kover/bin-reports/test.ic'
                raw.parent.mkdir(parents=True)
                raw.write_bytes(b'unchanged-raw')
                canonical = service / 'build/reports/kover/report.xml'
                canonical.parent.mkdir(parents=True)
                canonical.write_text('<stale/>')
                plan = service / 'build/kover/report-test-tasks.json'
                plan.write_text('["stale"]')
                gradle = root / 'gradlew'
                gradle.write_text('''#!/usr/bin/env python3
import json, os, pathlib, sys
pathlib.Path(os.environ['OPENBANK_COVERAGE_TASK_PLAN']).write_text(json.dumps([':openbank-fixture:test']))
if os.environ['WARNING']:
    print('(Coverage  WARN): Failed to load coverage data from file: test.ic: java.io.EOFException', file=sys.stdout if os.environ['WARNING'] == 'stdout' else sys.stderr)
sys.exit(int(os.environ['RESULT']))
''')
                gradle.chmod(0o700)
                env = dict(os.environ, SERVICE='openbank-fixture', DEPLOY_ARTIFACT_PILOT='false',
                           WARNING=warning, RESULT=str(code), PATH=str(commands) + os.pathsep + os.environ['PATH'])
                result = subprocess.run(['bash', '-e', str(helper)], cwd=root, env=env,
                                        capture_output=True, text=True, check=False)
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertFalse(canonical.exists())
                self.assertEqual(plan.exists(), expected == 0, 'failed build must clear even a previous task plan')
                self.assertEqual(raw.read_bytes(), b'unchanged-raw')
                if warning:
                    self.assertEqual((service / 'build/coverage-diagnostics/build/test.ic').read_bytes(), raw.read_bytes())

    def test_workflow_requires_render_success_before_public_coverage(self):
        import yaml
        document = yaml.safe_load((graph.ROOT / graph.CANONICAL_CALLEE).read_text())
        steps = document['jobs']['build']['steps']
        step = lambda name: next(item for item in steps if item.get('name') == name)
        self.assertEqual(step('Generate Kover XML report')['id'], 'coverage_report')
        for name in ['Upload quality evidence (every run)', 'Upload Test Intelligence evidence']:
            path = step(name)['with']['path']
            self.assertIn("steps.coverage_report.outcome == 'success'", path)
            self.assertIn('build/test-results/**/*.xml', path)
        call = step('Retain coverage and Test Intelligence evidence')
        self.assertEqual(call['uses'], './.github/actions/service-ci-coverage-evidence')
        self.assertEqual(call['if'], 'always()')
        self.assertTrue(call['continue-on-error'])
        self.assertEqual(call['env'], {
            'SERVICE': '${{ inputs.service }}',
            'SERVICE_CI_JOB_STATUS': '${{ job.status }}',
            'SERVICE_CI_REPORT_OUTCOME': '${{ steps.coverage_report.outcome }}',
        })
        action = yaml.safe_load((graph.ROOT / '.github/actions/service-ci-coverage-evidence/action.yml').read_text())
        self.assertEqual(action['runs']['using'], 'composite')
        preserve, raw, collector, envelope, codecov = action['runs']['steps']
        failed = "env.SERVICE_CI_JOB_STATUS == 'failure' || env.SERVICE_CI_REPORT_OUTCOME == 'failure'"
        self.assertEqual(preserve['if'], f'always() && ({failed})')
        self.assertEqual(raw['if'], f"always() && ({failed} || hashFiles(format('{{0}}/build/coverage-diagnostics/**/invalid.json', env.SERVICE)) != '')")
        self.assertEqual(preserve['name'], 'Preserve incomplete coverage evidence')
        self.assertEqual(preserve['run'], 'bash -e "$SERVICE_CI_HELPERS/coverage-evidence.sh" preserve-incomplete')
        self.assertEqual(preserve['shell'], 'bash')
        self.assertTrue(preserve['continue-on-error'])
        self.assertTrue(raw['continue-on-error'])
        self.assertEqual(raw['uses'], step('Upload quality evidence (every run)')['uses'])
        self.assertEqual(raw['with'], {
            'name': 'invalid-coverage-${{ env.SERVICE }}-${{ github.run_id }}-a${{ github.run_attempt }}',
            'path': '${{ env.SERVICE }}/build/coverage-diagnostics/',
            'if-no-files-found': 'error', 'retention-days': 3,
        })
        self.assertLess(steps.index(step('Generate Kover XML report')), steps.index(call))
        self.assertLess(steps.index(call), steps.index(step('Collect consumer pacts for hand-off to the contract job')))
        # Keeping these definitions inside the local action prevents their re-expansion
        # in every caller; this is a structural regression, not a GitHub server-cap oracle.
        for name in ['Preserve incomplete coverage evidence', 'Retain invalid raw coverage evidence',
                     'Build Test Intelligence run envelope', 'Retain immutable Test Intelligence run envelope',
                     'Upload coverage to Codecov']:
            self.assertFalse(any(item.get('name') == name for item in steps))
        self.assertEqual(collector['name'], 'Build Test Intelligence run envelope')
        self.assertEqual(collector['if'], 'always()')
        self.assertTrue(collector['continue-on-error'])
        self.assertEqual(collector['env']['OPENBANK_COVERAGE_REPORT_OUTCOME'], '${{ env.SERVICE_CI_REPORT_OUTCOME }}')
        self.assertEqual(collector['shell'], 'bash')
        self.assertNotIn('${{', collector['run'])
        self.assertEqual(envelope['name'], 'Retain immutable Test Intelligence run envelope')
        self.assertEqual(envelope['if'], 'always()')
        self.assertTrue(envelope['continue-on-error'])
        self.assertEqual(envelope['uses'], raw['uses'])
        self.assertEqual(envelope['with'], {
            'name': 'test-intelligence-run-${{ env.SERVICE }}-${{ github.run_id }}-a${{ github.run_attempt }}',
            'path': '${{ env.SERVICE }}/build/test-intelligence/run.json',
            'if-no-files-found': 'error', 'retention-days': 30,
        })
        self.assertEqual(codecov['name'], 'Upload coverage to Codecov')
        self.assertEqual(codecov['if'], "always() && job.status == 'success' && env.SERVICE_CI_REPORT_OUTCOME == 'success' && inputs.defer-codecov != 'true'")
        self.assertTrue(codecov['continue-on-error'])
        self.assertEqual(codecov['uses'], 'codecov/codecov-action@303a32d7a59b442fa8d48b6a1cc6825c09c847a5')
        self.assertEqual(codecov['with'], {
            'files': '${{ env.SERVICE }}/build/reports/kover/report.xml',
            'flags': '${{ env.SERVICE }}', 'fail_ci_if_error': False,
        })

        graph.validate_callee(graph.ROOT)

    def test_actual_composite_collector_preserves_junit_and_unknown_coverage(self):
        import os
        import subprocess

        import yaml
        action = yaml.safe_load((graph.ROOT / '.github/actions/service-ci-coverage-evidence/action.yml').read_text())
        collector = next(step for step in action['runs']['steps']
                         if step['name'] == 'Build Test Intelligence run envelope')
        for outcome in ['success', 'failure', 'skipped', 'cancelled', '']:
            with self.subTest(outcome=outcome), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                service = 'openbank-fixture'
                scripts = root / '.github/scripts'
                scripts.mkdir(parents=True)
                shutil.copyfile(graph.ROOT / '.github/scripts/collect-test-run-evidence.py',
                                scripts / 'collect-test-run-evidence.py')
                junit = root / service / 'build/test-results/test/TEST-Example.xml'
                junit.parent.mkdir(parents=True)
                contents = b'<testsuite name="ExampleTest" tests="1" failures="0" errors="0" skipped="0" time="0.1"><testcase classname="ExampleTest" name="works" time="0.1"/></testsuite>'
                junit.write_bytes(contents)
                report = root / service / 'build/reports/kover/report.xml'
                report.parent.mkdir(parents=True)
                report.write_text('<report><counter type="LINE" covered="90" missed="10"/></report>')
                env = dict(os.environ, SERVICE=service, OPENBANK_COVERAGE_REPORT_OUTCOME=outcome,
                           GITHUB_SERVER_URL='https://github.com', GITHUB_REPOSITORY='JiRaska/open-bank-oss',
                           GITHUB_RUN_ID='12345', GITHUB_RUN_ATTEMPT='2', GITHUB_SHA='a' * 40,
                           GITHUB_REF_NAME='fixture', GITHUB_WORKFLOW='Services CI')
                run = subprocess.run(['bash', '-e', '-o', 'pipefail', '-c', collector['run']],
                                     cwd=root, env=env, capture_output=True, text=True, check=False)
                self.assertEqual(run.returncode, 0, run.stderr)
                envelope = json.loads((root / service / 'build/test-intelligence/run.json').read_text())
                if outcome == 'success':
                    self.assertEqual(envelope['coverage']['lines']['percentage'], 90.0)
                else:
                    self.assertIsNone(envelope['coverage'])
                self.assertEqual(envelope['suites'][0]['passed'], 1)
                self.assertEqual(junit.read_bytes(), contents)

    def test_failure_snapshot_is_separate_and_rejects_symlinked_raw_data(self):
        import os
        import subprocess
        helper = graph.ROOT / '.github/scripts/service-ci-steps/coverage-evidence.sh'
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            service = root / 'openbank-fixture'
            raw = service / 'build/kover/bin-reports/test.ic'
            raw.parent.mkdir(parents=True)
            raw.write_bytes(b'original-binary')
            env = dict(os.environ, SERVICE='openbank-fixture')
            command = ['bash', '-e', str(helper), 'preserve-incomplete']
            result = subprocess.run(command, cwd=root, env=env, capture_output=True, text=True, check=False)
            self.assertEqual(result.returncode, 0, result.stderr)
            snapshot = service / 'build/coverage-diagnostics/incomplete/test.ic'
            self.assertEqual(snapshot.read_bytes(), raw.read_bytes())
            self.assertEqual(json.loads(snapshot.with_name('invalid.json').read_text())['reason'], 'coverage-run-incomplete')
            self.assertFalse((service / 'build/reports/kover/report.xml').exists())
            raw.unlink()
            outside = root / 'must-not-copy'
            outside.write_text('private-fixture')
            raw.symlink_to(outside)
            result = subprocess.run(command, cwd=root, env=env, capture_output=True, text=True, check=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(snapshot.read_bytes(), b'original-binary')

    def test_diagnostic_destinations_reject_symlinks_and_nonregular_files(self):
        import os
        import subprocess
        helper = graph.ROOT / '.github/scripts/service-ci-steps/coverage-evidence.sh'
        for name in ['test.ic', 'invalid.json']:
            for kind in ['symlink', 'dangling-symlink', 'directory']:
                with self.subTest(name=name, kind=kind), tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    service = root / 'openbank-fixture'
                    raw = service / 'build/kover/bin-reports/test.ic'
                    raw.parent.mkdir(parents=True)
                    raw.write_bytes(b'original-binary')
                    destination = service / 'build/coverage-diagnostics/incomplete' / name
                    destination.parent.mkdir(parents=True)
                    sentinel = root / 'private-sentinel'
                    if kind != 'dangling-symlink':
                        sentinel.write_bytes(b'unchanged')
                    if kind == 'directory':
                        destination.mkdir()
                    else:
                        destination.symlink_to(sentinel)
                    run = subprocess.run(['bash', '-e', str(helper), 'preserve-incomplete'], cwd=root,
                                         env=dict(os.environ, SERVICE='openbank-fixture'),
                                         capture_output=True, text=True, check=False)
                    self.assertNotEqual(run.returncode, 0, run.stderr)
                    self.assertEqual(raw.read_bytes(), b'original-binary')
                    if kind == 'dangling-symlink':
                        self.assertFalse(sentinel.exists())
                    else:
                        self.assertEqual(sentinel.read_bytes(), b'unchanged')

    def test_report_publication_does_not_follow_predictable_staging_symlink(self):
        run, _, root = self.run_report([':openbank-libs-runtime:test'], staging_symlink=True)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual((root / 'must-not-overwrite').read_bytes(), b'private-sentinel')
        report = root / 'openbank-libs-runtime/build/reports/kover/report.xml'
        self.assertFalse(report.is_symlink())
        self.assertIn(b'<report>', report.read_bytes())

    def test_log_capture_or_inspection_failure_cannot_report_success(self):
        import os
        import subprocess
        helper = graph.ROOT / '.github/scripts/service-ci-steps/coverage-evidence.sh'
        for broken_tool, tool_rc, command_rc, expected in [('tee', 32, 0, 32), ('grep', 2, 0, 2),
                                                          ('tee', 32, 24, 24)]:
            with self.subTest(tool=broken_tool, command_rc=command_rc), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                commands = root / 'commands'
                commands.mkdir()
                tool = commands / broken_tool
                tool.write_text('#!/bin/sh\nexit ' + str(tool_rc) + '\n')
                tool.chmod(0o700)
                env = dict(os.environ, SERVICE='openbank-fixture', PATH=str(commands) + os.pathsep + os.environ['PATH'])
                run = subprocess.run(['bash', '-e', '-c',
                                      'source "$1"; coverage_run build bash -c "exit $2"',
                                      'fixture', str(helper), str(command_rc)], cwd=root, env=env,
                                     capture_output=True, text=True, check=False)
                self.assertEqual(run.returncode, expected, run.stderr)


if __name__ == '__main__':
    unittest.main()
