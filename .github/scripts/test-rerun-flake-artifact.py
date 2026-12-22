#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the workflow download/parser shell with a local artifact stand-in."""
import json
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).parents[2]
spec = importlib.util.spec_from_file_location('recorder', Path(__file__).with_name('record-rerun-flake.py'))
recorder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(recorder)


# The workflows that upload the evidence this job downloads, by artifact prefix.
PRODUCERS = {
    'quality-evidence': ('_service-ci-pr.yml', '_service-ci-build.yml', '_service-ci-push-lane.yml'),
    'contract-junit-xml': ('_service-ci-contract.yml', '_service-ci-push-lane.yml'),
}


def missing_from_checkout(workflow):
    """Files this test reads that the record-flake job does not check out."""
    job = workflow.split('\n  record-flake:\n', 1)[1]
    listed = job.split('sparse-checkout: |\n', 1)[1].split('sparse-checkout-cone-mode:', 1)[0].split()
    read = {'.github/workflows/auto-retry-cancelled.yml'}
    read |= {'.github/workflows/' + name for names in PRODUCERS.values() for name in names}
    return sorted(read - set(listed))


class ArtifactTest(unittest.TestCase):
    def test_sparse_checkout_carries_every_file_this_test_reads(self):
        # A full checkout hides a missing entry, so compare the list itself.
        workflow = (ROOT / '.github/workflows/auto-retry-cancelled.yml').read_text()
        self.assertEqual(missing_from_checkout(workflow), [])
        entry = '            .github/workflows/_service-ci-pr.yml\n'
        self.assertEqual(workflow.count(entry), 1)
        self.assertEqual(missing_from_checkout(workflow.replace(entry, '')), ['.github/workflows/_service-ci-pr.yml'])

    def test_prior_attempt_artifacts(self):
        workflow = (ROOT / '.github/workflows/auto-retry-cancelled.yml').read_text()
        block = workflow.split('              artifact_dir=', 1)[1].split('\n            fi', 1)[0]
        block = textwrap.dedent('              artifact_dir=' + block)
        for prefix, producer_workflows in PRODUCERS.items():
            for producer_workflow in producer_workflows:
                with self.subTest(producer=producer_workflow, prefix=prefix):
                    source = (ROOT / '.github/workflows' / producer_workflow).read_text()
                    self.assertIn('name: ' + prefix + '-${{ inputs.service }}-a${{ github.run_attempt }}', source)
        for lane, prefix, job in [('build', 'quality-evidence', 'build (openbank-example) / openbank-example (build)'), ('contract', 'contract-junit-xml', 'build (openbank-example) / openbank-example (contract)'), ('contract', 'contract-junit-xml', 'verify / openbank-example (contract)')]:
            for missing in [False, True]:
                with self.subTest(lane=lane, missing=missing), tempfile.TemporaryDirectory() as directory:
                    record = recorder.build_records([{'name': job}], {'workflow': 'Services CI', 'run_id': 123, 'run_url': 'run', 'prev_attempt': 2, 'final_attempt': 3}, 'fixture')[0]
                    self.assertEqual(record['service'], 'openbank-example')
                    env = dict(os.environ, RUNNER_TEMP=directory, RUN_ID='123', PREV_ATTEMPT='2', RUN_URL='run', i='1', service=record['service'], record=json.dumps(record), EXPECTED=f'{prefix}-openbank-example-a2', MISSING=str(int(missing)))
                    script = '''set -euo pipefail
                    gh() {
                      [ "$1 $2 $3 $4 $5 $6" = "run download 123 -n $EXPECTED -D" ] || return 9
                      [ "$MISSING" = 0 ] || return 1
                      mkdir -p "$7/test-results/test" "$7/reports/kover"
                      printf '%s' '<testsuite><testcase classname="Example" name="regression"><failure message="fixture failure"/></testcase><testcase name="green"/></testsuite>' > "$7/test-results/test/result.xml"
                      printf '%s' '<report><package name="example"/></report>' > "$7/reports/kover/report.xml"
                    }
                    tests_file="$RUNNER_TEMP/tests.json"
                    printf '[]' > "$tests_file"
                    ''' + block
                    result = subprocess.run(['bash', '-c', textwrap.dedent(script)], env=env, cwd=ROOT, capture_output=True, text=True)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    tests = json.loads((Path(directory) / 'tests.json').read_text())
                    self.assertEqual(len(tests), 0 if missing else 1)
                    if tests:
                        self.assertEqual((tests[0]['classname'], tests[0]['name']), ('Example', 'regression'))


if __name__ == '__main__':
    unittest.main()
