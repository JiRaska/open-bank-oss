#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Falsify legal design coverage and refusal of unsupported readiness claims."""
import contextlib
import copy
import datetime as dt
import importlib.util
import io
import json
import pathlib
import shutil
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).with_name("check-legal-process-contracts.py")
SPEC = importlib.util.spec_from_file_location("legal_process_contracts", SCRIPT)
CHECK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECK)
TODAY = dt.date(2026, 12, 2)


class LegalProcessContractsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        shutil.copytree(CHECK.ROOT / CHECK.DIRECTORY, self.root / CHECK.DIRECTORY)
        for shared in (CHECK.SCHEMA_PATH, CHECK.OBLIGATIONS, CHECK.CONTROLS, CHECK.CALENDARS):
            (self.root / shared).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(CHECK.ROOT / shared, self.root / shared)
        for path in (self.root / CHECK.DIRECTORY).glob("[A-Z][A-Z].json"):
            for source in json.loads(path.read_text())["sources"]:
                if source["kind"] == "architecture":
                    dest = self.root / source["ref"]
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_text("Synthetic architecture fixture\n")

    def path(self, country="DE"):
        return self.root / CHECK.DIRECTORY / f"{country}.json"

    def mutate(self, change, country="DE"):
        pack = json.loads(self.path(country).read_text())
        change(pack)
        self.path(country).write_text(json.dumps(pack))

    def rejects(self, fragment):
        with self.assertRaisesRegex(CHECK.ContractError, fragment):
            CHECK.inspect(self.root, TODAY)

    def cli(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = CHECK.main(["--root", str(self.root), *args])
        return code, out.getvalue(), err.getvalue()

    def test_real_contracts_cover_all_78_requirements(self):
        self.assertEqual(78, CHECK.inspect(CHECK.ROOT, TODAY))

    def test_default_success_is_design_only(self):
        code, out, err = self.cli()
        self.assertEqual(0, code, err)
        self.assertIn("SUBJECTS=78", out)
        self.assertIn("DESIGN_CONTRACTS_OK", out)
        self.assertNotIn("LEGAL_PROCESS_CONTRACTS_OK", out)

    def test_requested_readiness_never_passes_on_design_files(self):
        for countries in ("CZ", "SK", "DE", "CZ,SK,DE"):
            with self.subTest(countries=countries):
                code, out, err = self.cli("--require-jurisdictions", countries, "--require-evidence")
                self.assertEqual(1, code)
                self.assertIn("LEGAL_PROCESS_NOT_READY", err)
                self.assertNotIn("LEGAL_PROCESS_CONTRACTS_OK", out + err)

    def test_unknown_empty_and_duplicate_requested_countries_fail(self):
        for value in ("", "CZ,", "US", "cz", "CZ,CZ", "CZ, SK"):
            with self.subTest(value=value):
                self.assertEqual(1, self.cli("--require-jurisdictions", value)[0])

    def test_missing_root_and_missing_country_fail(self):
        self.path("SK").unlink()
        self.rejects("exactly CZ.json")
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(1, CHECK.main(["--root", str(self.root / "missing")]))

    def test_unknown_country_is_not_silently_ignored(self):
        shutil.copy(self.path(), self.path("US"))
        self.rejects("exactly CZ.json")

    def test_duplicate_json_keys_fail_before_parsing(self):
        source = self.path().read_text().replace('"schema_version": 1', '"schema_version": 1, "schema_version": 1')
        self.path().write_text(source)
        self.rejects("duplicate JSON key")

    def test_boolean_version_is_not_an_integer_version(self):
        self.mutate(lambda p: p.update(schema_version=True))
        self.rejects("schema_version")

    def test_unknown_fields_cannot_smuggle_ready_flag(self):
        self.mutate(lambda p: p.update(ready=True))
        self.rejects("expected fields")

    def test_runtime_status_or_date_cannot_claim_activation(self):
        original = self.path().read_text()
        for change, fragment in (({"state": "active"}, "only design"),
                                 ({"effective_from": "2026-11-15"}, "activation effective_from")):
            with self.subTest(change=change):
                self.path().write_text(original)
                self.mutate(lambda p: p.update(change))
                self.rejects(fragment)

    def test_requirement_omission_and_duplicate_are_rejected(self):
        original = self.path().read_text()
        self.mutate(lambda p: p["requirements"].pop())
        self.rejects("requirement coverage mismatch")
        self.path().write_text(original)
        self.mutate(lambda p: p["requirements"].append(copy.deepcopy(p["requirements"][0])))
        self.rejects("duplicate id")

    def test_mandatory_capability_cannot_be_declared_conditional(self):
        self.mutate(lambda p: p["requirements"][0].update(applies_when="joint-accounts-offered"))
        self.rejects("cannot be made conditional")

    def test_delivery_flag_does_not_substitute_for_execution_evidence(self):
        self.mutate(lambda p: p["requirements"][0].update(delivery="implemented"))
        self.rejects("delivery claims require")

    def test_missing_source_or_unresolved_reference_is_rejected(self):
        self.mutate(lambda p: p["requirements"][0].update(source_ids=["missing"]))
        self.rejects("unresolved source")

    def test_repository_reference_cannot_escape_checkout(self):
        self.mutate(lambda p: p["sources"][0].update(ref="../outside.md"))
        self.rejects("repository architecture reference")

    def test_source_credentials_are_not_accepted(self):
        self.mutate(lambda p: p["sources"][1].update(ref="https://synthetic:fixture@example.invalid/law"))
        self.rejects("without credentials")

    def test_missing_source_document_is_rejected(self):
        self.mutate(lambda p: p["sources"][0].update(ref="docs/adr/not-present.md"))
        self.rejects("repository architecture reference")

    def test_symlinked_contract_is_rejected(self):
        external = self.root / "external.json"
        self.path().rename(external)
        self.path().symlink_to(external)
        self.rejects("regular repository file")

    def test_future_research_date_is_not_approval(self):
        self.mutate(lambda p: p.update(reviewed_on="2027-01-01"))
        self.rejects("future")

    def test_invalid_dates_and_nonfinite_json_are_rejected(self):
        original = self.path().read_text()
        self.mutate(lambda p: p.update(reviewed_on="2026-02-30"))
        self.rejects("invalid date")
        self.path().write_text(original.replace('"revision": 1', '"revision": NaN'))
        self.rejects("invalid JSON")

    def test_wrong_types_fail_as_contract_errors_not_tracebacks(self):
        original = json.loads(self.path().read_text())
        for field in original:
            for invalid in (None, [], {}, True, 1):
                if field == "effective_from" and invalid is None:
                    continue
                if field in ("schema_version", "revision") and type(invalid) is int:
                    continue
                with self.subTest(field=field, invalid=invalid):
                    pack = copy.deepcopy(original)
                    pack[field] = invalid
                    self.path().write_text(json.dumps(pack))
                    self.rejects(".")

    def test_cz_requirement_without_statutory_source_fails(self):
        def drop(pack):
            req = next(r for r in pack["requirements"] if r["id"] == "priority-by-delivery-day")
            req["source_ids"] = ["architecture"]
        self.mutate(drop, "CZ")
        self.rejects("no statutory")

    def test_cz_provision_must_name_a_section(self):
        self.mutate(lambda p: p["requirements"][0].update(provision="the civil procedure code"), "CZ")
        self.rejects("concrete section")

    def test_cz_verification_state_is_closed(self):
        self.mutate(lambda p: p["requirements"][0].update(verification="assumed"), "CZ")
        self.rejects("verified or unverified")

    def test_cz_parameter_periods_must_be_contiguous(self):
        def gap(pack):
            pack["parameters"][1]["periods"][1]["valid_from"] = "2026-10-05"
        self.mutate(gap, "CZ")
        self.rejects("contiguous")

    def test_cz_parameter_must_cite_legislation(self):
        self.mutate(lambda p: p["parameters"][0]["periods"][0].update(source_id="no-such-source"), "CZ")
        self.rejects("legislation source")

    def test_cz_out_of_scope_cannot_shadow_a_requirement(self):
        self.mutate(lambda p: p["out_of_scope"].append({"id": "qualified-income", "reason": "not applicable here"}), "CZ")
        self.rejects("both in and out of scope")

    def test_cz_schema_id_is_pinned(self):
        self.mutate(lambda p: p.update(schema="urn:openbank:schema:jurisdiction-pack:2"), "CZ")
        self.rejects("schema must be")

    def test_cz_unknown_obligation_id_fails(self):
        self.mutate(lambda p: p["requirements"][0].update(obligations=["no-such-obligation"]), "CZ")
        self.rejects("unknown obligation ids")

    def test_cz_unknown_control_id_fails(self):
        self.mutate(lambda p: p["requirements"][0].update(controls=["no-such-control"]), "CZ")
        self.rejects("unknown control ids")

    def _deadline(self, pack):
        return next(r for r in pack["requirements"] if r["id"] == "protected-account-establishment")["deadline"]

    def test_cz_working_day_deadline_needs_known_or_pending_calendar(self):
        self.mutate(lambda p: self._deadline(p).update(calendar="NOWHERE"), "CZ")
        self.rejects("unknown calendar")

    def test_cz_working_day_deadline_without_calendar_fails(self):
        self.mutate(lambda p: self._deadline(p).update(calendar=None), "CZ")
        self.rejects("need a calendar id")

    def test_cz_unknown_deadline_rule_fails(self):
        self.mutate(lambda p: self._deadline(p).update(rule="whenever"), "CZ")
        self.rejects("unknown deadline rule")

    def test_cz_pending_calendar_that_exists_must_be_removed(self):
        self.mutate(lambda p: p["pending_calendars"].append({"id": "CERTIS", "follow_up": "already exists here"}), "CZ")
        self.rejects("exists; remove it")

    def test_cz_activation_claim_is_refused(self):
        claim = {"attestation_ref": "x", "approvals": [{"approver": "a", "signature": "s"}, {"approver": "b", "signature": "t"}]}
        self.mutate(lambda p: p.update(activation=claim), "CZ")
        self.rejects("four-eyes")

    def test_cz_effective_to_is_refused_in_design(self):
        self.mutate(lambda p: p.update(effective_to="2027-01-01"), "CZ")
        self.rejects("effective_to")

    def test_stale_manifest_fails(self):
        self.mutate(lambda p: p["requirements"][0].update(expected=p["requirements"][0]["expected"] + " Edited."), "CZ")
        self.rejects("canonical sha256")

    def test_manifest_hash_is_canonical_not_byte_level(self):
        pack = json.loads(self.path("CZ").read_text())
        self.path("CZ").write_text(json.dumps(pack, indent=7, sort_keys=False))
        self.assertEqual(78, CHECK.inspect(self.root, TODAY))

    def test_readiness_lists_unverified_points(self):
        code, _, err = self.cli("--require-evidence")
        self.assertEqual(1, code)
        self.assertIn("LEGAL_PROCESS_UNVERIFIED=", err)
        self.assertIn("CZ.tax-enforcement", err)

    def test_cz_wrong_types_fail_as_contract_errors_not_tracebacks(self):
        original = self.path("CZ").read_text()
        bad_values = ([["x"]], [{}], None, 5, {"a": 1}, "\ud800")
        targets = [
            ("requirements", 0, "obligations"), ("requirements", 0, "controls"), ("requirements", 0, "verification"),
            ("requirements", 0, "deadline"), ("requirements", 0, "source_ids"), ("requirements", 0, "provision"),
            ("parameters", 0, "periods"), ("lists", 0, "entries"), ("lists", 0, "source_id"),
            ("lists", 0, "verification"), ("pending_calendars", 0, "id"),
        ]
        for collection, index, key in targets:
            for value in bad_values:
                if key == "deadline" and value is None:
                    continue  # null deadline is valid: not every requirement has one
                with self.subTest(target=(collection, key), value=value):
                    self.path("CZ").write_text(original)
                    self.mutate(lambda p: p[collection][index].__setitem__(key, value), "CZ")
                    with self.assertRaises(CHECK.ContractError):
                        CHECK.inspect(self.root, TODAY)
        for key in ("parameters", "lists", "pending_calendars", "out_of_scope", "requirements", "sources"):
            for value in (None, 5, "x", {}):
                with self.subTest(top=key, value=value):
                    self.path("CZ").write_text(original)
                    self.mutate(lambda p: p.__setitem__(key, value), "CZ")
                    with self.assertRaises(CHECK.ContractError):
                        CHECK.inspect(self.root, TODAY)
        deadline = {"rule": ["working-days-after"], "amount": 5, "anchor": "x", "calendar": ["CERTIS"],
                    "zone": "Europe/Prague", "verification": "verified"}
        self.path("CZ").write_text(original)
        self.mutate(lambda p: p["requirements"][0].update(deadline=deadline), "CZ")
        self.rejects("deadline rule")

    def test_cz_pending_calendar_id_follows_schema_and_is_unique(self):
        original = self.path("CZ").read_text()
        self.mutate(lambda p: p["pending_calendars"][0].update(id="cz-statutory"), "CZ")
        self.rejects("schema pattern")
        self.path("CZ").write_text(original)
        self.mutate(lambda p: p["pending_calendars"].append(dict(p["pending_calendars"][0])), "CZ")
        self.rejects("duplicate pending calendar")

    def test_cz_parameter_period_must_cite_legislation(self):
        self.mutate(lambda p: p["parameters"][1]["periods"][0].update(source_id="architecture"), "CZ")
        self.rejects("legislation source")

    def test_write_manifest_refuses_a_malformed_pack(self):
        before = (self.root / CHECK.MANIFEST).read_text()
        self.mutate(lambda p: p["requirements"][0].update(controls=["no-such-control"]), "CZ")
        code, _, err = self.cli("--write-manifest")
        self.assertEqual(1, code)
        self.assertIn("unknown control ids", err)
        self.assertEqual(before, (self.root / CHECK.MANIFEST).read_text())

    def test_readiness_reports_derived_points_separately(self):
        code, _, err = self.cli("--require-evidence")
        self.assertEqual(1, code)
        self.assertIn("LEGAL_PROCESS_DERIVED=", err)
        self.assertIn("CZ.outbox-and-recovery", err)

    def test_requirement_owner_wrong_type_fails_cleanly(self):
        self.mutate(lambda p: p["requirements"][0].update(owner=[]))
        self.rejects("unknown operational owner")


if __name__ == "__main__":
    unittest.main(verbosity=2)
