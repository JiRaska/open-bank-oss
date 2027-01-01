# SPDX-License-Identifier: Apache-2.0
"""Private in-memory exercise only. Nothing here issues a mandate, receipt or bank command."""

import sqlite3
import unittest

import test_pilot


class TrainingBook(unittest.TestCase):
    def setUp(self):
        # The database and the actor roster are local to this test function.
        pilot = test_pilot.IsolatedPilot(
            "test_invite_and_provision_only_pending_company"
        )
        self.addCleanup(pilot.doCleanups)
        pilot.setUp()
        pilot.enroll()
        self.actor, self.company = pilot.person, pilot.firm
        self.db = pilot.db
        self.db.executescript("""
            CREATE TABLE exercise (
                company TEXT PRIMARY KEY REFERENCES model_company(id),
                applicant TEXT NOT NULL REFERENCES invitations(person),
                version INTEGER NOT NULL CHECK(version>0), face INTEGER NOT NULL CHECK(face>0),
                advance INTEGER NOT NULL CHECK(advance>0 AND advance<face),
                fee INTEGER NOT NULL CHECK(fee>=0 AND advance+fee<face),
                proposer TEXT CHECK(proposer='fixture-proposer' AND proposer<>applicant),
                reviewer TEXT CHECK(reviewer IS NULL OR reviewer='fixture-reviewer' AND reviewer<>applicant
                                AND proposer IS NOT NULL AND reviewer<>proposer)
            );
            CREATE TABLE trial_entry (
                company TEXT PRIMARY KEY REFERENCES exercise(company),
                version INTEGER NOT NULL, kind TEXT NOT NULL CHECK(kind='SIMULATED')
            );
            CREATE TABLE trial_line (
                company TEXT NOT NULL REFERENCES trial_entry(company),
                account TEXT NOT NULL, czk_minor INTEGER NOT NULL, PRIMARY KEY(company,account)
            );
        """)
        with self.db:
            self.db.execute(
                """INSERT INTO exercise
                SELECT company, person, 1, 100000, 80000, 2000, NULL, NULL
                FROM invitations WHERE state='ENROLLED' AND person=?""",
                (self.actor,),
            )

    def propose(self, who):
        with self.db:
            self.db.execute(
                "UPDATE exercise SET proposer=? WHERE proposer IS NULL", (who,)
            )

    def decide(self, who, version):
        with self.db:
            if (
                self.db.execute(
                    """UPDATE exercise SET reviewer=? WHERE reviewer IS NULL AND version=?""",
                    (who, version),
                ).rowcount
                != 1
            ):
                raise ValueError("changed terms")

    def practice(self, actor, company, version):
        with self.db:
            (terms,) = self.db.execute(
                """SELECT face,advance,fee FROM exercise
                JOIN invitations USING(company) JOIN model_company ON model_company.id=exercise.company
                WHERE applicant=? AND company=? AND version=? AND applicant=person
                  AND invitations.state='ENROLLED' AND model_company.state='PENDING_KYB'
                  AND proposer IS NOT NULL AND reviewer IS NOT NULL""",
                (actor, company, version),
            ).fetchall()
            face, advance, fee = terms
            expected = sorted(
                [
                    ("receivable", face),
                    ("deposit", -advance),
                    ("fee", -fee),
                    ("training-holdback", -(face - advance - fee)),
                ]
            )
            if self.db.execute(
                "INSERT INTO trial_entry VALUES (?,?,'SIMULATED') ON CONFLICT DO NOTHING",
                (company, version),
            ).rowcount:
                self.db.executemany(
                    "INSERT INTO trial_line VALUES (?,?,?)",
                    [(company, item, amount) for item, amount in expected],
                )
            else:
                self.assertEqual(
                    self.db.execute(
                        "SELECT version FROM trial_entry WHERE company=?", (company,)
                    ).fetchone(),
                    (version,),
                )
            lines = self.db.execute(
                "SELECT account,czk_minor FROM trial_line WHERE company=? ORDER BY account",
                (company,),
            ).fetchall()
            self.assertEqual(lines, expected)
            self.assertEqual(sum(amount for _, amount in lines), 0)
            return lines

    def test_customer_never_approves_and_no_self_approval(self):
        with self.assertRaises(sqlite3.IntegrityError):
            self.propose(self.actor)
        with self.assertRaises(sqlite3.IntegrityError):
            self.decide("fixture-reviewer", 1)
        self.propose("fixture-proposer")
        for wrong in [self.actor, "fixture-proposer"]:
            with self.assertRaises(sqlite3.IntegrityError):
                self.decide(wrong, 1)
        with self.assertRaises(ValueError):
            self.practice(self.actor, self.company, 1)
        self.assertEqual(
            self.db.execute("SELECT count(*) FROM trial_entry").fetchone(), (0,)
        )

    def test_provision_to_simulated_book_and_retry(self):
        self.propose("fixture-proposer")
        with self.assertRaises(ValueError):
            self.decide("fixture-reviewer", 2)
        self.decide("fixture-reviewer", 1)
        for args in [
            (self.company, self.company, 1),
            (self.actor, self.actor, 1),
            (self.actor, self.company, 2),
        ]:
            with self.assertRaises(ValueError):
                self.practice(*args)
        lines = self.practice(self.actor, self.company, 1)
        self.assertEqual(lines, self.practice(self.actor, self.company, 1))
        self.assertEqual(
            dict(lines),
            dict(
                receivable=100000,
                deposit=-80000,
                fee=-2000,
                **{"training-holdback": -18000},
            ),
        )
        self.assertEqual(
            self.db.execute("SELECT count(*) FROM trial_entry").fetchone(), (1,)
        )
        self.assertEqual(
            self.db.execute("SELECT state FROM model_company").fetchone(),
            ("PENDING_KYB",),
        )
        self.assertEqual(
            self.db.execute("SELECT count(*) FROM trial_line").fetchone(), (4,)
        )
        self.db.execute("UPDATE exercise SET fee=fee+1")
        with self.assertRaises(AssertionError):
            self.practice(self.actor, self.company, 1)
