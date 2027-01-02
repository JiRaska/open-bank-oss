#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Verify real push/PR service selection, including external JVM test inputs."""
import json
import os
import runpy
import shlex
import subprocess
import sys
import tempfile
from pathlib import Path
root=Path(__file__).resolve().parents[2]
# Exercise the extracted production selector, not its former inline workflow copy.
script='bash .github/scripts/service-ci-select-modules.sh'
allmods={p.name for p in root.glob('openbank-*') if (p/'build.gradle.kts').is_file()}
sample=['.github/gates/gates.yaml','.github/scripts/check-tofu-image-pull-through.py']+['openbank-infra/aws/envs/sandbox-platform/'+x+'.tf' for x in ['arc-runner-reaper','arc-runners','main','providers']]
# 'readers:a,b' = exactly the modules whose tests name the path by literal (derived inventory);
# the anchors are real readers measured 2026-11-04 and go stale only when such a test is
# removed, which is the failure direction that should be reviewed, not silently absorbed.
cases=[('governance-reader',['openbank-libs/governance/agents.yaml'],'charter'),('measured-infra',sample,'empty'),('mixed-account',sample+['openbank-account-service/src/main/kotlin/Sample.kt'],'account'),('admin-ui-deploy-pin',['openbank-infra/gitops/components/admin-ui/admin-ui.yaml'],'empty'),
 ('gitops-reader',['openbank-infra/gitops/components/payments/transaction-service-msg-override.yaml'],'readers:openbank-mcp-service'),
 ('adr-reader',['docs/adr/0039-ledger-as-golden-source-balance-as-projection.md'],'readers:openbank-docs-truth-agent,openbank-release-steward'),
 ('unknown-helper',['.github/scripts/check-tofu-image-pull-through-test-helper.py'],'empty'),
 ('gate-manifest',['.github/gates/gates.yaml','.github/scripts/check-remote-build-cache-write-scope.py'],'empty'),
 ('recipe-helper',['.github/scripts/service-ci-steps/build-test.sh'],'canary'),
 ('arm-java',['.github/scripts/service-ci-steps/prepare-hosted-arm-java.sh'],'readers:openbank-context-service'),
 ('arm-java-and-prewarm',['.github/scripts/service-ci-steps/prepare-hosted-arm-java.sh',
                          '.github/scripts/service-ci-steps/prewarm-public-images.sh'],
                         'readers:openbank-context-service,openbank-statement-service'),
 ('arm-java-and-service',['.github/scripts/service-ci-steps/prepare-hosted-arm-java.sh',
                          'openbank-account-service/src/main/kotlin/Account.kt'],'arm-account'),
 ('recipe-owner-export-mapper',['.github/scripts/owner-export-ownership.py'],'full'),
 ('recipe-selector',['.github/scripts/service-ci-select-modules.sh'],'full'),
 ('root-security-md',['SECURITY.md'],'empty'),
 ('root-readme',['README.md'],'readers:openbank-docs-truth-agent'),
 # authz-policy-auditor dropped: its only governance/ reference is a @TempDir fixture checkout
 # (PolicyScanAdapterTest mocks repoRoot() to the temp dir); its build copies prompts/ only.
 ('governance-rules',['openbank-libs/governance/rules.yaml'],'readers:openbank-docs-truth-agent,openbank-domestic-payment,openbank-factoring-service,openbank-fetch-broker,openbank-flaky-test-hunter,openbank-libs-legal,openbank-libs-runtime,openbank-regulatory-obligations-watcher,openbank-sca-service,openbank-sdd-service'),
 ('gitops-payments',['openbank-infra/gitops/components/payments/payments-services.yaml'],'readers:openbank-domestic-payment,openbank-mcp-service,openbank-sepa-instant,openbank-settlement-service'),
 # A real admin-ui reader survives the NIO root-probe narrowing via its string-template read.
 ('admin-ui-lion-quest',['openbank-admin-ui/public/lion-quest/embankment.json'],'readers:openbank-engagement-service,openbank-release-steward'),
 ('admin-ui-unrelated',['openbank-admin-ui/src/app/page.tsx'],'readers:openbank-release-steward'),
 ('opa-policy-unnamed',['openbank-infra/opa/policies/case_collaboration.rego'],'empty'),
 ('gitops-no-reader',['openbank-infra/gitops/components/analytics/cronjob-gate-health-puller.yaml'],'empty'),
 ('detekt-config',['config/detekt/detekt.yml'],'full')]
# Tool-only config is inert (no Gradle/Dockerfile/JVM-test reader, measured 2026-11-09);
# .dockerignore and build-logic stay global. Verification metadata alone: PR -> shards only.
cases += [('root-scanner-config', ['.gitleaks.toml', '.gitleaksignore'], 'empty'),
          ('portal-security-txt', ['openbank-developer-portal/site/.well-known/security.txt'], 'empty'),
          ('scanner-config-plus-module', ['.gitleaks.toml', 'openbank-account-service/src/main/kotlin/Sample.kt'], 'account-scoped'),
          ('root-dockerignore', ['.dockerignore'], 'full'), ('build-logic-script', ['build-logic/build.gradle.kts'], 'full'),
          ('verification-metadata-only', ['gradle/verification-metadata.xml'], 'vmeta'),
          ('verification-metadata-and-catalog', ['gradle/verification-metadata.xml', 'gradle/libs.versions.toml'], 'full')]
# Exact tooling-only PR #19079. The benchmark's Python lint and unittest gates are separate
# from Services CI; the general unknown-input fallback still covers arbitrary perf files.
cases += [('governed-benchmark-tooling', ['perf/profiles/adr-0356-soak-schedule.md',
                                        'perf/scripts/adr_0356_soak_schedule.py',
                                        'perf/tests/test_adr_0356_soak_schedule.py'], 'empty')]
cases += [('historical-statement-tools', [
    '.github/scripts/tests/test_historical_backfill_plan.py',
    'scripts/statements/README.md',
    'scripts/statements/historical-backfill-capture.schema.json',
    'scripts/statements/historical_backfill_plan.py',
    'scripts/statements/owner-export/README.md',
    'scripts/statements/owner-export/test_fixture.py',
], 'empty')]
# Owner-export SQL selects exactly the producer named in owners.json, the capture consumer
# and the existing DST edge; anything the manifest cannot attribute selects the whole fleet.
ox='scripts/statements/owner-export/'
cases += [('owner-export-billing-sql', [ox+'billing-assessed-receipt.sql'],
           'readers:openbank-billing-service,openbank-simulation,openbank-statement-service'),
          ('owner-export-interest-sql', [ox+'interest-capitalization-receipt.sql'],
           'readers:openbank-interest-service,openbank-simulation,openbank-statement-service'),
          ('owner-export-unknown-sql', [ox+'unowned-extract.sql'], 'full'),
          ('owner-export-mixed-unknown', [ox+'statement-registry.sql', ox+'test_unowned.py'], 'full'),
          ('owner-export-manifest', [ox+'owners.json'], 'full')]
# Boot-shape lock (PR #17848): a production change to the shared runtime/domain libraries compiles
# into EVERY deployable service, including those without quarkus-scheduler or Kafka, so it must
# select the whole fleet on both events. A narrower (canary) set would never boot the shapes it
# omits; the full fleet already does, and these cases keep it so. src/test stays the exception.
cases += [('libs-runtime-main-src', ['openbank-libs-runtime/src/main/kotlin/com/openbank/libs/lifecycle/ShutdownQuiescer.kt'], 'full'),
          ('libs-runtime-main-resources', ['openbank-libs-runtime/src/main/resources/META-INF/beans.xml'], 'full'),
          ('libs-domain-main-src', ['openbank-libs-domain/src/main/kotlin/com/openbank/libs/Sample.kt'], 'full')]
cases += [('canonical-runtime-image', ['.github/workflows/Dockerfile.deploy'], 'full'), ('golden-runtime-image', ['openbank-infra/docker/golden-runtime/Dockerfile'], 'full'), ('shared-benchmark-build', ['openbank-libs-benchmarks/build.gradle.kts'], 'full'), ('shared-detekt-source', ['openbank-libs-detekt-rules/src/main/kotlin/Sample.kt'], 'full')]
# #11560: a shared library's own src/test edit (exact #12298 path) builds only its owner alone;
# mixed with a docs page it adds only that page's own readers, never the fleet or another library.
lend='openbank-libs-lending/src/test/kotlin/com/openbank/libs/lending/AmortizationSmallPrincipalTest.kt'
cases += [('shared-lib-test-only', [lend], 'lending'), ('shared-lib-test-and-docs', [lend, 'docs/ROADMAP.md'], 'lending-docs')]
cases += [('ownership-resource', ['openbank-pension-service/governance.yaml'], 'resource-copy'),
          ('ownership-resource-test-negative', ['openbank-pension-service/src/test/kotlin/Sample.kt'], 'resource-copy-negative')]
cases += [
    ('delegation-resource', ['openbank-delegation-service/src/main/resources/docs/mutation-testing.en.md'],
     'readers:openbank-delegation-service'),
    ('delegation-gauge', ['openbank-delegation-service/src/main/kotlin/a/NewOutboxDeadLetterGauge.kt'],
     'readers:openbank-delegation-service,openbank-libs-runtime'),
    ('referral-alert-rule', ['openbank-infra/gitops/components/referral/prometheus-rules-referral.yaml'],
     'referral-alert-reader'),
]
# Derived (never hand-kept) proof that the full fleet really spans the runtime shapes at risk.
def _gradle(m): return (root/m/'build.gradle.kts').read_text()
_apps=sorted(m for m in allmods if not m.startswith('openbank-libs') and 'openbank.quarkus-service' in _gradle(m))
assert any('quarkus-scheduler' not in _gradle(m) for m in _apps), 'no scheduler-less service left: shape no longer exists'
assert any('kafka' not in _gradle(m) for m in _apps), 'no Kafka-less service left: shape no longer exists'
# Every deployable boots under a @QuarkusTest in the module's own :test (simulation is a harness).
_noboot=[m for m in _apps if m!='openbank-simulation' and not any('@QuarkusTest' in f.read_text(errors='replace') for f in (root/m/'src/test').rglob('*.kt'))]
assert not _noboot,('deployable service without a booting @QuarkusTest',_noboot)
def install_reader_replay(directory):
    # Scenarios change only the stubbed diff. Read the actual tree once, but run
    # the real expansion for every scenario so its filtering and fallback still
    # see that scenario's paths. This shim is private to the replay's PATH.
    # The enforced fleet-scanning-test-edges gate exercises the scanner's own
    # self-test and fresh real-tree scan. The ADR reader case below also keeps
    # one end-to-end invocation of the ordinary scanner CLI per event.
    scanner = root / '.github/scripts/derive-fleet-scanning-test-modules.py'
    sys.path.insert(0, str(scanner.parent))
    try:
        scanner_main = runpy.run_path(str(scanner))
        fleet, edges, direct, main_only, audited_only = scanner_main['scan'](root)
    finally:
        sys.path.pop(0)

    index = directory / 'reader-index.json'
    shims = directory / 'cached-reader'
    shims.mkdir()
    index.write_text(json.dumps([sorted(fleet), sorted(edges), sorted(direct), main_only, audited_only]))
    runner = directory / 'expand-readers.py'
    runner.write_text("""import json
import runpy
import sys
from pathlib import Path

scanner = Path(sys.argv.pop(1))
index = Path(sys.argv.pop(1))
sys.path.insert(0, str(scanner.parent))
namespace = runpy.run_path(str(scanner))
fleet, edges, direct, main_only, audited_only = json.loads(index.read_text())
snapshot = (set(fleet), {tuple(edge) for edge in edges},
            {tuple(reader) for reader in direct}, main_only, audited_only)
main = namespace['main']
main.__globals__['scan'] = lambda _root: snapshot
sys.exit(main(sys.argv[1:]))
""")
    shim = shims / 'python3'
    executable = shlex.quote(sys.executable)
    target = shlex.quote(str(scanner.relative_to(root)))
    shim.write_text(
        '#!/bin/sh\n'
        f'if [ "$1" = {target} ] && [ "$2" = --expand ]; then\n'
        '  shift\n'
        f'  exec {executable} {shlex.quote(str(runner))} {shlex.quote(str(scanner))} '
        f'{shlex.quote(str(index))} "$@"\n'
        'fi\n'
        f'exec {executable} "$@"\n',
    )
    shim.chmod(0o700)


results=[]
with tempfile.TemporaryDirectory(prefix='ob-selector-') as tmp:
 t=Path(tmp)
 install_reader_replay(t)
 g=t/'git';g.write_text('#!/bin/bash\nif [ "$1" = diff ] && [[ " $* " == *" --name-only "* ]]; then printf "%s\\n" "$OB_TEST_FILES"; elif [ "$1" = fetch ]; then exit 0; elif [ "$1" = merge-base ]; then /usr/bin/git rev-parse HEAD; else /usr/bin/git "$@"; fi\n');g.chmod(0o755)
 for event in ['push','pull_request']:
  s=script.replace('${{ github.event_name }}',event).replace('${{ github.base_ref }}','main');assert '${{' not in s
  for name,files,expected in cases:
   out=t/(event+'-'+name+'.out');out.write_text('')
   replay_path = str(t) + ':' + os.environ['PATH']
   if name != 'adr-reader':
    replay_path = str(t / 'cached-reader') + ':' + replay_path
   env=dict(os.environ,PATH=replay_path,OB_TEST_FILES='\n'.join(files),GITHUB_OUTPUT=str(out),EVENT_NAME=event,BASE_REF='main',SELECT_OUT=str(out)+'.selection')
   r=subprocess.run(['bash','-c',s],cwd=root,env=env,text=True,capture_output=True)
   assert r.returncode==0,(event,name,r.stderr[-2000:])
   selected=set((Path(env['SELECT_OUT'])/'changed.txt').read_text().split())
   if expected=='empty':assert not selected,(event,name,selected)
   elif expected=='full':assert selected==allmods,(event,name,selected)
   elif expected=='lending':assert selected=={'openbank-libs-lending'},(event,name,sorted(selected))
   elif expected=='lending-docs':assert 'openbank-libs-lending' in selected and selected!=allmods and not {m for m in selected if m.startswith('openbank-libs-')}-{'openbank-libs-lending'},(event,name,sorted(selected))
   elif expected=='charter':assert {'openbank-agent-service','openbank-mcp-service'} <= selected and selected!=allmods,(event,name,selected)
   elif expected=='resource-copy':assert {'openbank-pension-service','openbank-agent-service','openbank-mcp-service'} <= selected and 'openbank-libs-runtime' not in selected and selected!=allmods,(event,name,selected)
   elif expected=='resource-copy-negative':assert 'openbank-pension-service' in selected and not {'openbank-agent-service','openbank-mcp-service'} & selected and selected!=allmods,(event,name,selected)
   elif expected=='account-scoped':assert 'openbank-account-service' in selected and selected!=allmods,(event,name,sorted(selected))
   elif expected=='vmeta':assert selected==(set() if event=='pull_request' else allmods),(event,name,sorted(selected))
   elif expected=='referral-alert-reader':assert 'openbank-libs-runtime' in selected and selected!=allmods,(event,name,selected)
   elif expected=='arm-account':assert {'openbank-account-service','openbank-context-service'}<=selected and selected!=allmods,(event,name,selected)
   elif expected=='canary':assert selected=={'openbank-libs'},(event,name,selected)
   elif expected.startswith('readers:'):assert selected==set(expected[8:].split(',')),(event,name,sorted(selected))
   else:assert 'openbank-account-service' in selected and 'openbank-libs-runtime' in selected and selected!=allmods,(event,name,selected)
   results.append({'event':event,'case':name,'selected':sorted(selected),'exit':0})
print('PASS',len(results),'actual push/PR selector scenarios')
print(f'SUBJECTS={len(results)}')
