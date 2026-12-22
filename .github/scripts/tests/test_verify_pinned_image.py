"""Exercise the shared registry proof with a least-privilege AWS command fixture."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'verify-pinned-image.sh'
REPOSITORY = 'openbank-pyrra'
IMAGE = 'registry.example/' + REPOSITORY
TAG = 'v0.10.2-test'
DIGEST = 'sha256:' + 'b' * 64


class RegistryProof(unittest.TestCase):
    def run_proof(self, registry_digest, aws_status='0', cosign_status='0'):
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            log = root / 'calls'

            def command(filename, body):
                path = root / filename
                path.write_text('#!/bin/sh\nset -eu\n' + body)
                path.chmod(0o755)

            command('aws', '''printf 'aws %s\\n' "$*" >> "$CALL_LOG"
[ "$1 $2" = "ecr batch-get-image" ]
printf '%s\\n' "$REGISTRY_DIGEST"
exit "$AWS_STATUS"
''')
            command('curl', '''while [ "$1" != -o ]; do shift; done
cp "$COSIGN_FIXTURE" "$2"
''')
            command('sha256sum', 'cat >/dev/null\n')
            command('cosign-fixture', '''printf 'cosign %s\\n' "$*" >> "$CALL_LOG"
exit "$COSIGN_STATUS"
''')
            env = dict(os.environ, PATH=f'{name}:{os.environ["PATH"]}', RUNNER_TEMP=name,
                       CALL_LOG=str(log), REGISTRY_DIGEST=registry_digest, AWS_STATUS=aws_status,
                       COSIGN_STATUS=cosign_status, COSIGN_FIXTURE=str(root / 'cosign-fixture'))
            run = subprocess.run(['bash', str(SCRIPT), IMAGE, TAG, DIGEST], env=env,
                                 capture_output=True, text=True, timeout=30)
            return run, log.read_text()

    def test_exact_registry_read_and_both_attestations(self):
        run, calls = self.run_proof(DIGEST)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertIn(f'aws ecr batch-get-image --repository-name {REPOSITORY} --image-ids imageTag={TAG}', calls)
        self.assertIn('--query images[0].imageId.imageDigest --output text', calls)
        self.assertIn(f'cosign verify --key awskms:///alias/openbank-cosign-signing {IMAGE}@{DIGEST}', calls)
        self.assertIn(f'cosign verify-attestation --key awskms:///alias/openbank-cosign-signing --type cyclonedx {IMAGE}@{DIGEST}', calls)

    def test_absent_wrong_or_denied_registry_tag_stops_before_signature(self):
        for returned, status in (('None', '0'), ('', '0'), ('sha256:' + 'c' * 64, '0'), (DIGEST, '254')):
            with self.subTest(returned=returned, status=status):
                run, calls = self.run_proof(returned, status)
                self.assertNotEqual(run.returncode, 0)
                self.assertNotIn('cosign', calls)

    def test_signature_failure_still_refuses_exact_registry_tag(self):
        run, calls = self.run_proof(DIGEST, cosign_status='1')
        self.assertNotEqual(run.returncode, 0)
        self.assertIn('cosign verify ', calls)
        self.assertNotIn('cosign verify-attestation ', calls)


if __name__ == '__main__':
    unittest.main()
