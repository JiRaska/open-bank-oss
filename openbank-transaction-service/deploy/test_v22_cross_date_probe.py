#!/usr/bin/env python3

import importlib.util
import pathlib
import sys
import unittest
import uuid

MODULE_PATH = pathlib.Path(__file__).with_name("probe_v22_cross_date.py")
SPEC = importlib.util.spec_from_file_location("probe_v22_cross_date", MODULE_PATH)
assert SPEC and SPEC.loader
probe = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = probe
SPEC.loader.exec_module(probe)


class V22CrossDateProbeTest(unittest.TestCase):
    def setUp(self):
        self.schema = f"v22_acceptance_{uuid.uuid4().hex}"
        self.key = str(uuid.uuid4())

    def test_setup_executes_reviewed_v22_only_inside_generated_schema(self):
        migration = probe.migration_bytes().decode()
        sql = probe.build_setup_sql(self.schema, migration)
        self.assertIn(f"CREATE SCHEMA {self.schema};", sql)
        self.assertIn(f"SET search_path TO {self.schema};", sql)
        self.assertIn(migration, sql)
        self.assertNotIn("public.transactions", sql)
        self.assertNotIn("transaction_outbox", sql)
        self.assertNotIn("flyway_schema_history", sql)

    def test_contenders_share_key_but_use_different_years_and_ids(self):
        winner = str(uuid.uuid4())
        loser = str(uuid.uuid4())
        first = probe.build_first_sql(self.schema, self.key, winner)
        second = probe.build_contender_sql(self.schema, self.key, loser)
        self.assertIn(f"('{self.key}', '{winner}', '2025-01-02')", first)
        self.assertIn(f"('{self.key}', '{loser}', '2026-01-02')", second)
        self.assertIn("pg_backend_pid", first)
        self.assertIn("VERBOSITY verbose", second)
        self.assertNotEqual(winner, loser)

    def test_schema_identifier_is_not_caller_controlled_sql(self):
        for unsafe in (
            "public",
            "v22_acceptance_bad;DROP SCHEMA public CASCADE",
            "../public",
        ):
            with self.subTest(unsafe=unsafe), self.assertRaises(ValueError):
                probe.build_setup_sql(unsafe, "SELECT 1;")

    def test_public_safety_check_is_read_only(self):
        source = MODULE_PATH.read_text()
        self.assertIn("SELECT count(*) FROM public.transactions", source)
        self.assertNotIn("INSERT INTO public.transactions", source)
        self.assertNotIn("flyway repair", source.lower())


if __name__ == "__main__":
    unittest.main()
