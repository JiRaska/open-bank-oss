#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the shared drift reader with actual local Git archives and Kustomize."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name('render-sandbox-watch-components.sh').resolve()
DIGEST = 'sha256:' + 'b' * 64
REGISTRY = 'registry.example'


class WatchRenderTest(unittest.TestCase):
    def test_platform_pin_materializes_only_active_exact_digest(self):
        env = {key: value for key, value in os.environ.items() if not key.startswith('GIT_')}
        with tempfile.TemporaryDirectory() as name:
            repo = Path(name)
            def git(*args):
                return subprocess.check_output(['git', '-C', name, '-c', 'user.name=Fixture',
                                                '-c', 'user.email=fixture@example.com', '-c', 'commit.gpgsign=false',
                                                '-c', 'core.hooksPath=/dev/null', *args], env=env, text=True)
            def write(path, text):
                target = repo / path; target.parent.mkdir(parents=True, exist_ok=True); target.write_text(text)
            def commit(message):
                git('add', '--all'); git('commit', '-qm', message)
            git('init', '-q', '-b', 'main')
            for component in ('admin-ui', 'pyrra', 'dormant'):
                write(f'openbank-infra/gitops/components/{component}/template.yaml', '# reviewed template\n')
            write('.github/scripts/platform-direct-pin-policy.json', json.dumps({
                'pyrra': {'application': 'pyrra-runtime', 'image': 'openbank-pyrra'},
                'dormant': {'application': 'dormant-runtime', 'image': 'openbank-dormant'}}))
            write('openbank-infra/gitops/apps/pyrra-runtime.yaml', '    targetRevision: deploy/sandbox\n    path: pins/pyrra\n')
            write('openbank-infra/gitops/apps/dormant-runtime.yaml', '    targetRevision: main\n')
            commit('reviewed templates')
            git('checkout', '--orphan', 'deploy/sandbox'); git('rm', '-rf', '.')
            for component, tag in (('admin-ui', 'sandbox-' + 'a' * 40), ('pyrra', 'v0.10.2-' + 'a' * 12 + '-r1-1-n1')):
                image = f'{REGISTRY}/openbank-{component}'
                write(f'pins/{component}/manifest.yaml', f'''apiVersion: apps/v1
kind: Deployment
metadata:
  name: {component}
spec:
  template:
    spec:
      containers:
      - name: {component}
        image: {image}:{tag}@{DIGEST}
''')
                write(f'pins/{component}/kustomization.yaml', f'''apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources: [manifest.yaml]
images:
- name: {image}
  newTag: {tag}
  digest: {DIGEST}
''')
                write(f'pins/{component}/pin.json', json.dumps({'image': image, 'tag': tag, 'digest': DIGEST}))
            commit('verified pins')
            good = git('rev-parse', 'HEAD').strip()
            bad_pin = repo / 'pins/pyrra/pin.json'
            pin = json.loads(bad_pin.read_text()); pin['digest'] = 'sha256:' + 'c' * 64
            bad_pin.write_text(json.dumps(pin)); commit('mismatched pin metadata')
            bad = git('rev-parse', 'HEAD').strip()
            git('checkout', '-q', 'main')
            # Output paths are outside the fixture git tree; the script must materialize exact branch bytes.
            with tempfile.TemporaryDirectory() as outputs:
                output = Path(outputs) / 'good'
                result = subprocess.run(['bash', str(SCRIPT), good, str(output)], cwd=repo, env=env,
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn(f'{REGISTRY}/openbank-pyrra:{tag}@{DIGEST}', (output / 'pyrra/deployments.yaml').read_text())
                self.assertTrue((output / 'dormant/template.yaml').is_file())
                bad_result = subprocess.run(['bash', str(SCRIPT), bad, str(Path(outputs) / 'bad')], cwd=repo, env=env,
                                            capture_output=True, text=True)
                self.assertNotEqual(bad_result.returncode, 0)
                self.assertIn('rendered image differs', bad_result.stderr)


if __name__ == '__main__':
    unittest.main()
