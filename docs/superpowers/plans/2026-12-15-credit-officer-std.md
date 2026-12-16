# Credit Officer STD Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. This session explicitly uses inline execution without subagents.

**Goal:** Promote the verified sandbox credit-officer copilot into a reviewable STD change with object-level authorization, immutable feedback history, safe restoration and measurable officer outcomes.

**Architecture:** Keep lending as the source of truth and authorization boundary. Agent revalidates the caller against the application dossier before every brief read or feedback write, persists feedback in an append-only table, and exposes only additive read APIs. Admin UI restores the newest authorized brief through its bearer-forwarding BFF. Reuse the governed `AgentChatService` activity and the ADR-0148 prompt registry in `openbank-libs`; do not add Temporal to this synchronous, zero-tool drafting call (ADR-0031 D6). Lending's existing Temporal origination workflow remains separate and untouched.

**Tech Stack:** Kotlin, Quarkus, JDBC, PostgreSQL/Flyway, JUnit 5/MockK, Next.js, React, TypeScript, Vitest, OpenAPI, GitHub Actions.

## Global Constraints

- The copilot never approves, declines, prices, changes application state or disburses funds.
- Generated brief JSON is immutable; feedback is separate and append-only.
- No hosted-model opt-in outside the explicit sandbox configuration.
- Do not edit `version.txt`, `CHANGELOG.md` or derived governance artifacts.
- API changes require OpenAPI and contract tests; database changes require Flyway and rollback notes.
- Commit as `feat(agent): add read-only credit officer copilot`, signed with `git commit -s -S`.
- No subagents; no direct commit to `main`.

---

### Task 1: Object-level authorization

**Files:**
- Modify: `openbank-agent-service/src/main/kotlin/com/openbank/agent/application/CreditOfficerService.kt`
- Modify: `openbank-agent-service/src/main/kotlin/com/openbank/agent/infrastructure/rest/CreditOfficerResource.kt`
- Test: `openbank-agent-service/src/test/kotlin/com/openbank/agent/application/CreditOfficerServiceTest.kt`
- Test: `openbank-agent-service/src/test/kotlin/com/openbank/agent/infrastructure/rest/CreditOfficerResourceTest.kt`

**Interfaces:**
- Consumes: `LendingOfficerReadPort.dossier(applicationId: UUID): JsonNode` using the caller bearer.
- Produces: `suspend fun get(id: UUID): CreditOfficerBrief?`, `suspend fun feedback(...): CreditOfficerBrief?`, `suspend fun latest(applicationId: UUID): CreditOfficerBrief?`.

- [ ] **Step 1: Write failing authorization tests**

Add tests asserting that `get` and `feedback` call `lending.dossier(record.applicationId)` before repository access, propagate downstream denial, and never return or append the brief after denial. Add a latest-by-application test that verifies the same ordering.

- [ ] **Step 2: Run tests to verify failure**

Run `./gradlew :openbank-agent-service:test --tests '*CreditOfficerServiceTest' --tests '*CreditOfficerResourceTest'`.
Expected: compilation failure because the new suspend/latest API does not exist.

- [ ] **Step 3: Implement the minimal authorization sequence**

```kotlin
suspend fun get(id: UUID): CreditOfficerBrief? {
    val record = repository.findById(id) ?: return null
    lending.dossier(record.applicationId)
    return record
}

suspend fun latest(applicationId: UUID): CreditOfficerBrief? {
    lending.dossier(applicationId)
    return repository.findLatestByApplicationId(applicationId)
}
```

Use the identical dossier check at the start of `feedback` after loading the brief and before `recordFeedback`. Change resource wrappers to `runBlocking` without changing role annotations or exception semantics.

- [ ] **Step 4: Run tests to verify pass**

Run the command from Step 2. Expected: all targeted tests PASS with zero skipped tests.

### Task 2: Append-only feedback and latest-brief persistence

**Files:**
- Create: `openbank-agent-service/src/main/resources/db/migration/V10__credit_officer_feedback_history.sql`
- Modify: `openbank-agent-service/src/main/kotlin/com/openbank/agent/domain/credit/CreditOfficerBrief.kt`
- Modify: `openbank-agent-service/src/main/kotlin/com/openbank/agent/application/port/out/CreditOfficerBriefRepository.kt`
- Modify: `openbank-agent-service/src/main/kotlin/com/openbank/agent/infrastructure/persistence/JdbcCreditOfficerBriefRepository.kt`
- Test: `openbank-agent-service/src/test/kotlin/com/openbank/agent/infrastructure/persistence/JdbcCreditOfficerBriefRepositoryIT.kt`

**Interfaces:**
- Produces: `CreditOfficerFeedback(id, briefId, action, editedMemo, editDistance, actor, createdAt)` and `CreditOfficerBrief.feedbackHistory: List<CreditOfficerFeedback>`.
- Produces: `findLatestByApplicationId(applicationId: UUID): CreditOfficerBrief?` and insert-only `recordFeedback(...)`.

- [ ] **Step 1: Write failing repository tests**

Record ACCEPT, EDIT and REJECT against one brief. Assert `feedbackHistory.map { it.action }` contains all three in chronological order, latest projection is REJECT, original JSONB is unchanged and latest-by-application returns the newer brief. Execute an UPDATE and DELETE against `credit_officer_feedback` and assert both fail.

- [ ] **Step 2: Run repository test to verify failure**

Run `./gradlew :openbank-agent-service:test --tests '*JdbcCreditOfficerBriefRepositoryIT'`.
Expected: compilation failure or assertion failure because history and immutable persistence do not exist.

- [ ] **Step 3: Add Flyway history with rollback note**

```sql
CREATE TABLE credit_officer_feedback (
    id uuid PRIMARY KEY,
    brief_id uuid NOT NULL REFERENCES credit_officer_brief(id),
    action varchar(10) NOT NULL CHECK (action IN ('ACCEPT', 'EDIT', 'REJECT')),
    edited_memo text,
    edit_distance integer,
    actor varchar(320) NOT NULL,
    created_at timestamptz NOT NULL
);
CREATE INDEX credit_officer_feedback_brief_idx
    ON credit_officer_feedback (brief_id, created_at, id);
-- Add an UPDATE/DELETE reject trigger; application writes are INSERT-only.
-- Rollback: drop the trigger/function and credit_officer_feedback; briefs remain intact.
```

Implement repository reads using a latest-feedback lateral subquery plus an ordered history query. `recordFeedback` performs only `INSERT INTO credit_officer_feedback (...) VALUES (...)`; it must not update `credit_officer_brief`.

- [ ] **Step 4: Run repository test to verify pass**

Run the command from Step 2. Expected: PASS, including trigger rejection and chronological history.

### Task 3: Additive OpenAPI and safe UI restoration

**Files:**
- Modify: `openbank-agent-service/src/main/resources/openapi.yaml`
- Modify: `openbank-agent-service/src/test/kotlin/com/openbank/agent/contract/CreditOfficerContractTest.kt`
- Modify: `openbank-admin-ui/src/app/api/agent/credit-officer/route.ts`
- Modify: `openbank-admin-ui/src/components/lending/CreditOfficerCopilot.tsx`
- Test: `openbank-admin-ui/src/test/credit-officer-bff.test.ts`
- Test: `openbank-admin-ui/src/test/credit-officer-copilot.test.tsx`

**Interfaces:**
- Produces: `GET /agent/credit-officer/applications/{applicationId}/briefs/latest`, returning 200 with a brief or 404 when none exists.
- BFF: `GET /api/agent/credit-officer?applicationId=<uuid>` forwards the session bearer to that exact path.

- [ ] **Step 1: Write failing BFF and component tests**

BFF test asserts UUID validation, bearer forwarding and no browser model credentials. Component test resolves capability followed by the restored brief and asserts its summary/memo/history are visible without pressing Generate. A 404 latest response leaves an empty, usable panel.

- [ ] **Step 2: Run tests to verify failure**

Run `npm test -- --run src/test/credit-officer-bff.test.ts src/test/credit-officer-copilot.test.tsx` in `openbank-admin-ui`.
Expected: missing latest route/restoration assertion failures.

- [ ] **Step 3: Implement additive contract and restoration**

Validate `applicationId` with the existing UUID regex and relay to `/agent/credit-officer/applications/${applicationId}/briefs/latest`. On mount, load capability and latest independently; ignore only latest 404, surface transport failures, set memo from the restored original brief, and render chronological feedback history. Do not add approval controls.

- [ ] **Step 4: Run tests and contract checks**

Run the Vitest command above and `./gradlew :openbank-agent-service:test --tests '*CreditOfficerContractTest'`.
Expected: all PASS; OpenAPI contains the new path and `CreditOfficerFeedback` schema, with no decision operation.

### Task 4: Threat model and measurable evaluation

**Files:**
- Modify: `docs/threat-models/openbank-agent-service.md`
- Modify: `docs/threat-models/openbank-lending-service.md`
- Create: `docs/runbooks/credit-officer-evaluation.md`

- [ ] **Step 1: Document concrete trust boundaries**

Document operator bearer forwarding, lending reauthorization for every object access, prompt-injection treatment of dossier text, immutable feedback history, hosted-model PII restriction and the absence of credit-decision authority.

- [ ] **Step 2: Define the evaluation dataset and gates**

Specify a versioned synthetic/golden corpus and officer-reviewed sampling with exact citation precision, unsupported-claim rate, completeness, p50/p95 latency, generation failure rate, ACCEPT/EDIT/REJECT rates, edit distance and officer handling time. Compare against the existing no-copilot process; do not use approval rate as an optimization target.

- [ ] **Step 3: Validate documentation**

Run `git diff --check` and the repository's targeted YAML/OpenAPI checks. Expected: no whitespace or duplicate-key errors.

### Task 5: Full STD gates and PR

**Files:**
- Review only explicitly scoped source/test/config/docs files; exclude `.agent-artifacts`, credentials and unrelated working-copy edits.

- [ ] **Step 1: Run clean service gates**

Run `./gradlew :openbank-agent-service:build :openbank-lending-service:build detekt ktlintCheck koverVerify --rerun-tasks`.
Expected: BUILD SUCCESSFUL; inspect test XML for zero failures/errors/skipped and ensure all intended tasks actually executed.

- [ ] **Step 2: Run Admin UI gates**

Run `npm run type-check`, `npm run lint`, `npm test -- --run` and `npm run build` in `openbank-admin-ui`.
Expected: zero errors; record pre-existing warnings separately rather than hiding them.

- [ ] **Step 3: Run governance and ship checks**

Run the available `/ship-check` command or its underlying scripts, targeted duplicate-YAML-key checks and OpenAPI diff classification. Expected: every applicable gate PASS; do not modify release files manually.

- [ ] **Step 4: Create linked issue and signed commit**

Create one `enhancement` issue describing the STD scope and residual evaluation work. Stage only scoped files, verify `git diff --cached --check`, then commit:

```bash
git commit -s -S -m "feat(agent): add read-only credit officer copilot"
```

- [ ] **Step 5: Push and open PR**

Push `feat/agent-credit-officer-copilot` to origin and open a PR with `Closes #<issue>`. Include architecture, authorization proof, append-only migration/rollback, UI restoration, evaluation plan, test evidence, sandbox E2E and residual risks. Do not enable auto-merge; money-path approvals remain required.

- [ ] **Step 6: Record outcome in developer memory**

Store the PR, issue, commit, checks and unresolved production/business evidence without credentials. Mark the shared handoff complete only after the PR is actually created and accessible.
