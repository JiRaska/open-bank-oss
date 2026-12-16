#!/usr/bin/env python3
"""Structural regression tests for developer-memory backup/restore identities."""

import ast
from pathlib import Path
import re
import unittest


TF = (
    Path(__file__).resolve().parents[1]
    / "aws/envs/sandbox-platform/db-backups.tf"
).read_text()


def _matching_delimiter(source, opening):
    """Return the matching delimiter, ignoring strings and HCL comments."""
    pairs = {"{": "}", "[": "]"}
    closing = pairs[source[opening]]
    depth = 0
    index = opening
    while index < len(source):
        char = source[index]
        if char == '"':
            index += 1
            while index < len(source):
                if source[index] == "\\":
                    index += 2
                elif source[index] == '"':
                    break
                else:
                    index += 1
        elif source.startswith(("#", "//"), index):
            newline = source.find("\n", index)
            index = len(source) if newline == -1 else newline
        elif source.startswith("/*", index):
            end = source.find("*/", index + 2)
            if end == -1:
                raise AssertionError("unterminated HCL block comment")
            index = end + 1
        elif char == source[opening]:
            depth += 1
        elif char == closing:
            depth -= 1
            if depth == 0:
                return index
        index += 1
    raise AssertionError("unterminated HCL expression")


def _blocks(source, header):
    """Extract complete HCL blocks selected by an anchored header pattern."""
    found = []
    for match in re.finditer(header, source, re.MULTILINE):
        opening = source.find("{", match.start(), match.end())
        found.append(source[opening + 1 : _matching_delimiter(source, opening)])
    return found


def _one_block(source, header):
    blocks = _blocks(source, header)
    if len(blocks) != 1:
        raise AssertionError(f"expected exactly one {header!r} block, found {len(blocks)}")
    return blocks[0]


def _attribute(source, name, *, normalize=True):
    """Read one complete HCL attribute expression from a block body."""
    matches = list(
        re.finditer(rf"(?:^|,)\s*{re.escape(name)}\s*=\s*", source, re.MULTILINE)
    )
    if len(matches) != 1:
        raise AssertionError(f"expected one {name!r} attribute, found {len(matches)}")
    start = matches[0].end()
    if source[start] in "{[":
        end = _matching_delimiter(source, start) + 1
    else:
        end = source.find("\n", start)
        if end == -1:
            end = len(source)
        comma = source.find(",", start, end)
        if comma != -1:
            end = comma
    expression = source[start:end]
    return " ".join(expression.split()) if normalize else expression


def _string_list(source, name):
    expression = _attribute(source, name)
    value = ast.literal_eval(expression)
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise AssertionError(f"{name!r} is not a list of literal strings: {expression}")
    return value


def _statements(policy):
    statements = _blocks(policy, r"^\s*statement\s*\{")
    by_sid = {}
    for statement in statements:
        sid = ast.literal_eval(_attribute(statement, "sid"))
        if sid in by_sid:
            raise AssertionError(f"duplicate statement SID: {sid}")
        by_sid[sid] = statement
    return by_sid


def _conditions(statement):
    conditions = {}
    for condition in _blocks(statement, r"^\s*condition\s*\{"):
        key = (ast.literal_eval(_attribute(condition, "test")),
               ast.literal_eval(_attribute(condition, "variable")))
        if key in conditions:
            raise AssertionError(f"duplicate condition: {key}")
        conditions[key] = _string_list(condition, "values")
    return conditions


class DeveloperMemoryBackupDeclarationsTest(unittest.TestCase):
    def test_backup_and_restore_pod_identities_use_the_fleet_association(self):
        cluster_blocks = [
            block
            for block in _blocks(TF, r"^\s*locals\s*\{")
            if re.search(r"^\s*db_backup_clusters\s*=", block, re.MULTILINE)
        ]
        self.assertEqual(len(cluster_blocks), 1)
        cluster_map = _attribute(cluster_blocks[0], "db_backup_clusters", normalize=False)
        for entry, namespace, service_account in (
            ("developer-memory", "developer-memory", "developer-memory-db"),
            ("developer-memory-restore", "developer-memory", "developer-memory-restore-test"),
        ):
            entry_body = _one_block(
                cluster_map,
                rf"^\s*{re.escape(entry)}\s*=\s*\{{",
            )
            self.assertEqual(ast.literal_eval(_attribute(entry_body, "namespace")), namespace)
            self.assertEqual(ast.literal_eval(_attribute(entry_body, "sa")), service_account)

        association = _one_block(
            TF,
            r'^\s*resource\s+"aws_eks_pod_identity_association"\s+"db_backups_fleet"\s*\{',
        )
        self.assertEqual(_attribute(association, "for_each"), "local.db_backup_clusters")
        self.assertEqual(_attribute(association, "namespace"), "each.value.namespace")
        self.assertEqual(_attribute(association, "service_account"), "each.value.sa")
        self.assertEqual(_attribute(association, "role_arn"), "aws_iam_role.db_backups.arn")

    def test_restore_policy_contains_only_the_two_required_read_only_statements(self):
        policy = _one_block(
            TF,
            r'^\s*data\s+"aws_iam_policy_document"\s+"developer_memory_restore_read"\s*\{',
        )
        statements = _statements(policy)
        self.assertEqual(
            set(statements),
            {
                "DeveloperMemoryRestoreListsSourceArchive",
                "DeveloperMemoryRestoreReadsSourceArchive",
            },
        )
        listing = statements["DeveloperMemoryRestoreListsSourceArchive"]
        reading = statements["DeveloperMemoryRestoreReadsSourceArchive"]
        self.assertEqual(
            _string_list(listing, "actions"),
            ["s3:ListBucket", "s3:GetBucketLocation"],
        )
        self.assertEqual(_string_list(reading, "actions"), ["s3:GetObject"])
        self.assertEqual(
            _attribute(listing, "resources"),
            "[aws_s3_bucket.db_backups.arn]",
        )
        self.assertEqual(
            _attribute(reading, "resources"),
            '["${aws_s3_bucket.db_backups.arn}/developer-memory-db/*"]',
        )

    def test_both_restore_statements_require_the_exact_identity_and_source_prefix(self):
        policy = _one_block(
            TF,
            r'^\s*data\s+"aws_iam_policy_document"\s+"developer_memory_restore_read"\s*\{',
        )
        identity_conditions = {
            ("StringEquals", "aws:PrincipalTag/kubernetes-service-account"): [
                "developer-memory-restore-test"
            ],
            ("StringEquals", "aws:PrincipalTag/kubernetes-namespace"): ["developer-memory"],
        }
        for statement in _statements(policy).values():
            self.assertEqual(
                {
                    key: value
                    for key, value in _conditions(statement).items()
                    if key in identity_conditions
                },
                identity_conditions,
            )

        listing = _statements(policy)["DeveloperMemoryRestoreListsSourceArchive"]
        self.assertEqual(
            _conditions(listing)[("StringLike", "s3:prefix")],
            ["developer-memory-db", "developer-memory-db/*"],
        )
        reading = _statements(policy)["DeveloperMemoryRestoreReadsSourceArchive"]
        self.assertNotIn(("StringLike", "s3:prefix"), _conditions(reading))

    def test_restore_policy_is_attached_to_the_shared_backup_role(self):
        attachment = _one_block(
            TF,
            r'^\s*resource\s+"aws_iam_role_policy"\s+"developer_memory_restore_read"\s*\{',
        )
        self.assertEqual(
            ast.literal_eval(_attribute(attachment, "name")),
            "developer-memory-restore-read",
        )
        self.assertEqual(_attribute(attachment, "role"), "aws_iam_role.db_backups.id")
        self.assertEqual(
            _attribute(attachment, "policy"),
            "data.aws_iam_policy_document.developer_memory_restore_read.json",
        )


if __name__ == "__main__":
    unittest.main()
