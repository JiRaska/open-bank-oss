# SPDX-License-Identifier: Apache-2.0
import copy
import contextlib
import io
import json
import urllib.error
import os
from urllib.error import HTTPError
import unittest
from unittest.mock import MagicMock, patch
from urllib.parse import parse_qsl, urlsplit

from read_pact_pair import MAX_BYTES, NoRedirect, main, matrix_url, verdict

PINS = ("openbank-consumer", "a" * 40, "openbank-provider", "b" * 40)
LINK = {"_links": {"self": {"href": "https://example.test/result"}}}
ROW = {
    "consumer": {"name": PINS[0], "version": {"number": PINS[1]}},
    "provider": {"name": PINS[2], "version": {"number": PINS[3]}},
    "pact": LINK,
    "verificationResult": {"success": True, **LINK},
}

class MatrixTest(unittest.TestCase):
    def test_query_preserves_pair_order_and_explicit_versions(self):
        query = urlsplit(matrix_url("https://example.test/root", *PINS)).query
        self.assertEqual(parse_qsl(query), [
            ("q[][pacticipant]", PINS[0]), ("q[][version]", PINS[1]),
            ("q[][pacticipant]", PINS[2]), ("q[][version]", PINS[3]), ("latestby", "cvpv"),
        ])

    def test_reject_credentials_in_broker_url_and_abbreviated_version(self):
        with self.assertRaises(ValueError):
            matrix_url("https://user:secret@example.test", *PINS)
        with self.assertRaises(ValueError):
            matrix_url("https://example.test", PINS[0], "aaa", *PINS[2:])

    def test_success_requires_an_exact_successful_row(self):
        self.assertIs(verdict({"matrix": [ROW], "summary": {"deployable": True}}, *PINS), True)
        self.assertIsNone(verdict({"matrix": [], "summary": {"deployable": True}}, *PINS))
        self.assertIsNone(verdict({"matrix": [ROW], "summary": {"deployable": "true"}}, *PINS))

    def test_wrong_version_foreign_or_ignored_row_refuses(self):
        foreign = copy.deepcopy(ROW)
        foreign["provider"]["version"]["number"] = "c" * 40
        for rows in ([foreign], [ROW, foreign], [dict(ROW, ignored=True)], [dict(ROW, ignored=None)], [dict(ROW, ignored="false")]):
            with self.subTest(rows=rows):
                self.assertIsNone(verdict({"matrix": rows, "summary": {"deployable": True}}, *PINS))

    def test_unknown_result_cannot_pass(self):
        for result in (None, {}, {"success": "true", **LINK}):
            with self.subTest(result=result):
                self.assertIsNone(verdict({"matrix": [dict(ROW, verificationResult=result)], "summary": {"deployable": True}}, *PINS))

    def test_evidence_links_must_be_strings(self):
        for href in ("", "  ", True, {}, None):
            bad_link = {"_links": {"self": {"href": href}}}
            for row in (dict(ROW, pact=bad_link), dict(ROW, verificationResult={"success": True, **bad_link})):
                self.assertIsNone(verdict({"matrix": [row], "summary": {"deployable": True}}, *PINS))

    def test_exact_failure_reported(self):
        row = dict(ROW, verificationResult={"success": False, **LINK})
        self.assertIs(verdict({"matrix": [row], "summary": {"deployable": False}}, *PINS), False)

class BrokerReadTest(unittest.TestCase):
    def run_with_opener(self, opener):
        env = {"PACT_BROKER_URL": "https://example.test", "PACT_BROKER_USERNAME": "user",
               "PACT_BROKER_PASSWORD": "synthetic-secret"}
        output = io.StringIO()
        with patch.dict("os.environ", env, clear=True), patch("sys.argv", ["read", *PINS]):
            with patch("urllib.request.build_opener", return_value=opener), contextlib.redirect_stdout(output):
                code = main()
        self.assertNotIn("synthetic-secret", output.getvalue())
        return code, output.getvalue().strip()

    def test_real_request_object_is_get_and_response_is_bounded(self):
        opener = MagicMock()
        response = opener.open.return_value.__enter__.return_value
        response.read.return_value = json.dumps({"matrix": [ROW], "summary": {"deployable": True}}).encode()
        self.assertEqual(self.run_with_opener(opener), (0, "PACT_PAIR_VERIFIED"))
        request = opener.open.call_args.args[0]
        self.assertEqual(request.get_method(), "GET")
        response.read.assert_called_once_with(MAX_BYTES + 1)

    def test_auth_denial_and_redirect_do_not_parse_or_expose_body(self):
        for code in (401, 302):
            opener = MagicMock()
            opener.open.side_effect = urllib.error.HTTPError("https://example.test", code, "", {}, None)
            self.assertEqual(self.run_with_opener(opener), (2, f"PACT_PAIR_UNPROVEN (HTTP {code})"))

    def test_oversized_response_stays_unproven(self):
        opener = MagicMock()
        opener.open.return_value.__enter__.return_value.read.return_value = b" " * (MAX_BYTES + 1)
        self.assertEqual(self.run_with_opener(opener), (2, "PACT_PAIR_UNPROVEN"))

UUID = "12345678-9abc-1234-9abc-123456789abc"
OTHER = "01234567-9abc-1234-9abc-123456789abc"
ENV = {"uuid": UUID, "name": "sandbox"}
RECORD = {"_embedded": {"pacticipant": {"name": PINS[2]}, "version": {"number": PINS[3]}}}
MATRIX = {"matrix": [ROW], "summary": {"deployable": True}}
FAILED = {"matrix": [dict(ROW, verificationResult=dict(ROW["verificationResult"], success=False))]}

def environments(*rows):
    return {"_embedded": {"environments": list(rows)}}

def deployments(*rows):
    return {"_embedded": {"deployedVersions": list(rows)}}

E, D = environments(ENV), deployments(RECORD)

class SandboxTests(unittest.TestCase):
    def replay(self, documents):
        output = io.StringIO()
        env = dict(PACT_BROKER_URL="https://example.test", PACT_BROKER_USERNAME="user",
                   PACT_BROKER_PASSWORD="fixture-secret")
        argv = ["reader", *PINS, "--require-current-sandbox-provider"]
        diagnostics = io.StringIO()
        side = [document if isinstance(document, Exception)
                else io.BytesIO(json.dumps(document).encode())
                for document in documents]
        with patch.dict(os.environ, env, clear=True), patch("sys.argv", argv), \
                patch("urllib.request.build_opener") as build, contextlib.redirect_stdout(output), \
                contextlib.redirect_stderr(diagnostics):
            opener = build.return_value
            opener.open.side_effect = side
            status = main()
        self.assertEqual(diagnostics.getvalue(),
                         "PACT_PAIR_SCOPE: recorded sandbox provider matched before and after the matrix read\n"
                         if status in (0, 1) else "")
        self.assertIsInstance(build.call_args.args[0], NoRedirect)
        self.assertEqual(opener.open.call_count, len(documents))
        self.assertTrue(all(call.kwargs == {"timeout": 12} for call in opener.open.call_args_list))
        return status, output.getvalue(), [call.args[0].selector for call in opener.open.call_args_list]

    def test_exact_and_ordered(self):
        rc, output, paths = self.replay([E, D, MATRIX, E, D])
        self.assertEqual((rc, output), (0, "PACT_PAIR_VERIFIED\n"))
        self.assertEqual(paths[:2], ["/environments", f"/environments/{UUID}/deployed-versions/currently-deployed"])
        self.assertTrue(paths[2].startswith("/matrix?"))
        self.assertEqual(paths[:2], paths[3:])
        self.assertEqual(self.replay([E, D, FAILED, E, D])[:2], (1, "PACT_PAIR_FAILED\n"))

    def test_bad_evidence(self):
        wrong = deployments({"_embedded": {"pacticipant": {"name": PINS[2]},
                                           "version": {"number": "c" * 40}}})
        for docs in (
            [environments()], [environments(ENV, ENV)], [environments(dict(ENV, uuid="../x"))],
            [environments(dict(ENV, uuid=None))], [dict(E, _links={"next": {}})],
            [E, deployments()], [E, deployments(RECORD, RECORD)], [E, wrong],
            [E, deployments(None)], [E, dict(D, _links={"next": {}})],
            [E, D, {"matrix": []}], [E, D, MATRIX, E, wrong],
            [E, D, MATRIX, environments(dict(ENV, uuid=OTHER)), D],
            [E, D, MATRIX, environments(ENV, ENV)],
        ):
            with self.subTest(docs=docs):
                self.assertEqual(self.replay(docs)[:2], (2, "PACT_PAIR_UNPROVEN\n"))

    def test_redirect_is_redacted_and_terminal(self):
        refusal = HTTPError("https://example.test/sensitive", 302, "fixture-secret", {}, None)
        self.assertEqual(self.replay([E, refusal])[:2], (2, "PACT_PAIR_UNPROVEN (HTTP 302)\n"))
        self.assertIsNone(NoRedirect().redirect_request(None, None, 302, "", {}, "https://other.invalid"))

if __name__ == "__main__":
    unittest.main()
