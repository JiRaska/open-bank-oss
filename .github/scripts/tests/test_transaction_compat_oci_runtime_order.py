#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the worker OCI build with controlled filesystem and subprocess fixtures."""

import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


SCRIPTS = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('transaction_compat_oci', SCRIPTS / 'transaction-compat-oci.py')
OCI = importlib.util.module_from_spec(SPEC)
# The broker imports protected handoff helpers not needed by this build test.
# Retain the identity and JSON validations used by build().
def require(condition, message):
    if not condition:
        raise ValueError(message)


with patch('runpy.run_path', return_value={
    'HANDOFF': {}, 'REPO': 'example/openbank', 'SERVICE': 'openbank-transaction-service',
    'LANES': ('legacy', 'candidate'), 'require': require, 'git': None,
    'exact_sha': lambda value: len(value) == 40 and all(c in '0123456789abcdef' for c in value),
    'json_object': json.loads,
}):
    SPEC.loader.exec_module(OCI)


class RuntimeOrderTest(unittest.TestCase):
    def test_native_gate_uses_built_runtime_and_same_oci_context_as_worker(self):
        for lane in OCI.LANES:
            with self.subTest(lane=lane), tempfile.TemporaryDirectory() as root:
                root = Path(root)
                checkout = root / 'source'
                native = checkout / OCI.SERVICE
                app = native / 'build/quarkus-app'
                for name in ('app', 'lib', 'quarkus'):
                    (app / name).mkdir(parents=True)
                (app / 'quarkus-run.jar').touch()
                reports = native / 'build/reports'
                reports.mkdir(parents=True)
                (reports / 'bom.json').write_text(json.dumps({'bomFormat': 'CycloneDX', 'components': [{}]}))
                out = root / 'output'
                out.mkdir()
                source, control = 'a' * 40, 'b' * 40
                recipe = b'FROM openbank-golden-runtime:local\n'
                (out / 'plan.json').write_text(json.dumps({
                    'source': {'source': source, 'lane': lane, 'pact': {'runtime_parent': source}},
                    'control': control, 'lane': lane, 'workflow': OCI.ENTRY_POINT,
                    'dockerfile_sha256': OCI.sha256(recipe), 'inventory': 'test',
                }))
                built = None
                checked = False

                def git(*args, source=source, recipe=recipe):
                    if 'rev-parse' in args:
                        return source.encode()
                    if 'status' in args:
                        return b''
                    if args[0] == 'show':
                        return recipe
                    self.fail(f'unexpected git command: {args}')

                def run(*args, out=out, **kwargs):
                    nonlocal built, checked
                    if args[0] == 'bash' and Path(args[1]).name == 'build-golden-runtime.sh':
                        built = Path(args[args.index('--oci-dir') + 1]) / 'runtime'
                        built.mkdir(parents=True)
                    elif len(args) > 1 and Path(args[1]).name == 'verify-image-native-libs.py':
                        self.assertIsNotNone(built, 'native check ran before golden runtime was built')
                        self.assertTrue(built.is_dir(), 'native check ran without an available runtime')
                        checked = True
                    elif args[:3] == ('docker', 'buildx', 'build'):
                        self.assertTrue(checked, 'worker OCI export bypassed native verification')
                        self.assertIn(f'openbank-golden-runtime:local=oci-layout://{built}', args)
                        (out / 'worker.oci.tar').write_bytes(b'test archive')

                with patch.multiple(OCI, CHECKOUT=checkout, git=git, run=run), \
                     patch.object(OCI.subprocess, 'check_output', return_value='8100'), \
                     patch.object(OCI, 'verify_archive', return_value='sha256:' + 'c' * 64):
                    OCI.build(control, lane, out)

                self.assertTrue(checked)
                self.assertEqual(json.loads((out / 'identity.json').read_text())['lane'], lane)


if __name__ == '__main__':
    unittest.main()
