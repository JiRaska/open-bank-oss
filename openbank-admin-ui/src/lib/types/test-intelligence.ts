// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

export type EvidenceState =
  | 'passed'
  | 'failed'
  | 'skipped'
  | 'not-run'
  | 'stale'
  | 'blocked'
  | 'unknown'

export type EvidenceKind =
  | 'unit'
  | 'integration'
  | 'contract'
  | 'e2e'
  | 'performance'
  | 'synthetic'
  | 'mutation'
  | 'visual'
  | 'trace'
  | 'simulation'

export interface TestCounts {
  discovered: number
  executed: number
  passed: number
  failed: number
  skipped: number
  errors: number
}

/** Typed k6 threshold outcomes. A prose detail is not evidence of this denominator. */
export interface ThresholdResults {
  evaluated: number
  breached: number
}

export interface CoverageObservation {
  state: EvidenceState
  observedAt: string | null
  lines: { covered: number; missed: number; percentage: number | null }
  branches: { covered: number; missed: number; percentage: number | null }
  source: string | null
}

export interface EvidenceObservation {
  kind: EvidenceKind
  state: EvidenceState
  observedAt: string | null
  source: string
  environment: string
  durationMs?: number
  counts?: TestCounts
  detail?: string
  run?: TestRunProvenance
  diagnostics?: TestDiagnosticArtifact[]
  /** Present only when typed k6 threshold outcomes were retained. */
  thresholdResults?: ThresholdResults
  /** Browser synthetics prove execution without a k6 threshold denominator. */
  variant?: 'chromium' | 'firefox' | 'webkit'
  /** Synthetic evidence from the customer MCP channel harness (#16617 layer 8). */
  channel?: 'mcp'
}

export interface TestDiagnosticArtifact {
  kind: 'playwright-report'
  name: string
  url: string
  retentionDays: 7
  access: 'github-run-authenticated'
  mayContainSensitiveData: true
}

export interface TestRunProvenance {
  id: string
  attempt: number
  commit: string
  branch: string
  workflow: string
  url: string
}

/**
 * One LOGICAL resource lifecycle, not one physical container start (issue #7640). Quarkus
 * reprovisions a test resource onto a fresh manager instance several times before the single
 * terminal `stop()`, so the recorder collapses the repeats and publishes how many there were
 * as `reprovisions`, present only on a `stopped` record and only when at least one repeat
 * occurred. Absent `reprovisions` therefore means "provisioned once", never "unknown".
 */
export interface TestInfrastructureObservation {
  resource: 'postgres' | 'redpanda' | 'valkey' | 'keycloak'
  image: string
  lifecycle: 'started' | 'stopped'
  observedAt: string
  /** Opaque job-local resource-manager scope; never a Docker or network identity. */
  resourceScopeId?: string
  reprovisions?: number
}

/**
 * How a component's posture relates to the code that is RUNNING (#13201).
 * - `running-commit`: the posture came from the evidence store for exactly the running commit.
 * - `snapshot`: the posture is the bundled snapshot; `snapshotCommit` says which build it is about.
 * `match` is null when either commit is unknown — never guessed.
 */
export interface RunningCommitObservation {
  runningCommit: string | null
  snapshotCommit: string | null
  source: 'running-commit' | 'snapshot'
  match: boolean | null
  /** Why the evidence store was not used for this component. */
  storeStatus: 'hit' | 'miss' | 'error' | 'disabled' | 'not-running'
  /**
   * On a store hit: the commit the tests actually RAN on, and how it relates to the running
   * one. `tree-equivalent` = a different commit, proven byte-identical in every build input
   * of this service (pact-version-tree-equivalent.sh), so its tests describe the running image.
   */
  evidenceCommit?: string
  equivalence?: EvidenceEquivalence
  /** Newest test/coverage observation and its request-time age, when available. */
  latestEvidenceAt?: string | null
  latestEvidenceAgeSeconds?: number | null
}

export type EvidenceEquivalence = 'identical' | 'tree-equivalent'

/** Set by the evidence-store publisher: which commit the stored posture's runs are about. */
export interface EvidenceSource {
  commit: string
  equivalence: EvidenceEquivalence
}

export interface ComponentTestPosture {
  component: string
  /** Canonical governance domain; absent in older retained reports. */
  domain?: string
  /** Added by the route at request time; absent in the on-disk/CI file. */
  running?: RunningCommitObservation
  /** Present only on a posture served by the commit-addressed evidence store (#13201). */
  evidenceSource?: EvidenceSource
  released: boolean
  moneyPath: boolean
  evidence: EvidenceObservation[]
  coverage: CoverageObservation
  testInfrastructure: {
    declared: Array<'postgres' | 'redpanda' | 'valkey' | 'keycloak'>
    observed: TestInfrastructureObservation[]
  }
}

/**
 * Why `state` is `'unknown'` for a contract pair — never set alongside a resolved verdict.
 * - `query-error`: the Pact Broker itself answered the verification query with an error.
 * - `no-provider-main-version`: the provider has no published main-branch version, so
 *   provider verification cannot be dispatched (re-running it will not help).
 * - `pending-verification`: both pacticipants exist but no verification result yet —
 *   genuinely awaiting a broker-backed run.
 */
export type ContractUnavailableReason = 'query-error' | 'no-provider-main-version' | 'pending-verification'

export interface ContractEvidence {
  consumer: string
  provider: string
  pactFile: string
  /** Consumer commit that authored the committed Pact used in the broker query. */
  consumerVersion?: string | null
  /** Provider build whose replay produced the broker verdict. */
  providerVersion?: string | null
  state: EvidenceState
  observedAt: string | null
  interactions: number
  /** Why a broker verdict is unavailable, or the authority behind one that is. */
  verificationDetail?: string
  /** Classification of `verificationDetail` when `state` is `'unknown'`; null otherwise. */
  unavailableReason?: ContractUnavailableReason | null
}

export interface MutationEvidence {
  component: string
  state: EvidenceState
  observedAt: string | null
  total: number
  killed: number
  /** PIT counts a timed-out mutant as detected when computing its score. */
  timedOut?: number
  survived: number
  noCoverage: number
  score: number | null
  run?: TestRunProvenance
}

export interface PerformanceEvidence {
  id: string
  component: string | null
  state: EvidenceState
  observedAt: string | null
  source: string
  thresholds: number
  /** Present only when typed k6 threshold outcomes were observed. */
  thresholdResults?: ThresholdResults
  metrics?: {
    p95Ms: number | null
    errorRatePercent: number | null
    checkPassRatePercent: number | null
    requests: number | null
  }
  detail?: string
  run?: TestRunProvenance
  plan?: {
    executionMode: string
    safetyBoundary: string
    targetSchedule: string | null
    baselineReport: string | null
    blocker: string | null
  }
}

/**
 * Immutable performance observation copied from a retained deployment snapshot. A point exists
 * only when k6 emitted metrics; absent/blocked scenarios never become a zero-valued datapoint.
 */
export interface PerformanceHistoryPoint {
  id: string
  collectedAt: string
  state: EvidenceState
  observedAt: string | null
  metrics: NonNullable<PerformanceEvidence['metrics']>
  thresholdResults?: ThresholdResults
  run?: TestRunProvenance
}

export interface SyntheticJourneyEvidence {
  id: string
  title: string
  capability?: string
  status: 'active' | 'planned'
  state: EvidenceState
  severity: string
  executor?: 'kubernetes-cronjob' | 'github-actions'
  schedule: string | null
  environment: string | null
  covers: string[]
  falsifies: string
  blocker: string | null
  /** Known prerequisite for an active journey. It explains a current signal but never changes its verdict. */
  runtimeNote?: string | null
  ci?: {
    state: EvidenceState
    observedAt: string
    detail: string
    run: TestRunProvenance
    thresholdResults?: ThresholdResults
    /** Browser engines declared by the journey. Missing evidence remains explicitly not-run. */
    variants?: Array<{
      browser: 'chromium' | 'firefox' | 'webkit'
      state: EvidenceState
      observedAt: string | null
      detail: string
      run?: TestRunProvenance
      /**
       * Present only when the run was asked to prove a specific deployed build (#7451). `matched`
       * is derived from the SHAs by both collectors, never taken from the browser script's claim.
       * Its absence means ordinary CI/browser evidence, not a failed attestation.
       */
      buildAttestation?: { requestedSha: string; observedSha: string | null; matched: boolean }
    }>
  }
  live?: {
    source: 'prometheus'
    observedAt: string
    lastScheduledAt: string | null
    lastSuccessfulAt: string | null
    failuresWithinWindow: number | null
    failureWindowSeconds: number
    activeJobs: number | null
    freshnessSeconds: number | null
    recentRuns: Array<{ id: string; state: 'passed' | 'failed'; observedAt: string }>
    /** Non-null when the recent-runs query itself failed — distinguishes that from an
     *  empty `recentRuns`, which means no Job has completed yet. */
    recentRunsError: string | null
    /**
     * k6 remote-write measurements from the same journey window.  They are supplementary
     * performance evidence only: the CronJob outcome remains the availability verdict.
     */
    performance: {
      source: 'prometheus'
      windowSeconds: number
      worstP95Ms: number | null
      worstCheckPassRatePercent: number | null
    }
  }
}

export interface JourneyCoverageSummary {
  moneyPathTotal: number
  activelyCovered: number
  explicitlyUnwatched: number
  services: Array<{
    component: string
    state: 'covered' | 'unwatched'
    journeys: string[]
    reason: string | null
  }>
}

/**
 * Evidence emitted by a customer or operator client repository.  It is intentionally
 * separate from a deployable backend component: a mobile build can be healthy while
 * the corresponding runtime RUM signal is absent (and vice versa).
 */
export interface ClientExperienceEvidence {
  id: 'admin-ui' | 'openbank-app'
  title: string
  surface: 'web' | 'mobile'
  platforms: string[]
  evidence: EvidenceObservation[]
  rum: {
    state: EvidenceState
    policy: 'not-applicable' | 'rejected' | 'consent-gated' | 'authenticated'
    detail: string
    observedAt: string | null
    source?: 'prometheus' | 'tempo' | null
    sampledSpansLast7d?: number | null
    errorSpansLast7d?: number | null
    /** Scheduled audit freshness is separate from telemetry arrival. */
    audit?: {
      state: EvidenceState
      lastScheduledAt: string | null
      lastSuccessfulAt: string | null
      /** A one-off audit never substitutes the regular schedule. */
      lastManualSuccessfulAt?: string | null
      freshnessSeconds: number | null
      detail: string
    }
    /** A bounded inspection of sampled mobile traces.  This proves trace-context
     * continuity only for the listed sampled traces; it is never a traffic estimate. */
    backendCorrelations?: {
      inspectedTraces: number
      correlatedTraces: number
      backendServices: string[]
      truncated: boolean
    } | null
    /** Capability and runtime attribution are deliberately separate: an untagged mobile span
     * proves arrival, never which OS emitted it. */
    platforms?: Array<{
      platform: 'android' | 'ios'
      capability: EvidenceState
      runtime: EvidenceState
      detail: string
    }>
  }
  blocker: string | null
}

export interface TestLayerCoverage {
  kind: 'e2e' | 'trace' | 'simulation'
  rule: string | null
  applicable: number
  notApplicable: number
  present: number
  unproven: number
  missing: number
  components: Array<{
    component: string
    moneyPath: boolean
    applicable: boolean
    status: 'present' | 'unproven' | 'missing' | 'not-applicable'
    reason: string | null
  }>
}

/** One shared identifier validator as the identifier-conformance/v1 matrix describes it. */
export interface IdentifierValidatorConformance {
  identifier: string
  module: string
  symbol: string
  file: string
  status: 'conformance-tested' | 'declared' | 'failed' | 'not-measured' | 'known-defect' | 'unverified-ad-hoc-copy'
  /** Derived verdict: an ad-hoc copy is `unknown`, a not-run differential never `passed`. */
  state: EvidenceState
  vectors: { count: number; sources: string[]; result: 'pass' | 'fail' | 'not-run' }
  differential: { reference: string | null; result: 'pass' | 'fail' | 'not-run' | 'no-reference' }
  fuzz: { fuzzer: string | null; label: 'semantic' | 'robustness-only' | 'none'; robustnessOnly: boolean }
  pitest: 'advisory' | 'service-lane' | 'none'
  knownDefects: string[]
  lastRun: { at: string | null; url: string | null }
}

/** Spec conformance (ADR-0273 dimension), separate from execution and coverage. */
export interface IdentifierConformanceEvidence {
  state: 'absent' | 'invalid' | 'present'
  observedAt: string | null
  run: string | null
  detail: string
  validators: IdentifierValidatorConformance[]
}

export interface TestIntelligenceReport {
  schemaVersion: 1
  /** Added by the route at request time; absent in the on-disk/CI file. */
  evidence?: TestEvidenceMeta
  collectedAt: string
  components: ComponentTestPosture[]
  contracts: ContractEvidence[]
  mutations: MutationEvidence[]
  performance: PerformanceEvidence[]
  performanceHistory: PerformanceHistoryPoint[]
  syntheticJourneys: SyntheticJourneyEvidence[]
  journeyCoverage?: JourneyCoverageSummary
  clientExperiences: ClientExperienceEvidence[]
  /** Absent on snapshots older than the dimension: render as no evidence. */
  identifierConformance?: IdentifierConformanceEvidence
  requiredControls?: RequiredTestControl[]
  platformCapabilities?: TestPlatformCapability[]
  /** Per-layer denominator from openbank-libs/governance/test-layer-applicability.yaml. */
  layerCoverage?: TestLayerCoverage[]
  /**
   * Build-time derived ADR-0148 record/replay posture. This is deliberately neither a CI
   * test result nor a runtime agent-health signal: it says which registered charters have a
   * versioned eval suite and a real recorded baseline.
   */
  aiEvalAssurance?: AiEvalAssurance
  history: TestIntelligenceHistoryPoint[]
  runHistory: TestRunHistoryPoint[]
  testCases: TestCaseHistory[]
  testImpact?: TestImpactEvidence
  totals: {
    components: number
    componentsWithExecutionEvidence: number
    moneyPathComponents: number
    failingEvidence: number
    missingEvidence: number
    staleEvidence: number
    unknownEvidence?: number
    unresolvedEvidence?: number
    requiredControls?: number
    requiredControlGaps?: number
  }
  warnings: string[]
}

export interface RequiredTestControl {
  id: string
  component: string | null
  kind: EvidenceKind | 'coverage' | 'runtime'
  state: EvidenceState
  reason: string
  source: string | null
  observedAt: string | null
  blocker?: string
}

export interface TestPlatformCapability {
  id: string
  title: string
  state: 'implemented' | 'external-blocked' | 'ownership-blocked' | 'safety-blocked' | 'intentionally-deferred'
  blocker: string | null
  evidence: string
}

export interface AiEvalAssurance {
  state: EvidenceState
  source: string
  defaultMinPassRate: number
  registeredCharters: string[]
  suiteCharters: string[]
  recordedCharters: string[]
  missingSuiteCharters: string[]
  missingRecordingCharters: string[]
  detail: string
}

/**
 * Impact selection is deliberately a separate, bounded evidence surface. `unknown` means no
 * verified test-to-production map was collected; it never means a test is unaffected.
 */
export interface TestImpactEvidence {
  schemaVersion: 1
  mode: 'shadow'
  mappingState: 'unknown'
  selectionState: 'unavailable'
  declaredByAllRetainedRuns: boolean
  detail: string
}

export interface TestCaseHistory {
  fingerprint: string
  component: string
  kind: Extract<EvidenceKind, 'unit' | 'integration' | 'contract' | 'e2e' | 'simulation'>
  classname: string
  name: string
  /** Verified path to the test definition; never a claimed production dependency. */
  testDefinitionPath?: string | null
  /** Requirement ids the test declares it verifies (`verifies:<scope>/<ref>` convention). */
  verifies?: string[]
  owner: string
  state: 'stable' | 'flaky' | 'failing' | 'skipped' | 'stale'
  lastState: 'passed' | 'failed' | 'skipped'
  observations: number
  failureRate: number | null
  averageDurationMs: number
  wastedDurationMs: number
  sameCommitTransitions: number
  lastObservedAt: string
  /** Exact testcase execution, distinct from a component-level aggregate. */
  lastRun?: TestRunProvenance & { observedAt: string }
  /** Bounded immutable observations; no failure messages, input values or stack traces. */
  recentRuns?: Array<{ state: 'passed' | 'failed' | 'skipped'; durationMs: number; run: TestRunProvenance & { observedAt: string } }>
  /** Direct evidence that a passed Playwright testcase needed retry attempts. */
  retryFlaky?: true
  /** Latest typed retry observation; failure text and stack output are never retained. */
  failedAttemptCount?: number
  failedAttemptDurationMs?: number
  /** Latest trusted run carrying direct retry-flaky evidence. */
  retryRun?: TestRunProvenance & { observedAt: string }
}

export interface TestRunHistoryPoint {
  component: string
  run: TestRunProvenance & { observedAt: string }
  states: Partial<Record<EvidenceKind, EvidenceState>>
  infrastructureStarted: number
  infrastructureStopped: number
}

export interface TestIntelligenceHistoryPoint {
  collectedAt: string
  components: number
  componentsWithExecutionEvidence: number
  failingEvidence: number
  missingEvidence: number
  staleEvidence: number
  unknownEvidence?: number
  unresolvedEvidence?: number
}

export interface TestAgentFinding {
  id: string
  checkType: string
  severity: 'WARNING' | 'CRITICAL'
  detectedAt: string
  title: string
  component: string
  rootCause: string | null
  proposalUrl: string | null
  status: string
}

/** Provenance of an evidence payload served by admin-ui: where it came from and how old it is. */
export interface TestEvidenceMeta {
  /** Whole-response composition; mixed means published/bundled aggregate plus per-running-commit rows. */
  source: 'bundled' | 'published-snapshot' | 'running-commit' | 'mixed' | 'unavailable'
  /** When the bundled snapshot was collected (null if unknown — never invented). */
  asOf: string | null
  ageSeconds: number | null
  stale: boolean
  /** When admin-ui last assembled this payload (its server-side cache refresh). */
  servedFrom: string
  dataset: {
    status: 'ready' | 'stale' | 'unavailable' | 'disabled'
    sourceSha: string | null
    runId: number | null
    runAttempt: number | null
    snapshot: string | null
    sha256: string | null
    collectedAt: string | null
    expiresAt: string | null
    pointerExpired: boolean | null
    snapshotAgeSeconds: number | null
    error?: string
  }
  runningCommits: {
    /** Null off-cluster: running commits cannot be read without the Kubernetes API. */
    known: number | null
    matchingSnapshot: number
    fromStore: number
    /** Of `fromStore`: tested on a different but build-identical commit. */
    fromEquivalentBuild: number
    fromBundledFallback: number
    mismatchedEvidence: number
  }
}
