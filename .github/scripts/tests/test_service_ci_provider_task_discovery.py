"""Run the provider discovery shell regressions in the enforced unittest lane."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[3]
SERVICE = "openbank-ci-harness"
TRANSACTION = "openbank-transaction-service"


class ProviderTaskDiscoveryTests(unittest.TestCase):
    def run_harness(self, name):
        result = subprocess.run(
            ["bash", str(ROOT / ".github/scripts" / name)],
            cwd=ROOT, capture_output=True, text=True, timeout=20,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_complete_task_proof_and_fallback_boundaries(self):
        self.run_harness("test-service-ci-provider-task-list.sh")

    def test_discovery_preserves_targeted_and_consumer_semantics(self):
        self.run_harness("test-service-ci-provider-task-discovery.sh")

    @classmethod
    def setUpClass(cls):
        workflow = yaml.safe_load((ROOT / ".github/workflows/_service-ci-push-lane.yml").read_text())
        steps = workflow["jobs"]["contract"]["steps"]
        cls.helper_stage_run = next(s["run"] for s in steps
                                    if s.get("name") == "Stage trusted service CI step helpers")
        cls.stage_run = next(s["run"] for s in steps if s.get("name") == "Stage trusted Pact Broker retry helper")
        cls.warmup_run = next(s["run"] for s in steps if s.get("name") == "Warm Gradle dependency cache (self-heal corrupted entries)")
        cls.discovery_run = next(s["run"] for s in steps if s.get("name") == "Discover provider Pact task")
        cls.preflight_run = next(
            s["run"] for s in steps if s.get("name") == "Preflight Pact Broker selector/HAL response"
        )
        provider_step = next(s for s in steps if s.get("name", "").startswith("Provider verification ("))
        cls.provider_run = provider_step["run"]
        cls.provider_if = provider_step["if"]

    def copy_step_helpers(self, scripts, root):
        helpers = scripts / "service-ci-steps"
        helpers.mkdir(parents=True, exist_ok=True)
        for source in (ROOT / ".github/scripts/service-ci-steps").glob("*.sh"):
            # Isolate only fixed diagnostic output paths; execute the current production
            # helper bodies, including their failure handling and trusted-helper lookup.
            body = source.read_text().replace("/tmp/gradle-warmup.log", str(root / "gradle-warmup.log"))
            body = body.replace("/tmp/pact-preflight.json", str(root / "pact-preflight.json"))
            (helpers / source.name).write_text(body)
        return helpers

    def make_workspaces(self, temp):
        root = Path(temp)
        trusted = root / "trusted"
        runner_temp = root / "runner-temp"
        historical = root / "historical-P"
        for path in (trusted / ".github/scripts", runner_temp, historical / ".github/scripts", historical / f"{SERVICE}/src/test"):
            path.mkdir(parents=True, exist_ok=True)

        (trusted / ".github/scripts/pact-broker-post.sh").write_text(
            "#!/usr/bin/env bash\n[ \"${1:-}\" = --self-test ]\n"
        )
        self.copy_step_helpers(trusted / ".github/scripts", root)
        (trusted / ".github/scripts/heal-gradle-verification-failure.sh").write_text(FAKE_HEAL)
        for name in (
            "service-ci-provider-task-list.sh",
            "service-ci-discover-provider-pact-task.sh",
            "resolve-historical-service-ref.sh",
            "tests/test-resolve-historical-service-ref.sh",
        ):
            source = ROOT / ".github/scripts" / name
            target = trusted / ".github/scripts" / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(source.read_bytes())
            target.chmod(0o755)
            self.assertEqual(target.read_bytes(), source.read_bytes())

        # P deliberately has no copies of the newly introduced trusted helpers.
        self.assertFalse((historical / ".github/scripts/service-ci-provider-task-list.sh").exists())
        self.assertFalse((historical / ".github/scripts/service-ci-discover-provider-pact-task.sh").exists())
        self.assertFalse((historical / ".github/scripts/resolve-historical-service-ref.sh").exists())
        self.assertFalse((historical / ".github/scripts/tests/test-resolve-historical-service-ref.sh").exists())
        (historical / f"{SERVICE}/src/test/SampleProviderVerificationTest.kt").touch()

        calls = root / "gradle-calls"
        (historical / "gradlew").write_text(FAKE_GRADLE)
        (historical / "gradlew").chmod(0o755)
        timeout_bin = root / "bin"
        timeout_bin.mkdir()
        (timeout_bin / "timeout").write_text(FAKE_TIMEOUT)
        (timeout_bin / "timeout").chmod(0o755)
        (historical / ".github/scripts/heal-gradle-verification-failure.sh").write_text(FAKE_HEAL)
        (historical / ".github/scripts/heal-gradle-verification-failure.sh").chmod(0o755)
        env = {
            "PATH": f"{timeout_bin}:{os.environ['PATH']}",
            "RUNNER_TEMP": str(runner_temp),
            "GITHUB_RUN_ID": "12345",
            "GITHUB_RUN_ATTEMPT": "1",
            "GITHUB_OUTPUT": str(root / "github-output"),
            "GITHUB_ENV": str(root / "github-env"),
            "SERVICE": SERVICE,
            "REQUIRE_PROVIDER_PACT_TEST": "false",
            "PACT_PROVIDER_VERSION": "historical-sha",
            "CALLS": str(calls),
            "WARMUP_MODE": "success",
            "DISCOVERY_MODE": "task",
            "HEAL_STATUS": "1",
            "PACT_BROKER_URL": "",
            "PACT_BROKER_USERNAME": "",
            "PACT_BROKER_PASSWORD": "",
            "BRANCH": "harness-branch",
        }
        self.run_shell(self.helper_stage_run, trusted, env)
        staged = dict(line.split("=", 1) for line in Path(env["GITHUB_ENV"]).read_text().splitlines())
        env["SERVICE_CI_HELPERS"] = staged["SERVICE_CI_HELPERS"]
        return trusted, runner_temp, historical, calls, env

    def run_shell(self, body, cwd, env, *, expect=0):
        result = subprocess.run(
            ["bash", "-e", "-o", "pipefail", "-c", body],
            cwd=cwd, env={**os.environ, **{key: str(value) for key, value in env.items()}},
            capture_output=True, text=True, timeout=20,
        )
        self.assertEqual(result.returncode, expect, result.stdout + result.stderr)
        return result

    def run_workflow_helper_sequence(self, root, runner_temp, historical, env):
        stage_body = self.stage_run
        warmup_body = self.warmup_run.replace("${{ inputs.service }}", SERVICE).replace(
            "/tmp/gradle-warmup.log", "$RUNNER_TEMP/gradle-warmup.log"
        )
        discovery_body = self.discovery_run.replace("${{ inputs.service }}", SERVICE).replace(
            "${{ inputs.require_provider_pact_test }}", "false"
        )
        self.run_shell(stage_body, root / "trusted", env)
        self.run_shell(warmup_body, historical, env)
        discovery = self.run_shell(discovery_body, historical, env, expect=env.get("DISCOVERY_EXPECT", 0))
        return discovery

    def test_workflow_bodies_reuse_only_proven_successful_warmup(self):
        cases = (
            ("success", "task", 1, 0),
            ("failure", "task", 2, 0),
            ("timeout", "task", 2, 0),
            ("incomplete", "task", 2, 0),
            ("absent", "absent", 2, 1),
        )
        for warmup_mode, discovery_mode, expected_calls, expected_status in cases:
            with self.subTest(warmup=warmup_mode):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    trusted, runner_temp, historical, calls, env = self.make_workspaces(root)
                    env.update(WARMUP_MODE=warmup_mode, DISCOVERY_MODE=discovery_mode, DISCOVERY_EXPECT=expected_status)
                    proof = runner_temp / f"provider-pact-task-{SERVICE}-12345-1.proof"
                    # A valid stale proof must be removed before a failed/incomplete warm-up.
                    proof.write_text(SERVICE)
                    output = root / "github-output"
                    output.write_text("")
                    self.run_workflow_helper_sequence(root, runner_temp, historical, env)
                    invocations = calls.read_text().splitlines()
                    self.assertEqual(len(invocations), expected_calls)
                    self.assertNotIn("test", " ".join(invocations))
                    self.assertNotIn(":providerPactTest", " ".join(invocations))
                    self.assertFalse((historical / ".github/scripts/service-ci-provider-task-list.sh").exists())
                    if warmup_mode == "success":
                        self.assertIn(f":{SERVICE}:dependencies", invocations[0])
                        self.assertIn(f":{SERVICE}:tasks", invocations[0])
                        self.assertEqual(output.read_text(), "available=true\n")
                    elif warmup_mode == "absent":
                        self.assertFalse(proof.exists())
                    else:
                        self.assertFalse(proof.exists())

    def test_workflow_retry_proof_requires_successful_healed_retry(self):
        for retry_mode, expected_calls in (("retry-success", 2), ("retry-failure", 3)):
            with self.subTest(retry=retry_mode):
                with tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    _, runner_temp, historical, calls, env = self.make_workspaces(root)
                    env.update(WARMUP_MODE=retry_mode, HEAL_STATUS="0", DISCOVERY_MODE="task")
                    output = root / "github-output"
                    output.write_text("")
                    self.run_workflow_helper_sequence(root, runner_temp, historical, env)
                    invocations = calls.read_text().splitlines()
                    self.assertEqual(len(invocations), expected_calls)
                    proof = runner_temp / f"provider-pact-task-{SERVICE}-12345-1.proof"
                    if retry_mode == "retry-success":
                        self.assertTrue(proof.exists())
                        self.assertEqual(output.read_text(), "available=true\n")
                    else:
                        self.assertFalse(proof.exists())

    def test_provider_verification_invokes_only_after_discovery(self):
        self.assertEqual(self.provider_if, "${{ steps.provider_pact_task.outputs.available == 'true' }}")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            trusted, _, historical, calls, env = self.make_workspaces(root)
            (root / "github-output").write_text("")
            self.run_workflow_helper_sequence(root, root / "runner-temp", historical, env)
            self.assertEqual((root / "github-output").read_text(), "available=true\n")
            self.assertEqual(len(calls.read_text().splitlines()), 1)

            env["PACT_PROVIDER_VERSION"] = "fixture-provider-version"
            self.run_shell(self.provider_run, historical, env)
            invocations = calls.read_text().splitlines()
            self.assertEqual(len(invocations), 2)
            provider_call = invocations[-1]
            self.assertIn(f":{SERVICE}:providerPactTest", provider_call)
            self.assertIn("-Dpactbroker.url=", provider_call)
            self.assertIn("-Dpactbroker.auth.username=", provider_call)
            self.assertIn("-Dpactbroker.auth.password=", provider_call)
            self.assertIn("-Dpactbroker.enablePending=true", provider_call)
            self.assertIn("-Dpact.verifier.publishResults=true", provider_call)
            self.assertIn("-Dpact.provider.version=fixture-provider-version", provider_call)
            self.assertNotIn("-Dpact.filter.consumers=", provider_call)
            self.assertNotIn(":test", provider_call)

    def test_scoped_consumer_filter_reaches_test_jvm(self):
        import re
        # The forwarded keys live in one shared list (pactBrokerSystemProperties) that both the
        # quarkus-service plugin and test-provenance read; fall back to the plugin for older layouts.
        gradle = (ROOT / "build-logic/src/main/kotlin/com/openbank/buildlogic/BuildFactsInputs.kt").read_text()
        gradle += (ROOT / "build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts").read_text()
        forwarded = set(re.findall(r'^\s+"((?:pact|pactbroker)[\w.]*)",$', gradle, re.M))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            trusted, _, historical, calls, env = self.make_workspaces(root)
            (root / "github-output").write_text("")
            self.run_workflow_helper_sequence(root, root / "runner-temp", historical, env)
            env["PACT_PROVIDER_VERSION"] = "fixture-provider-version"
            env["PACT_CONSUMER"] = "openbank-agent-service"
            self.run_shell(self.provider_run, historical, env)
            call = calls.read_text().splitlines()[-1]
            self.assertIn("-Dpactbroker.enablePending=true", call)
            self.assertIn("-Dpact.filter.consumers=openbank-agent-service", call)
            guard = root / "runner-temp/pact-consumer-scope.init.gradle"
            self.assertIn(f"--init-script {guard}", call)
            guard_source = guard.read_text()
            self.assertIn("gradle.projectsEvaluated", guard_source)
            # The guard must skip included builds (build-logic), or project(":<svc>") throws there.
            self.assertLess(guard_source.index("if (gradle.parent != null)"), guard_source.index("gradle.projectsEvaluated"))
            self.assertIn('provider.tasks.named("providerPactTest").get()', guard_source)
            self.assertIn('task.systemProperties["pact.filter.consumers"]', guard_source)
            self.assertIn('System.getenv("PACT_CONSUMER")', guard_source)
            self.assertIn("throw new GradleException", guard_source)
            keys = re.findall(r"-D((?:pact|pactbroker)[\w.]*)=", call)
            self.assertTrue(keys)
            self.assertEqual(sorted(set(keys) - forwarded), [], "passed but never forwarded to the test JVM")

    @staticmethod
    def write_transaction_scope_fixture(historical):
        fixture = historical / TRANSACTION / "src/test/kotlin/com/openbank/transaction/contract"
        fixture.mkdir(parents=True)
        (fixture / "TransactionPactProviderVerificationTest.kt").write_text(
            "    @ExtendWith(TransactionPactConsumerScope::class)\n"
        )

    def test_scoped_replay_requires_fresh_success_for_the_requested_consumer(self):
        for report, expected in (("none", 1), ("foreign", 1), ("skip", 1), ("success", 0)):
            with self.subTest(report=report), tempfile.TemporaryDirectory() as tmp:
                _, runner_temp, historical, calls, env = self.make_workspaces(tmp)
                self.write_transaction_scope_fixture(historical)
                env.update(SERVICE=TRANSACTION, PACT_CONSUMER="openbank-sepa-payment", SCOPED_REPORT=report)
                # A success from an earlier attempt must never make a no-op run green.
                reports = historical / TRANSACTION / "build/test-results/providerPactTest"
                reports.mkdir(parents=True)
                (reports / "prior.xml").write_text(
                    f'<testsuite><testcase name="Pact between openbank-sepa-payment (sha) and {TRANSACTION}'
                    ' - previous interaction"/></testsuite>'
                )
                self.run_shell(self.provider_run, historical, env,
                               expect=expected)
                self.assertFalse((reports / "prior.xml").exists())
                self.assertIn("-Dpactbroker.enablePending=false", calls.read_text())
                self.assertNotIn("-Dpact.filter.consumers=", calls.read_text())
                init_script = (runner_temp / "pact-consumer-scope.init.gradle").read_text()
                self.assertLess(init_script.index("if (gradle.parent != null)"),
                                init_script.index("gradle.projectsEvaluated"))
                self.assertIn('task.filter.setIncludePatterns("com.openbank.transaction.contract.', init_script)
                self.assertIn('"pactbroker.consumers": consumer', init_script)
                self.assertIn('"pactbroker.consumerversionselectors.rawjson"', init_script)
                self.assertIn('[[consumer: consumer, mainBranch: true]]', init_script)
                self.assertIn('"pactbroker.includeWipPactsSince": ""', init_script)
                # Gradle 9 rejects resolving a configuration from a
                # projectsEvaluated listener (IllegalResolutionException:
                # "attempted without an exclusive lock"), so the classpath
                # may be read only inside an execution-time action.
                evaluated = init_script[init_script.index("gradle.projectsEvaluated"):]
                configuration_time = evaluated.split("task.doFirst {", 1)
                self.assertEqual(len(configuration_time), 2, "jar check must run in task.doFirst")
                self.assertNotIn(".classpath", configuration_time[0])
                self.assertIn("task.classpath.files", configuration_time[1].split("\n    }\n", 1)[0])

    def test_scoped_replay_allows_exactly_the_pact_version_the_repository_uses(self):
        import re
        catalog = (ROOT / "openbank-libs/gradle/libs.versions.toml").read_text()
        used = re.findall(r'^pact = "([^"]+)"$', catalog, re.M)
        self.assertEqual(len(used), 1, "expected one pact version in the catalog")
        helper = (ROOT / ".github/scripts/service-ci-steps/verify-provider.sh").read_text()
        allowed = re.findall(r'pactJars\*\.name\.sort\(\) != \[([^\]]*)\]', helper)
        self.assertEqual(
            allowed, [f'"pactbroker-{used[0]}.jar", "provider-{used[0]}.jar"'],
            "Run TransactionPactConsumerSelectorTest on the new Pact JVM version, then move the allowed version",
        )

    def test_scoped_transaction_replay_requires_reviewed_provider_fixture(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, historical, calls, env = self.make_workspaces(tmp)
            env.update(SERVICE=TRANSACTION, PACT_CONSUMER="openbank-sepa-payment")
            result = self.run_shell(self.provider_run, historical,
                                    env, expect=1)
            self.assertIn("requires the reviewed consumer-scope fixture overlay", result.stdout)
            self.assertFalse(calls.exists())

    def test_malformed_scope_is_refused_before_gradle(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, _, historical, calls, env = self.make_workspaces(tmp)
            env["PACT_CONSUMER"] = "openbank-agent-service,openbank-sdd-service"
            self.run_shell(self.provider_run, historical, env, expect=1)
            self.assertFalse(calls.exists())

    def test_missing_fixture_bundle_refuses_unsafe_provider_paths_without_writes(self):
        helper = ROOT / ".github/scripts/prove-pact-provider-version.sh"
        # The gate runner's private index belongs to its checkout, not these repos.
        fixture_env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        fixture_env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
        for service, package, fixture in (
            ("openbank-clearing-service", "clearing", "ClearingPactBrokerProviderVerificationTest.kt"),
            ("openbank-sepa-instant", "sepainstant", "SepaInstantPactBrokerProviderVerificationTest.kt"),
        ):
            seed = "AgentClearingPactSeed.kt" if package == "clearing" else "AgentSepaInstantPactSeed.kt"
            for bad_path in ("ancestor-symlink", "ancestor-file", "second-target-symlink"):
                with self.subTest(service=service, path=bad_path), tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)

                    def git(*args, root=root):
                        return subprocess.check_output(["git", *args], cwd=root, env=fixture_env, text=True).strip()

                    def write(path, text, root=root):
                        target = root / path
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.write_text(text)

                    git("init", "-q", "-b", "main")
                    git("config", "user.name", "selftest")
                    git("config", "user.email", "selftest@example.invalid")
                    git("config", "commit.gpgsign", "false")
                    git("config", "core.hooksPath", os.devnull)
                    contract = f"kotlin/com/openbank/{package}/contract"
                    write(f"{service}/build.gradle.kts", "plugins {}\n")
                    write(".github/workflows/auto-deploy.yml", "env:\n  ANALYTICS_SINK_TYPE: clickhouse\n  AGENT_SVID_NONCE_STORE: redis\n")
                    write(f"{service}/src/main/Runtime.kt", "provider runtime P\n")
                    write(f"{service}/src/main/{contract}/{seed}", "runtime seed P\n")
                    write(f"{service}/src/main/{contract}/{fixture}", "runtime fixture P\n")
                    test_root = root / service / "src/test"
                    if bad_path == "ancestor-symlink":
                        test_root.symlink_to(root / service / "src/main", target_is_directory=True)
                    elif bad_path == "ancestor-file":
                        test_root.write_text("provider non-directory\n")
                    git("add", service, ".github")
                    git("commit", "-qm", "provider")
                    provider = git("rev-parse", "HEAD")
                    if test_root.exists() or test_root.is_symlink():
                        test_root.unlink()
                    write(f"{service}/src/main/Runtime.kt", "different runtime F\n")
                    for name in (fixture, seed):
                        write(f"{service}/src/test/{contract}/{name}", f"test fixture F {name}\n")
                    git("add", service)
                    git("commit", "-qm", "fixture")
                    revision = git("rev-parse", "HEAD")
                    git("checkout", "--quiet", "--detach", provider)
                    if bad_path == "second-target-symlink":
                        target = root / service / "src/test" / contract / seed
                        target.parent.mkdir(parents=True, exist_ok=True)
                        target.symlink_to(root / service / "src/main" / contract / seed)
                    before = git("status", "--porcelain", "--untracked-files=all")
                    result = subprocess.run(
                        ["bash", str(helper), "--prepare-overlay", service, provider, revision, revision],
                        cwd=root, env=fixture_env, capture_output=True, text=True, timeout=20, check=False,
                    )
                    self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
                    self.assertNotIn("OVERLAY_READY", result.stdout)
                    self.assertEqual(git("status", "--porcelain", "--untracked-files=all"), before)
                    self.assertEqual((root / service / "src/main" / contract / seed).read_text(), "runtime seed P\n")
                    self.assertEqual((root / service / "src/main" / contract / fixture).read_text(), "runtime fixture P\n")

    def test_consumer_only_discovery_never_invokes_provider_task(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            trusted, _, historical, calls, env = self.make_workspaces(root)
            (historical / f"{SERVICE}/src/test/SampleProviderVerificationTest.kt").unlink()
            (root / "github-output").write_text("")
            self.run_workflow_helper_sequence(root, root / "runner-temp", historical, env)
            self.assertEqual((root / "github-output").read_text(), "available=false\n")
            self.assertEqual(len(calls.read_text().splitlines()), 1)

    def test_preflight_requires_hal_link_or_embedded_object(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            runner_temp = root / "runner-temp"
            runner_temp.mkdir()
            helper = runner_temp / "pact-broker-post.sh"
            helper.write_text(
                "#!/usr/bin/env bash\n"
                "printf '%s' \"$HAL_BODY\" > \"$3\"\n"
                "printf '%s\\n' \"${HAL_STATUS:-200}\"\n"
            )
            helper.chmod(0o755)
            env = {
                "RUNNER_TEMP": str(runner_temp),
                "SERVICE_CI_HELPERS": str(self.copy_step_helpers(root / ".github/scripts", root)),
                "PACT_BROKER_URL": "https://broker.invalid",
                "SERVICE": SERVICE,
            }
            body = self.preflight_run.replace(
                "/tmp/pact-preflight.json", str(root / "pact-preflight.json")
            )
            cases = (
                ("links-object", '{"_links":{}}', 0),
                ("embedded-object", '{"_embedded":{}}', 0),
                ("both-objects", '{"_links":{},"_embedded":{}}', 0),
                ("links-null", '{"_links":null}', 1),
                ("embedded-scalar", '{"_embedded":"items"}', 1),
                ("links-array", '{"_links":[]}', 1),
                ("valid-links-with-malformed-embedded", '{"_links":{},"_embedded":null}', 1),
                ("valid-embedded-with-malformed-links", '{"_embedded":{},"_links":false}', 1),
                ("both-malformed", '{"_links":null,"_embedded":[]}', 1),
                ("missing-hal-fields", '{"items":[]}', 1),
                ("root-array", '[]', 1),
                ("multiple-json-values", '{"_links":{}}\n{"_embedded":{}}', 1),
            )
            for name, response, expected in cases:
                with self.subTest(response=name):
                    result = self.run_shell(body, root, {**env, "HAL_BODY": response}, expect=expected)
                    if expected == 0:
                        self.assertIn("valid HAL/JSON", result.stdout)
                    else:
                        self.assertIn("not a valid HAL envelope", result.stdout)


FAKE_TIMEOUT = r'''#!/usr/bin/env bash
while [ "$#" -gt 0 ] && [ "$1" != "./gradlew" ]; do shift; done
[ "$#" -gt 0 ] || exit 127
exec "$@"
'''

FAKE_HEAL = r'''#!/usr/bin/env bash
exit "${HEAL_STATUS:-1}"
'''

FAKE_GRADLE = r'''#!/usr/bin/env bash
printf '%s\n' "$*" >> "$CALLS"
emit_tasks() {
  printf '> Task :openbank-ci-harness:tasks\n\n'
  printf "Tasks runnable from project ':openbank-ci-harness'\n"
  if [ "$1" = task ]; then printf 'providerPactTest\n'; else printf 'help\n'; fi
  printf 'BUILD SUCCESSFUL in 1s\n'
}
is_warmup=false
for arg in "$@"; do [[ "$arg" == *:dependencies ]] && is_warmup=true; done
if [ "$is_warmup" = true ]; then
  attempt=$(grep -c ':dependencies' "$CALLS")
  case "$WARMUP_MODE" in
    failure) echo 'advisory failure'; exit 1 ;;
    timeout) exit 124 ;;
    incomplete) printf '> Task :%s:dependencies\nproviderPactTest\nBUILD SUCCESSFUL in 1s\n' "$SERVICE_NAME"; exit 0 ;;
    absent) emit_tasks absent; exit 0 ;;
    retry-success|retry-failure)
      if [ "$attempt" -eq 1 ]; then echo 'first failure'; exit 1; fi
      if [ "$WARMUP_MODE" = retry-failure ]; then exit 1; fi
      emit_tasks task; exit 0 ;;
    *) emit_tasks task; exit 0 ;;
  esac
else
  emit_tasks "$DISCOVERY_MODE"
  if [[ " $* " == *":providerPactTest "* && -n "${PACT_CONSUMER:-}" ]]; then
    if [ "${SCOPED_REPORT:-success}" = none ]; then exit 0; fi
    consumer="$PACT_CONSUMER"
    outcome=''
    if [ "${SCOPED_REPORT:-}" = foreign ]; then consumer=openbank-unrequested; fi
    if [ "${SCOPED_REPORT:-}" = skip ]; then outcome='<skipped/>'; fi
    dir="$SERVICE/build/test-results/providerPactTest"
    mkdir -p "$dir"
    printf '<testsuite><testcase name="Pact between %s (sha) and %s - current interaction">%s</testcase></testsuite>\n' \
      "$consumer" "$SERVICE" "$outcome" > "$dir/provider.xml"
  fi
fi
'''

FAKE_GRADLE = FAKE_GRADLE.replace("SERVICE_NAME", "openbank-ci-harness")
