#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
# See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
"""A merge batch builds once and builds everything: real git histories, no network."""
from __future__ import annotations

import importlib.util
import io
import json
import os
import re
import shutil
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import Mock, patch

import yaml

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("batch", Path(__file__).with_name("service-ci-main-batch.py"))
BATCH = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BATCH)
RULES = BATCH.RULE_FILES
# Selects the top-level directory of every path in HEAD~1..HEAD, the range the real selector reads.
FAKE_SELECTOR = ('git diff --name-only HEAD~1 HEAD | { grep -o "^openbank-[a-z]*" || true; } | sort -u '
                 '| tr "\\n" " " > "$SELECT_OUT/changed.txt"\n')
A, B, C = "openbank-aaa/src/A.kt", "openbank-bbb/src/B.kt", "openbank-ccc/src/C.kt"


def load_resolver():
    path = Path(__file__).with_name("verify-successful-service-ci.py")
    spec = importlib.util.spec_from_file_location("resolver", path)
    resolver = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(resolver)
    return resolver


class Batch(unittest.TestCase):
    def setUp(self):
        # The gate runner exports GIT_INDEX_FILE; it must not reach a sandbox repository.
        clean = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        clean.update({"GIT_CONFIG_GLOBAL": "/dev/null", "GIT_CONFIG_NOSYSTEM": "1"})
        for patcher in (patch.dict(os.environ, clean, clear=True),
                        # A stand-in, not the shared module: subprocess sleeps through that one.
                        patch.object(BATCH, "time", Mock(time=Mock(return_value=0)))):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.repo = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.repo, ignore_errors=True)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.repo)
        BATCH.git("init", "-q", "-b", "main")
        self.now = 1_800_000_000
        self.commit(3600, *RULES, BATCH.SELECTOR, "README.md")

    def commit(self, gap, *paths, delete=()):
        self.now += gap
        for path in paths:
            target = self.repo / path
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open("a") as stream:
                stream.write(FAKE_SELECTOR if path == BATCH.SELECTOR else f"{self.now}\n")
        for path in delete:
            (self.repo / path).unlink()
        BATCH.git("add", "-A")
        when = f"{self.now} +0000"
        BATCH.git("-c", "user.name=t", "-c", "user.email=t@invalid", "commit", "-q", "-m", "x",
                  env={**os.environ, "GIT_AUTHOR_DATE": when, "GIT_COMMITTER_DATE": when})
        sha = BATCH.git("rev-parse", "HEAD").strip()
        BATCH.git("update-ref", BATCH.MAIN, sha)
        BATCH._chain.cache_clear()
        return sha

    def run_scope(self, sha, own, child_runs=True):
        with patch.object(BATCH, "child_has_run", return_value=child_runs), redirect_stdout(io.StringIO()):
            return BATCH.scope(set(own), sha)

    def test_service_changed_only_in_an_earlier_commit_is_built_by_the_tip(self):
        first, second, tip = self.commit(3600, A), self.commit(8, B), self.commit(9, C)
        self.assertEqual(self.run_scope(first, ["openbank-aaa"]), (True, set()))
        self.assertEqual(self.run_scope(second, ["openbank-bbb"]), (True, set()))
        self.assertEqual(self.run_scope(tip, ["openbank-ccc"]),
                         (False, {"openbank-aaa", "openbank-bbb", "openbank-ccc"}))

    def test_a_run_that_built_is_deployed_even_if_its_successor_never_runs(self):
        first = self.commit(3600, A)
        self.commit(8, B)
        later = self.commit(BATCH.GAP_SECONDS + 1, C)
        run = {"head_sha": first, "id": 7, "run_attempt": 1}
        for built, want in ((True, [A]), (False, [])):
            with patch.object(BATCH, "run_built_services", return_value=built):
                commit = BATCH.handoff_commit(first, run)
            self.assertEqual(BATCH.git("diff", "--name-only", f"{commit}~1", commit).split(), want)
        self.assertEqual(BATCH.handoff_commit(later, {**run, "head_sha": later}), later)
        with self.assertRaises(ValueError):
            BATCH.handoff_commit(first, {**run, "head_sha": later})

    def test_only_a_successful_build_job_shows_that_a_run_built(self):
        name = "build (openbank-aaa) / openbank-aaa (build)"
        filler = [{"name": "x", "conclusion": "success"}] * 100
        for pages, want in (([[{"name": name, "conclusion": "success"}]], True),
                            ([filler, [{"name": name, "conclusion": "success"}]], True),
                            ([[{"name": name, "conclusion": "skipped"}]], False),
                            ([[{"name": "Not selected (build)", "conclusion": "success"}]], False)):
            with self.subTest(want=want, pages=len(pages)), \
                    patch.object(BATCH, "_api", side_effect=lambda _p, page, p=pages, **_k: {"jobs": p[page - 1]}):
                self.assertIs(BATCH.run_built_services(7, 1), want)
        with patch.object(BATCH, "_api", side_effect=OSError("down")), self.assertRaises(OSError):
            BATCH.run_built_services(7, 1)

    def test_the_run_waits_and_fetches_before_it_decides(self):
        # A successor that reaches main only while this run waits must still be seen.
        first = self.commit(3600, A)
        tip = self.commit(8, B)
        BATCH.git("update-ref", BATCH.MAIN, first)
        BATCH.git("remote", "add", "origin", str(self.repo))
        BATCH.git("checkout", "-q", "--detach", first)
        output = self.repo / "out"
        for own, deferred in ((["openbank-aaa"], "true"), ([], "false")):
            BATCH.git("update-ref", BATCH.MAIN, first)
            BATCH._chain.cache_clear()
            output.write_text("")
            env = {"OWN_SERVICES": json.dumps(own), "GITHUB_OUTPUT": str(output)}
            with patch.dict(os.environ, env), patch.object(BATCH, "child_has_run", return_value=True) as asked, \
                    patch.object(BATCH, "time", Mock(time=Mock(return_value=self.now - 7))) as clock, \
                    redirect_stdout(io.StringIO()):
                self.assertEqual(BATCH.main(["scope"]), 0)
            clock.sleep.assert_called_once_with(BATCH.SETTLE_SECONDS - 1)
            asked.assert_called_once_with(tip)
            self.assertEqual(output.read_text().split(), [f"deferred={deferred}", "services=[]", "any=false"])

    def test_a_tip_that_builds_nothing_itself_still_builds_the_batch(self):
        self.commit(3600, A)
        tip = self.commit(8, "docs/x.md")
        self.assertEqual(self.run_scope(tip, []), (False, {"openbank-aaa"}))

    def test_separate_merges_keep_their_own_runs(self):
        first, second = self.commit(3600, A), self.commit(BATCH.GAP_SECONDS + 1, B)
        self.assertEqual(self.run_scope(first, ["openbank-aaa"]), (False, {"openbank-aaa"}))
        self.assertEqual(self.run_scope(second, ["openbank-bbb"]), (False, {"openbank-bbb"}))

    def test_missing_successor_run_builds_here_and_there(self):
        first, tip = self.commit(3600, A), self.commit(8, B)
        self.assertEqual(self.run_scope(first, ["openbank-aaa"], child_runs=False), (False, {"openbank-aaa"}))
        self.assertEqual(self.run_scope(tip, ["openbank-bbb"]), (False, {"openbank-aaa", "openbank-bbb"}))

    def test_commits_with_their_own_exact_proof_do_not_defer(self):
        for path in ("pacts/openbank-admin-ui-openbank-aaa.json", "gradle/libs.versions.toml",
                     "gradle/verification-metadata.xml", "build-logic/x.kts", "openbank-ddd/build.gradle.kts"):
            with self.subTest(path):
                before, proof = self.commit(3600, A), self.commit(8, path)
                tip = self.commit(8, C)
                self.assertIsNotNone(BATCH.child_covering(before))
                self.assertIsNone(BATCH.child_covering(proof))
                self.assertIn("openbank-aaa", self.run_scope(proof, [])[1])
                self.assertEqual(self.run_scope(tip, ["openbank-ccc"]), (False, {"openbank-ccc"}))

    def test_a_changed_or_absent_rule_breaks_the_batch(self):
        for path in RULES:
            with self.subTest(path):
                before = self.commit(3600, A)
                self.commit(8, path)
                self.assertIsNone(BATCH.child_covering(before))
        before = self.commit(3600, A)
        self.commit(8, delete=[RULES[0]])
        self.assertIsNone(BATCH.child_covering(before))
        # History from before the rule existed never deferred, whatever its timing.
        old = self.commit(3600, A)
        self.commit(8, B)
        self.assertIsNone(BATCH.child_covering(old))

    def test_continuous_merging_cannot_starve_builds_and_loses_nothing(self):
        with patch.object(BATCH, "MAX_BATCH", 4):
            shas = [self.commit(3600, "docs/start.md")] + [self.commit(5, f"docs/{i}.md") for i in range(9)]
            building = [i for i, sha in enumerate(shas) if BATCH.child_covering(sha) is None]
            self.assertEqual(building, [3, 7, 9])
            parents = [shas.index(BATCH.scope_parent(shas[i])) for i in building[1:]]
        self.assertEqual(parents, [3, 7])

    def test_every_commit_is_in_exactly_one_building_scope(self):
        shas = [self.commit(gap, path) for gap, path in
                [(3600, A), (8, B), (61, C), (60, "gradle/libs.versions.toml"), (1, A), (0, B), (500, C)]]
        covered = []
        for sha in shas:
            if BATCH.child_covering(sha) is None:
                covered += BATCH.git("rev-list", f"{BATCH.scope_parent(sha)}..{sha}").split()
        self.assertEqual(sorted(covered), sorted(shas))

    def test_deploy_scope_is_the_batch_at_the_tip_and_empty_when_deferred(self):
        first, tip = self.commit(3600, A), self.commit(8, B)
        for sha, want in ((first, []), (tip, [A, B])):
            commit = BATCH.diff_commit(sha)
            self.assertEqual(BATCH.git("diff", "--name-only", f"{commit}~1", commit).split(), want)
            self.assertEqual(BATCH.git("rev-parse", f"{commit}^{{tree}}"), BATCH.git("rev-parse", f"{sha}^{{tree}}"))
        alone = self.commit(3600, C)
        self.assertEqual(BATCH.diff_commit(alone), alone)

    def test_evidence_resolver_considers_the_tip_for_a_service_changed_earlier(self):
        resolver = load_resolver()
        self.commit(3600, A)
        tip = self.commit(8, B)
        self.assertEqual(resolver._pushed_paths(tip, tip, None), [A, B])

    def test_reconcile_never_offers_a_deferred_commit_and_never_strands_its_services(self):
        resolver = load_resolver()
        names = ["openbank-aaa", "openbank-bbb"]
        self.commit(3600, *(f"{name}/build.gradle.kts" for name in names))
        first, tip = self.commit(3600, A), self.commit(8, B)
        later = self.commit(3600, "docs/later.md")

        def candidates(runs):
            """runs: newest first, (sha, modules that run built)."""
            listing = [{"id": i, "run_attempt": 1, "head_sha": sha, "head_branch": "main", "event": "push",
                        "status": "completed", "conclusion": "success", "created_at": "2026-12-26T00:00:00Z"}
                       for i, (sha, _) in enumerate(runs, 1)]

            def pages(url, _token, **_kwargs):
                if "/jobs" not in url:
                    return iter([listing])
                built = runs[int(url.split("/runs/")[1].split("/")[0]) - 1][1]
                return iter([[{"name": "service builds deferred to a later commit", "conclusion": "success"}]
                             + [{"name": f"build ({n}) / {n} ({kind})", "conclusion": "success"}
                                for n in built for kind in ("build", "contract")]])

            def same_service_tree(service, source, target, **_kwargs):
                return not BATCH.git("diff", "--name-only", source, target, "--", service)

            with patch.object(resolver, "_iter_json_pages", side_effect=pages), \
                    patch.object(resolver, "_expected_verification_jobs", return_value=set()), \
                    patch.object(resolver, "_tree_equivalent", side_effect=same_service_tree), \
                    redirect_stderr(io.StringIO()):
                got = resolver.select_reconcile_candidates(names, later, "o/r", "token", "https://api.invalid")
            self.assertEqual((got["not_reached"], got["not_built"]), ([], []))
            return got["proven"], got["unproven"]

        # Only the skipped commit has finished: a green run, but no evidence for anything.
        self.assertEqual(candidates([(later, []), (first, [])]), ([], names))
        # The batch tip has finished: also the service it did not change itself is offered.
        self.assertEqual(candidates([(later, []), (tip, names), (first, [])]), (names, []))
        # The successor never ran, so the first commit built its own service.
        self.assertEqual(candidates([(later, []), (first, names[:1])]), (names[:1], names[1:]))

    def test_doubt_about_the_successor_run_is_no(self):
        sha = "c" * 40
        for body, want in ((OSError("down"), False), ({}, False), ({"workflow_runs": []}, False),
                           ({"workflow_runs": [{"head_sha": "d" * 40, "event": "push"}]}, False),
                           ({"workflow_runs": [{"head_sha": sha, "event": "schedule"}]}, False),
                           ({"workflow_runs": [{"head_sha": sha, "event": "push"}]}, True)):
            effect = body if isinstance(body, OSError) else (lambda *_a, b=body, **_k: io.BytesIO(json.dumps(b).encode()))
            with self.subTest(body), patch.object(BATCH.urllib.request, "urlopen", side_effect=effect), \
                    redirect_stdout(io.StringIO()):
                self.assertIs(BATCH.child_has_run(sha), want)


class Wiring(unittest.TestCase):
    def test_every_file_the_rule_loads_is_a_rule_file(self):
        script = Path(__file__).with_name("service-ci-main-batch.py")
        loaded = re.findall(r'with_name\("([^"]+)"\)', script.read_text())
        self.assertEqual(len(loaded), 1)
        self.assertEqual(sorted(RULES), sorted([f".github/scripts/{name}" for name in (script.name, *loaded)]
                                               + [".github/workflows/services-ci.yml"]))

    def test_a_deferred_run_does_not_report_the_required_context(self):
        jobs = yaml.load((ROOT / ".github/workflows/services-ci.yml").read_text(), Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader))["jobs"]
        self.assertEqual(jobs["all-green"]["name"], "${{ needs.changes.outputs.deferred == 'true' && "
                         "'service builds deferred to a later commit' || 'all-green' }}")
        changes = jobs["changes"]
        steps = {step.get("id"): step for step in changes["steps"]}
        self.assertEqual(steps["batch"]["run"], "python3 .github/scripts/service-ci-main-batch.py scope")
        self.assertIn("github.event_name == 'push' && github.ref == 'refs/heads/main'", steps["batch"]["if"])
        for key in ("services", "any"):
            self.assertEqual(changes["outputs"][key],
                             "${{ steps.batch.outputs.%s || steps.detect.outputs.%s }}" % (key, key))

    def test_deploy_detects_the_same_scope(self):
        steps = yaml.safe_load((ROOT / ".github/workflows/auto-deploy.yml").read_text())["jobs"]["changes"]["steps"]
        source = next(step["run"] for step in steps if step.get("id") == "source")
        self.assertIn('scope_commit="$(python3 .github/scripts/service-ci-main-batch.py handoff-commit "$source_commit")"\n'
                      '    git checkout --detach "$scope_commit"\n', source)
        # The rule must come from the commit the run was about, not from whatever main holds now.
        self.assertLess(source.index('git checkout --detach "$source_commit"'), source.index("handoff-commit"))


if __name__ == "__main__":
    program = unittest.main(exit=False)
    print(f"SUBJECTS={program.result.testsRun}")
    raise SystemExit(not program.result.wasSuccessful())
