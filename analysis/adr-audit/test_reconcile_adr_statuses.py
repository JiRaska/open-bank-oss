import textwrap
import unittest

from reconcile_adr_statuses import CHANGES, UNCHANGED_REVIEW, apply_decision


BASE = textwrap.dedent(
    """\
    ---
    date: 2026-12-08
    decision-status: accepted
    delivery-status: planned
    authors: [Test]
    supersedes: []
    superseded-by: []
    delivery-repos: []
    tags: [docs]
    summary: "Fixture"
    ---

    # ADR-FIXTURE — Fixture

    ## Context

    Evidence.

    ## Compliance impact

    None.
    """
).replace("ADR-FIXTURE", "ADR-" + "9999")


class ApplyDecisionTest(unittest.TestCase):
    def test_partial_update_is_complete_and_idempotent(self):
        decision = {
            "after": "partial",
            "followup": "none — the mandatory second slice is not implemented",
            "note": "The first slice exists; the second remains unimplemented.",
            "checks": [
                "test -f docs/adr/SCHEMA.md && echo docs/adr/SCHEMA.md  # first slice",
                "git grep -n 'not-a-real-symbol' -- docs/adr/SCHEMA.md  # prints nothing",
            ],
        }
        updated = apply_decision(BASE, decision)
        self.assertIn("delivery-status: partial\n", updated)
        self.assertIn('followup: "none — the mandatory second slice is not implemented"\n', updated)
        self.assertIn("**Delivery audit (2026-12-08).** The first slice exists", updated)
        self.assertIn("## Delivery check\n\n```bash\n", updated)
        self.assertLess(updated.index("## Delivery check"), updated.index("## Compliance impact"))
        self.assertEqual(updated, apply_decision(updated, decision))

    def test_shipped_update_removes_obsolete_followup(self):
        source = BASE.replace(
            "delivery-status: planned",
            'delivery-status: partial\nfollowup: "#1 — obsolete tail"',
        )
        updated = apply_decision(
            source,
            {"after": "shipped", "note": "Both slices exist.", "checks": []},
        )
        self.assertIn("delivery-status: shipped\n", updated)
        self.assertNotIn("followup:", updated)

    def test_existing_delivery_section_is_reused(self):
        source = BASE.replace("## Context", "## Delivery check\n\nExisting prose.\n\n## Context")
        updated = apply_decision(
            source,
            {
                "after": "partial",
                "followup": "none — one required artifact remains absent",
                "note": "One artifact exists.",
                "checks": ["test -f docs/adr/SCHEMA.md && echo present  # artifact"],
            },
        )
        self.assertEqual(updated.count("## Delivery check"), 1)
        self.assertIn("Existing prose.\n\n```bash", updated)

    def test_existing_h3_delivery_section_is_normalized_for_the_generator(self):
        source = BASE.replace(
            "## Context",
            "### Delivery check\n\nOld prose.\n\n```bash\necho obsolete  # old check\n```\n\n### Detail\n\nKept.\n\n## Context",
        )
        updated = apply_decision(
            source,
            {
                "after": "partial",
                "followup": "none — one required artifact remains absent",
                "note": "One artifact exists.",
                "checks": ["echo current  # current check"],
            },
        )
        self.assertIn("## Delivery check\n", updated)
        self.assertNotIn("### Delivery check\n", updated)
        self.assertNotIn("echo obsolete", updated)
        self.assertIn("### Detail\n\nKept.", updated)
        self.assertEqual(updated.count("## Delivery check"), 1)

    def test_existing_bash_falsifiers_are_replaced_not_duplicated(self):
        source = BASE.replace(
            "## Context",
            "## Delivery check\n\nOld prose.\n\n```bash\necho obsolete  # old check\n```\n\n## Context",
        )
        updated = apply_decision(
            source,
            {
                "after": "partial",
                "followup": "none — one required artifact remains absent",
                "note": "One artifact exists.",
                "checks": ["echo current  # current check"],
            },
        )
        self.assertNotIn("echo obsolete", updated)
        self.assertIn("Old prose.\n\n```bash\necho current", updated)
        self.assertEqual(updated.count("```bash"), 1)


class ReviewCoverageTest(unittest.TestCase):
    def test_exact_reviewed_change_set_and_required_evidence(self):
        expected = set(
            "0208 0214 0221 0228 0229 0231 0238 0246 0251 0269 0277 0278 "
            "0282 0301 0310 0312 0324 0327 0328 0334 0336 0340 0341 0353 "
            "0366 0371 0372 0373 0374 0382 0388 0389 0392 0394 0397 0399 0400".split()
        )
        self.assertEqual(set(CHANGES), expected)
        for number, decision in CHANGES.items():
            with self.subTest(adr=number):
                self.assertTrue(decision["evidence"])
                self.assertTrue(decision["remaining_gap"] or decision["after"] == "shipped")
                self.assertTrue(decision["note"])
                self.assertTrue(decision["checks"])
                if decision["after"] == "partial":
                    self.assertTrue(decision["followup"])
                else:
                    self.assertNotIn("followup", decision)
        self.assertIn("0368", UNCHANGED_REVIEW)
        self.assertIn("PENDING_BUILD", UNCHANGED_REVIEW["0368"]["evidence"])


if __name__ == "__main__":
    unittest.main()
