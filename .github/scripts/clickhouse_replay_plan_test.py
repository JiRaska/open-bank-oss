#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Finite replay grammar and freshness regression tests; no database required."""
import tempfile
import unittest
from pathlib import Path
import clickhouse_replay_plan as plan


class ReplayPlanTest(unittest.TestCase):
    def test_quoted_semicolon_and_comments(self):
        self.assertEqual(plan.statements("-- ignored;\nSELECT 'a;\nb', 'it''s'; /* ; */"), ["SELECT 'a;\nb', 'it''s';"])

    def test_incomplete_input_rejected(self):
        for sql in ("SELECT 1", "SELECT 'x;", "/* unfinished", "/* nested /* */ SELECT 1;"):
            with self.subTest(sql=sql), self.assertRaises(plan.PlanError):
                plan.statements(sql)

    def test_known_relations_subquery_array_join(self):
        sql = "CREATE OR REPLACE VIEW openbank_analytics.v AS SELECT * FROM (SELECT * FROM OPENBANK_ANALYTICS.t) x LEFT JOIN openbank_analytics.u u ON x.id=u.id ARRAY JOIN splitByChar(',', x.a) a;"
        self.assertEqual(plan.view_dependencies(sql), {"openbank_analytics.t", "openbank_analytics.u"})

    def test_materialized_view_to_known_table_and_final_modifier(self):
        sql = (
            "CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.mv "
            "TO openbank_analytics.target AS SELECT * FROM openbank_analytics.source FINAL "
            "WHERE synthetic = 0;"
        )
        self.assertEqual(plan.view_dependencies(sql), {"openbank_analytics.source"})

    def test_unknown_relation_forms_rejected(self):
        for relation in ("missing_table", "other.table", "`openbank_analytics`.`t`", "numbers(10)", "openbank_analytics.t()", "openbank_analytics.t, missing", 'openbank_analytics.t AS "b", outside.secret', 'openbank_analytics.t FINAL AS b, outside.secret'):
            with self.subTest(relation=relation), self.assertRaises(plan.PlanError):
                plan.view_dependencies("CREATE OR REPLACE VIEW openbank_analytics.v AS SELECT * FROM " + relation + ";")

    def test_malformed_migration_filename_fails_closed(self):
        import shutil
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp)
            shutil.copytree(root / plan.SQL_DIRECTORY, fixture / plan.SQL_DIRECTORY)
            (fixture / plan.DIRECTORY).mkdir(parents=True)
            for name in (*plan.SUPPLEMENTS, plan.OBSOLETE):
                shutil.copyfile(root / plan.DIRECTORY / name, fixture / plan.DIRECTORY / name)
            (fixture / plan.SQL_DIRECTORY / "V18_bad_name.sql").write_text(
                "CREATE VIEW openbank_analytics.bad AS SELECT * FROM openbank_analytics.bronze_events;"
            )
            with self.assertRaisesRegex(plan.PlanError, "unsupported migration filename"):
                plan.compile_plan(fixture)

    def test_current_source_plan_is_fresh_and_single_statement(self):
        root = Path(__file__).resolve().parents[2]
        self.assertEqual(plan.check(root), [])
        compiled = plan.compile_plan(root)
        source_views = {
            match[1].lower()
            for source in (root / plan.SQL_DIRECTORY).glob("V*__*.sql")
            for sql in plan.statements(source.read_text())
            if (match := (plan.VIEW.match(sql) or plan.MATERIALIZED_VIEW.match(sql)))
        }
        compiled_views = [
            match[1].lower()
            for _, sql in compiled
            if (match := (plan.VIEW.match(sql) or plan.MATERIALIZED_VIEW.match(sql)))
        ]
        self.assertTrue(source_views)
        self.assertCountEqual(compiled_views, source_views)
        first_view = next(
            i for i, (_, sql) in enumerate(compiled) if plan.VIEW.match(sql) or plan.MATERIALIZED_VIEW.match(sql)
        )
        finalizers = [
            i for i, (_, sql) in enumerate(compiled)
            if " ".join(sql.split()).startswith("ALTER TABLE " + plan.PRODUCTION_EVIDENCE + " MODIFY TTL ")
        ]
        self.assertEqual(finalizers, [len(compiled) - 1])
        self.assertTrue(
            all(plan.VIEW.match(sql) or plan.MATERIALIZED_VIEW.match(sql) for _, sql in compiled[first_view:-1])
        )
        for _, sql in compiled:
            self.assertEqual(plan.statements(sql), [sql])
        self.assertTrue(any("ADD INDEX IF NOT EXISTS" in sql for _, sql in compiled))
        evidence_ddl = [sql for _, sql in compiled if plan.PRODUCTION_EVIDENCE in sql]
        self.assertEqual(len(evidence_ddl), 2)
        self.assertTrue(evidence_ddl[0].startswith("CREATE TABLE IF NOT EXISTS " + plan.PRODUCTION_EVIDENCE))
        self.assertIn("ENGINE = ReplacingMergeTree(evidence_version)", evidence_ddl[0])
        self.assertIn("ORDER BY (service, deployment_id)", evidence_ddl[0])
        self.assertIn("TTL toDateTime(exposed_at) + INTERVAL 13 MONTH", evidence_ddl[0])
        self.assertEqual(
            " ".join(evidence_ddl[1].split()),
            "ALTER TABLE " + plan.PRODUCTION_EVIDENCE
            + " MODIFY TTL toDateTime(exposed_at) + INTERVAL 13 MONTH;",
        )
        self.assertEqual(compiled[-1][1], evidence_ddl[1])

    def test_negative_source_extensions_fail_closed(self):
        import shutil
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp)
            shutil.copytree(root / plan.SQL_DIRECTORY, fixture / plan.SQL_DIRECTORY)
            (fixture / plan.DIRECTORY).mkdir(parents=True)
            for name in (*plan.SUPPLEMENTS, plan.OBSOLETE):
                shutil.copyfile(root / plan.DIRECTORY / name, fixture / plan.DIRECTORY / name)
            added = fixture / plan.SQL_DIRECTORY / 'V999__negative.sql'
            for sql in (
                'CREATE VIEW openbank_analytics.bad AS SELECT * FROM openbank_analytics.bad;',
                'CREATE VIEW openbank_analytics.bad AS SELECT * FROM openbank_analytics.missing;',
                'CREATE VIEW openbank_analytics.a AS SELECT * FROM openbank_analytics.b; CREATE VIEW openbank_analytics.b AS SELECT * FROM openbank_analytics.a;',
                'CREATE TABLE IF NOT EXISTS openbank_analytics.bad AS SELECT * FROM openbank_analytics.bronze_events;',
                'DROP TABLE openbank_analytics.bronze_events;',
                'ALTER TABLE openbank_analytics.bronze_events ADD COLUMN IF NOT EXISTS x UInt8, DROP COLUMN event_id;',
                'ALTER TABLE openbank_analytics.production_delivery_evidence MODIFY TTL toDateTime(exposed_at) + INTERVAL 13 MONTH;',
                'ALTER TABLE openbank_analytics.bronze_events ADD COLUMN IF NOT EXISTS x UInt8, DELETE WHERE 1;',
                'CREATE TABLE IF NOT EXISTS openbank_analytics.bad (x UInt8) ENGINE=MergeTree ORDER BY x AS WITH 1 AS x SELECT x;',
                'CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.bad TO openbank_analytics.missing AS SELECT * FROM openbank_analytics.bronze_events;',
                'CREATE MATERIALIZED VIEW IF NOT EXISTS openbank_analytics.bad TO openbank_analytics.bronze_events AS SELECT * FROM openbank_analytics.missing;',
            ):
                added.write_text(sql)
                with self.subTest(sql=sql), self.assertRaises(plan.PlanError):
                    plan.compile_plan(fixture)
            added.unlink()
            obsolete = fixture / plan.DIRECTORY / plan.OBSOLETE
            obsolete.write_text(obsolete.read_text().replace('SELECT', 'SELECT 999 AS unexpected,', 1))
            with self.assertRaises(plan.PlanError):
                plan.compile_plan(fixture)


    def test_supplemental_ttl_alter_is_exactly_allowlisted(self):
        import shutil
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp)
            shutil.copytree(root / plan.SQL_DIRECTORY, fixture / plan.SQL_DIRECTORY)
            (fixture / plan.DIRECTORY).mkdir(parents=True)
            for name in (*plan.SUPPLEMENTS, plan.OBSOLETE):
                shutil.copyfile(root / plan.DIRECTORY / name, fixture / plan.DIRECTORY / name)
            schema = fixture / plan.DIRECTORY / plan.SUPPLEMENTS[0]
            valid = "MODIFY TTL toDateTime(exposed_at) + INTERVAL 13 MONTH;"
            invalid_values = (
                "MODIFY TTL toDateTime(exposed_at) + INTERVAL 12 MONTH;",
                "MODIFY TTL toDateTime(exposed_at) + INTERVAL 13 MONTH DELETE WHERE 1;",
            )
            for invalid in invalid_values:
                original = schema.read_text()
                self.assertEqual(original.count(valid), 1)
                schema.write_text(original.replace(valid, invalid, 1))
                with self.subTest(sql=invalid), self.assertRaisesRegex(plan.PlanError, "unsupported supplemental TTL alteration"):
                    plan.compile_plan(fixture)
                schema.write_text(original)


if __name__ == '__main__':
    unittest.main()
