#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock

spec = importlib.util.spec_from_file_location('pin_plan', Path(__file__).with_name('platform-image-pin-plan.py'))
plan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plan)
HOST = 'registry.example/openbank-pyrra'
IMAGE = 'openbank-pyrra'
SOURCE = 'a' * 12
OLD = 'sha256:' + 'b' * 64
NEW = 'sha256:' + 'c' * 64


def pin(number, attempt, digest=OLD, run_id=None, ordinal=True):
    # Batch and targeted dispatch share the exact source SHA yet produce separate digests.
    run_id = run_id or number + 100
    suffix = f'-n{number}' if ordinal else ''
    return f'      image: {HOST}:v0.10.2-{SOURCE}-r{run_id}-{attempt}{suffix}@{digest}'


class PinPlanTest(unittest.TestCase):
    def decide(self, documents, number=12, attempt=1, digest=NEW, resolve=None):
        resolve = resolve or Mock(return_value=1)
        return plan.decision('owner/repo', documents, HOST, IMAGE, digest, number, attempt, resolve)

    def test_batch_and_targeted_out_of_order(self):
        old = pin(10, 1)
        # Both can open against the same old base, but once the later generation lands,
        # a delayed earlier run on the SAME application SHA must refuse promotion.
        self.assertEqual(self.decide([old], number=11), 'promote')
        self.assertEqual(self.decide([old], number=12), 'promote')
        newer = pin(12, 1, NEW)
        self.assertEqual(self.decide([newer], number=11, digest=OLD), 'stale')
        self.assertEqual(self.decide([old, newer], number=11, digest=OLD), 'stale')

    def test_equal_digest_does_not_create_new_pin(self):
        self.assertEqual(self.decide([pin(10, 1, NEW), pin(11, 1, NEW)]), 'unchanged')
        self.assertEqual(self.decide([pin(11, 1, OLD), pin(11, 1, NEW)]), 'promote')
        self.assertEqual(self.decide([f'image: {HOST}:v0.10.2']), 'promote')
        resolver = Mock(side_effect=RuntimeError('expired run'))
        self.assertEqual(self.decide([pin(10, 1, NEW, ordinal=False)], resolve=resolver), 'unchanged')
        resolver.assert_not_called()

    def test_same_run_attempt_is_ordered(self):
        self.assertEqual(self.decide([pin(12, 2)], number=12, attempt=1), 'stale')
        self.assertEqual(self.decide([pin(12, 1)], number=12, attempt=2), 'promote')

    def test_legacy_generation_uses_authoritative_run_ordinal(self):
        resolve = Mock(return_value=20)
        old = pin(11, 1, run_id=99, ordinal=False)
        self.assertEqual(self.decide([old], number=12, resolve=resolve), 'stale')
        resolve.assert_called_once_with('owner/repo', SOURCE, 99, 1)
        with self.assertRaises(RuntimeError):
            self.decide([old], resolve=Mock(side_effect=RuntimeError('unreadable prior run')))

    def test_overlapping_proposals_conflict_after_newer_pin_merges(self):
        # The workflow compares live pins before creating a PR. If both proposals were created
        # concurrently on the same base, Git's existing exact merge check refuses their overlap.
        with tempfile.TemporaryDirectory() as name:
            root = Path(name)
            env = {**{key: value for key, value in os.environ.items() if not key.startswith('GIT_')},
                               'GIT_CONFIG_NOSYSTEM': '1', 'GIT_CONFIG_GLOBAL': os.devnull}

            def git(*args, check=True):
                return subprocess.run(['git', '-C', name, '-c', 'core.hooksPath=/dev/null',
                                       '-c', 'user.email=fixture@example.com', '-c', 'user.name=Fixture',
                                       '-c', 'commit.gpgsign=false', *args], env=env, check=check, capture_output=True)

            path = root / 'pyrra.yaml'
            git('init', '-q', '-b', 'main')
            path.write_text(pin(10, 1) + '\n')
            git('add', 'pyrra.yaml')
            git('commit', '-qm', 'base')
            git('checkout', '-qb', 'batch')
            path.write_text(pin(11, 1, OLD) + '\n')
            git('add', 'pyrra.yaml')
            git('commit', '-qm', 'batch pin')
            git('checkout', '-qb', 'targeted', 'main')
            path.write_text(pin(12, 1, NEW) + '\n')
            git('add', 'pyrra.yaml')
            git('commit', '-qm', 'targeted pin')
            git('checkout', '-q', 'main')
            git('merge', '--ff-only', 'targeted')
            conflict = git('merge', '--no-commit', '--no-ff', 'batch', check=False)
            self.assertNotEqual(conflict.returncode, 0)
            self.assertIn(b'CONFLICT', conflict.stdout)

    def test_split_marker_digest_and_tag(self):
        tag = f'v0.10.2-{SOURCE}-r110-1-n10'
        text = f'repository: {HOST}\ntag: "{tag}" # pin:{IMAGE}:tag\ndigest: "{NEW}" # pin:{IMAGE}:digest'
        self.assertEqual(self.decide([text]), 'unchanged')
        self.assertEqual(self.decide([text], number=9, digest=OLD), 'stale')
        self.assertEqual(self.decide([text.split('\ndigest:')[0]]), 'promote')
        together = f'tag: "{tag}@{NEW}" # pin:{IMAGE}:tag@digest'
        self.assertEqual(self.decide([together]), 'unchanged')


if __name__ == '__main__':
    unittest.main()
