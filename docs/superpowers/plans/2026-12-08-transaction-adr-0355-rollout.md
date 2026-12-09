# Transaction ADR-0355 Environment Rollout Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Prepare a draft-only, digest-pinned GitOps topology with retained SDK 1.25 and versioned SDK 1.40 workers plus an API-only, manually gated transaction-service Rollout.

**Architecture:** Generate two independent worker Deployments and management NetworkPolicies from the reviewed API pod template. Protect immutable worker documents from automatic image publication, exclude the same annotated documents from generated ingress allow-lists, hold the candidate API Rollout at an initial indefinite pause, and leave all Temporal routing, promotion and drainage decisions to an owner using the live acceptance checklist.

**Tech Stack:** Kubernetes/Argo Rollouts YAML, Python 3 + PyYAML + `unittest`, Temporal worker deployment CLI, Gradle/JUnit 5.

## Global Constraints

- Work only in `.worktrees/transaction-adr-0355-rollout` on `chore/transaction-adr-0355-rollout`; never edit the main checkout.
- Do not apply resources, change Temporal routing, release holds #13231/#13888, approve `approved_image`, or claim live validation.
- Retained image digest is `4098cd84fd6c5fd39351c9fe6b94d57bb482fcb1e6e3c7a6874cbc655b4305d1`; candidate digest is `b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae`.
- Worker versioning deployment name is `payment-execution`; task queue is `openbank-payment-execution`; build ID is the raw 64-character digest.
- Workers disable schedulers and outbox dispatch/retention. API replicas disable only the worker and retain Temporal client/outbox dispatch.
- Never edit generated `payments/network-policies.yaml`; worker policies live beside the generated worker Deployments.
- Final commit must use `git -c user.email=jiri@iraska.cz commit -s -S`; open a draft PR with `Refs #13888`, never a direct/main/admin/force operation.

---

### Task 1: Protect immutable workers from image reconciliation

**Files:**
- Modify: `.github/scripts/rewrite-reconcile-image-pins.py`
- Test: `.github/scripts/test-rewrite-reconcile-image-pins.py`

**Interfaces:**
- Consumes: existing `rewrite(root: Path, registry: str, tags_json: str, digests_json: str, *, publication_context=None) -> dict[str, int]`.
- Produces: document-scoped recognition of pod annotation `openbank.tech/worker-image-digest`; immutable documents are excluded from both matching and publication-race identity checks without changing the public `rewrite` signature.

- [ ] **Step 1: Write the failing regression tests**

Add a multi-document fixture with one ordinary API image and two annotated worker documents. Each worker image is digest-pinned and its pod annotation contains that digest. Assert that only the API image advances and both worker strings remain byte-identical:

```python
def test_preserves_annotated_immutable_workers_and_rewrites_api(self) -> None:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        manifest = root / "openbank-infra/gitops/components/demo/workloads.yaml"
        manifest.parent.mkdir(parents=True)
        old = "b" * 64
        candidate = "c" * 64
        manifest.write_text(
            "image: registry.invalid/openbank-demo-service:sandbox-oldtag\n"
            "---\n"
            "kind: Deployment\n"
            "spec:\n"
            "  template:\n"
            "    metadata:\n"
            "      annotations:\n"
            f"        openbank.tech/worker-image-digest: sha256:{old}\n"
            "    spec:\n"
            "      containers:\n"
            f"      - image: registry.invalid/openbank-demo-service:sandbox-oldtag@sha256:{old}\n",
            encoding="utf-8",
        )
        counts = rewrite(root, "registry.invalid",
                         '{"openbank-demo-service":"sandbox-newtag"}',
                         '{"openbank-demo-service":"sha256:' + "a" * 64 + '"}')
        self.assertEqual(counts, {"openbank-demo-service": 1})
        result = manifest.read_text(encoding="utf-8")
        self.assertIn("sandbox-newtag@sha256:" + "a" * 64, result)
        self.assertIn(f"sandbox-oldtag@sha256:{old}", result)
```

Add the same shape to the publication-race test harness with an initial API tag distinct from the current API tag. Assert the worker documents are excluded when computing `initial_refs`; otherwise two immutable tags incorrectly produce `missing or ambiguous initial image reference`.

- [ ] **Step 2: Run the tests and confirm the old writer fails**

Run: `python3 .github/scripts/test-rewrite-reconcile-image-pins.py`

Expected: the new immutable-worker test fails because the worker digest is rewritten to `a * 64`.

- [ ] **Step 3: Implement document-scoped immutable matching**

Split YAML text into `(start, end, text)` spans on top-level `---` document separators. For a given regex match, return its containing span. Treat that span as immutable only when it contains the exact annotation key. Use the filtered match list for malformed-reference checks, initial revision identity, concurrent-publication decisions and replacement counts. Keep the existing digest/tag validation and all-or-nothing file writes intact.

The central helpers are:

```python
def _document_spans(text: str) -> list[tuple[int, int, str]]:
    separators = list(re.finditer(r"(?m)^---[ \\t]*(?:#.*)?$", text))
    boundaries = [0, *(m.start() for m in separators), len(text)]
    return [
        (start, end, text[start:end])
        for start, end in zip(boundaries, boundaries[1:])
        if start < end
    ]


def _mutable_matches(text: str, pattern: re.Pattern[str]) -> list[re.Match[str]]:
    spans = _document_spans(text)
    annotation = re.compile(r"(?m)^[ \\t]*openbank\\.tech/worker-image-digest:")
    return [
        match for match in pattern.finditer(text)
        if not any(
            start <= match.start() < end and annotation.search(document)
            for start, end, document in spans
        )
    ]
```

Use `_mutable_matches` for malformed-reference counts, initial revision identity and replacement counts. In the substitution callback preserve a match whose offset is absent from the precomputed mutable-offset set. Do not use a whole-file negative lookahead that could skip the API document too.

- [ ] **Step 4: Run writer and race suites**

Run:

```bash
python3 .github/scripts/test-rewrite-reconcile-image-pins.py
python3 .github/scripts/test-deploy-publication-race.py
```

Expected: all tests pass, including existing digest rewrite, malformed-input and concurrent-publication cases.

### Task 2: Make rendered workers server-side-apply safe

**Files:**
- Modify: `openbank-transaction-service/deploy/render-retained-worker.py`
- Modify: `openbank-transaction-service/deploy/test_retained_worker.py`

**Interfaces:**
- Consumes: existing `render(source, image, legacy=False) -> list[dict]`.
- Produces: the same Deployment/NetworkPolicy pair with `spec.strategy.type=RollingUpdate`, `maxSurge=0`, `maxUnavailable=1`; documentation names this repository's reviewed payments GitOps path.

- [ ] **Step 1: Write the failing strategy assertion**

Add to `test_retention_is_independent_from_api_and_preserves_runtime_dependencies`:

```python
self.assertEqual(deployment["spec"]["strategy"], {
    "type": "RollingUpdate",
    "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1},
})
```

- [ ] **Step 2: Confirm failure against `Recreate`**

Run: `python3 -m unittest discover -s openbank-transaction-service/deploy -p 'test_*.py'`

Expected: one failure showing `Recreate` instead of terminate-first `RollingUpdate`.

- [ ] **Step 3: Change the renderer and correct its documentation**

Use:

```python
"strategy": {
    "type": "RollingUpdate",
    "rollingUpdate": {"maxSurge": 0, "maxUnavailable": 1},
},
```

Replace the stale private-only output statement with: generated output is reviewed and committed to the environment's GitOps source; for sandbox this is `openbank-infra/gitops/components/payments`. Retain the statements that the renderer never applies resources or performs garbage collection.

- [ ] **Step 4: Run renderer tests**

Run: `python3 -m unittest discover -s openbank-transaction-service/deploy -p 'test_*.py'`

Expected: all renderer tests pass.

### Task 3: Add the final environment topology and contract tests

**Files:**
- Create: `openbank-infra/gitops/components/payments/transaction-temporal-workers.yaml`
- Modify: `openbank-infra/gitops/components/payments/payments-services.yaml`
- Test: `openbank-transaction-service/deploy/test_retained_worker.py`

**Interfaces:**
- Consumes: Tasks 1–2 and the reviewed source Rollout before its API-only edit.
- Produces: `transaction-worker-legacy-4098cd84fd6c`, `transaction-worker-b776da75fb77`, two matching NetworkPolicies and an API-only candidate Rollout paused before its first weight change.

- [ ] **Step 1: Write failing committed-manifest contract tests**

Load `payments-services.yaml` and `transaction-temporal-workers.yaml` with `yaml.safe_load_all`. Assert exact image references, names, selectors, termination grace, strategy, workflow and activity environment prerequisites, outbox/scheduler disablement, candidate build ID and management-only ingress. Assert stable/canary Service selectors share no key/value equality with either worker selector, and API env has worker `false`, Temporal `true`, outbox dispatch `true`. Assert canary steps begin with `{"pause": {}}` and analysis `startingStep` remains aligned with the first 10% observation pause.

- [ ] **Step 2: Confirm the tests fail because the topology is absent**

Run: `python3 -m unittest discover -s openbank-transaction-service/deploy -p 'test_*.py'`

Expected: failure opening the not-yet-created worker manifest, not an unrelated parser error.

- [ ] **Step 3: Generate worker resources from the unchanged source Rollout**

Run the renderer once per image from repository root and save stdout to the new top-level YAML path. The reviewed artifacts are identified by `sandbox-9e765663@sha256:4098…4305d1` and `sandbox-cb1141ed@sha256:b776…c5ae`, but pass their digest-only forms to the worker renderer so two retained Deployments are not classified as different `sandbox-<sha>` rollout pins. Use `--legacy` only for digest `4098…4305d1`; use digest `b776…c5ae` for the versioned worker. Concatenate the two generated pairs without hand-editing generated network policy content.

- [ ] **Step 4: Update the API Rollout**

Set its main container image to `sandbox-cb1141ed@sha256:b776…c5ae`. Add worker `false` and outbox dispatch `true`, leaving Temporal enabled. Insert `- pause: {}` before `setWeight: 10`; shift `startingStep` from 1 to 2 so analysis still begins after the first 10% observation pause. Do not add a Temporal mutation Job, sync-wave substitute, HPA, PDB or ServiceMonitor.

- [ ] **Step 5: Run the manifest tests and render-diff check**

Run the renderer into temporary files and compare generated documents with the committed worker manifest. Run all Python deploy tests. Expected: exact semantic equality and all tests pass.

### Task 4: Add the owner-only activation, rollback and drainage runbook

**Files:**
- Modify: `openbank-transaction-service/src/main/resources/docs/temporal-worker-versioning.en.md`
- Reference: `docs/superpowers/specs/2026-12-08-transaction-adr-0355-rollout-design.md`

**Interfaces:**
- Consumes: the final manifest names and digests from Task 3.
- Produces: explicit not-yet-executed environment acceptance steps; no command is run by this plan against the cluster or deployed Temporal server.

- [ ] **Step 1: Correct the environment-source statement**

State that this repository's reviewed payments component is the sandbox GitOps source and other environments may use private configuration. Remove the blanket claim that generated YAML must not be committed here.

- [ ] **Step 2: Document exact activation and acceptance gates**

Include Availability/imageID/restart checks, unversioned and versioned workflow/activity pollers, replay and deployed-server unversioned migration, DB/Kafka/OIDC/TLS/OPA checks, Service endpoint isolation and management scrape checks. Include these owner-only routing commands with explicit namespace/address flags supplied by the operator:

```bash
temporal worker deployment set-ramping-version \
  --deployment-name payment-execution \
  --build-id b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae \
  --percentage=5
# Inspect pilot execution versioning before increasing the ramp.
temporal worker deployment set-current-version \
  --deployment-name payment-execution \
  --build-id b776da75fb773d611f99aa69060b53d807adc9e875b879bdccd01a9d39f9c5ae
kubectl argo rollouts promote transaction-service -n payments
```

Do not use `--allow-no-pollers` or `--ignore-missing-task-queues`. Do not signal a nonexistent wake-up handler.

- [ ] **Step 3: Document rollback and drainage without unsafe history movement**

During ramp use `set-ramping-version` with the same build ID and `--percentage=0`; after activation use:

```bash
temporal worker deployment set-current-version \
  --deployment-name payment-execution --unversioned
```

State that pinned candidate executions still require candidate workers. Deletion requires server-side `Drained`/equivalent version evidence plus no pending activities and no remaining pinned executions; HTTP zero traffic and Rollout Healthy are insufficient. Keep #13888 open.

### Task 5: Verify and deliver the draft PR

**Files:**
- Verify all changed files.
- Create locally and remove before staging: `.pr-body-transaction-adr-0355.md`.

**Interfaces:**
- Consumes: completed Tasks 1–4.
- Produces: one signed/DCO commit and a draft PR that clearly states `not executed`, expected hold blocker, actual test results and remaining live evidence.

- [ ] **Step 1: Run focused functional verification**

```bash
python3 .github/scripts/test-rewrite-reconcile-image-pins.py
python3 .github/scripts/test-deploy-publication-race.py
python3 -m unittest discover -s openbank-transaction-service/deploy -p 'test_*.py'
./gradlew :openbank-transaction-service:test --tests '*PaymentWorkflowReplayTest' --tests '*PaymentWorkflowImplTest' --tests '*PaymentWorkerVersioning*'
./gradlew :openbank-transaction-service:temporalLegacyReplay
```

Expected: every executed suite passes; if Docker or another required runtime is unavailable, report the exact unrun suite rather than claiming it passed.

- [ ] **Step 2: Run manifest and ship checks**

Run duplicate-key/YAML lint, relevant network-policy, single-replica strategy, PodMonitor and deploy-hold checks, then the repository ship checklist. Expected: all checks pass except the documented owner-gated `deploy-hold-image-pins`; any other regression is fixed and rerun. Re-run diff-scoped checks after the commit.

- [ ] **Step 3: Review the complete diff and repository constraints**

Confirm no live operation occurred, no hold/rule/gate bypass exists, both immutable workers survive a simulated newer API publication, only intended paths changed, and the primary checkout was not modified. Self-review the spec/plan for coverage, placeholders and exact digest consistency.

- [ ] **Step 4: Commit and open the draft PR**

Stage only intended files. Commit with:

```bash
git -c user.email=jiri@iraska.cz commit -s -S -m "chore(transaction): prepare ADR-0355 worker rollout"
git push -u origin chore/transaction-adr-0355-rollout
```

Write the PR body to `.pr-body-transaction-adr-0355.md`, include the full `## Security checklist` section from the repository template, `Refs #13888`, the explicit `not executed` warning, known hold approval prerequisite, test evidence and owner-only rollout/rollback summary. Create with `gh pr create --draft --body-file .pr-body-transaction-adr-0355.md`; never use inline `--body`. Re-read the published PR body and verify the commit signature. Leave the PR draft and #13888 open.
