#!/usr/bin/env python3
"""Regression tests for the live developer-memory backup/restore identities."""

from pathlib import Path
import unittest


TF = (
    Path(__file__).resolve().parents[1]
    / "aws/envs/sandbox-platform/db-backups.tf"
).read_text()
NORMALIZED_TF = " ".join(TF.split())


class DeveloperMemoryBackupDeclarationsTest(unittest.TestCase):
    def test_backup_and_restore_pod_identities_remain_declared(self):
        self.assertIn(
            'developer-memory = { namespace = "developer-memory", sa = "developer-memory-db" }',
            NORMALIZED_TF,
        )
        self.assertIn(
            'developer-memory-restore = { namespace = "developer-memory", sa = "developer-memory-restore-test" }',
            NORMALIZED_TF,
        )

    def test_restore_read_policy_is_scoped_to_source_archive_and_restore_identity(self):
        self.assertIn('resource "aws_iam_role_policy" "developer_memory_restore_read"', TF)
        self.assertIn('sid       = "DeveloperMemoryRestoreListsSourceArchive"', TF)
        self.assertIn('sid       = "DeveloperMemoryRestoreReadsSourceArchive"', TF)
        self.assertIn('values   = ["developer-memory-restore-test"]', TF)
        self.assertIn('"${aws_s3_bucket.db_backups.arn}/developer-memory-db/*"', TF)
        self.assertNotIn('"${aws_s3_bucket.db_backups.arn}/*"', TF.split(
            'resource "aws_iam_role_policy" "developer_memory_restore_read"', 1
        )[-1])


if __name__ == "__main__":
    unittest.main()
