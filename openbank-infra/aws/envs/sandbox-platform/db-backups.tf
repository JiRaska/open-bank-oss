# ---------------------------------------------------------------------------
# CNPG database backups — S3 + Pod Identity for barman-cloud (statements first).
#
# The statement-service period-close records carry the PSD2/ČNB retention
# obligation (ADR-0035: statements are re-rendered byte-identically from the
# StatementPeriod rows — losing the DB loses the legal record). Until now NO
# CNPG cluster had backups at all; this wires WAL archiving + scheduled base
# backups for statements-db as the pattern to roll out fleet-wide.
#
# Mechanism: EKS Pod Identity (same as cost-collector/external-dns — no OIDC
# annotations); CNPG pods run as the `statements-db` ServiceAccount, barman-cloud
# picks the credentials up through the AWS SDK default chain.
#
# Sandbox bucket lifecycle expires objects after 35 days — the legal 10y
# retention applies to PROD, where the lifecycle must be replaced by
# compliance-grade retention (object lock / glacier) before go-live (ADR-0027).
# ---------------------------------------------------------------------------

resource "aws_s3_bucket" "db_backups" {
  bucket        = "${local.cluster_name}-db-backups"
  force_destroy = true # sandbox only — prod must never set this
  tags          = { Project = "openbank", ManagedBy = "opentofu", Adr = "0035" }
}

resource "aws_s3_bucket_public_access_block" "db_backups" {
  bucket                  = aws_s3_bucket.db_backups.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_server_side_encryption_configuration" "db_backups" {
  bucket = aws_s3_bucket.db_backups.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

data "aws_iam_policy_document" "db_backups_policy" {
  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      aws_s3_bucket.db_backups.arn,
      "${aws_s3_bucket.db_backups.arn}/*",
    ]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
  # Recovery points must survive a compromised database pod. Versioning (below) turns the
  # backup role's DeleteObject/PutObject into "add a delete marker / a new version"; this
  # statement makes sure the same principal can never purge the older versions or switch
  # versioning and lifecycle off. It lives in the BUCKET policy, not the role policy, so a
  # later broadening of the role's own grants cannot quietly undo it.
  statement {
    sid    = "DenyBackupRoleRecoveryPointErasure"
    effect = "Deny"
    actions = [
      "s3:DeleteObjectVersion",
      "s3:PutBucketVersioning",
      "s3:PutLifecycleConfiguration",
      "s3:PutBucketPolicy",
      "s3:DeleteBucketPolicy",
      "s3:PutBucketObjectLockConfiguration",
    ]
    resources = [
      aws_s3_bucket.db_backups.arn,
      "${aws_s3_bucket.db_backups.arn}/*",
    ]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = [aws_iam_role.db_backups.arn]
    }
  }
}

resource "aws_s3_bucket_versioning" "db_backups" {
  bucket = aws_s3_bucket.db_backups.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_policy" "db_backups" {
  bucket     = aws_s3_bucket.db_backups.id
  policy     = data.aws_iam_policy_document.db_backups_policy.json
  depends_on = [aws_s3_bucket_public_access_block.db_backups]
}

resource "aws_s3_bucket_lifecycle_configuration" "db_backups" {
  bucket     = aws_s3_bucket.db_backups.id
  depends_on = [aws_s3_bucket_versioning.db_backups]
  rule {
    id     = "sandbox-expiry"
    status = "Enabled"
    filter {}
    expiration {
      days = 35
    }
    # With versioning on, an expired or barman-deleted object becomes NONCURRENT instead of
    # gone. Seven days is the window to notice a destructive compromise and restore the prior
    # versions; after it the storage is reclaimed as before. Steady-state cost: roughly one
    # week of churn (~0.7 GB/day measured 2026-10 on a ~23 GB bucket) ≈ 5 GB extra.
    noncurrent_version_expiration {
      noncurrent_days = 7
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 3
    }
  }
}

data "aws_iam_policy_document" "db_backups_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "db_backups" {
  name               = "${local.cluster_name}-db-backups"
  assume_role_policy = data.aws_iam_policy_document.db_backups_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Adr = "0035" }
}

# Least privilege across clusters. Every CNPG cluster shares this ONE role, so the boundary
# between them is drawn with the session tags EKS Pod Identity attaches to every credential it
# issues (kubernetes-namespace, kubernetes-service-account, eks-cluster-name, …; set by EKS,
# not by the pod). CNPG names the instance ServiceAccount after the Cluster, and every
# barmanObjectStore here writes to s3://<bucket>/<cluster-name> — so the SA tag IS the
# cluster's prefix, and a pod can only touch its own archive. That equality is load-bearing:
# a cluster whose destinationPath prefix differs from its SA would be denied, and a denied
# archive is easy to miss. check-db-backup-prefix-scope.py enforces it.
#
# `$${...}` is HCL's escape for a literal `${...}` — the IAM policy variable, resolved by AWS
# per request, not by OpenTofu.
locals {
  db_backup_own_prefix = "$${aws:PrincipalTag/kubernetes-service-account}"
}

data "aws_iam_policy_document" "db_backups" {
  statement {
    sid       = "BucketLocation"
    actions   = ["s3:GetBucketLocation"]
    resources = [aws_s3_bucket.db_backups.arn]
  }
  statement {
    sid       = "ListOwnPrefix"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.db_backups.arn]
    # IfExists: barman-cloud HEADs the bucket before archiving (HeadBucket is authorised as
    # s3:ListBucket and carries no s3:prefix). Denying that would stop every WAL archive. The
    # price is that an unprefixed listing returns key NAMES bucket-wide; object CONTENT stays
    # scoped by ObjectOps below.
    condition {
      test     = "StringLikeIfExists"
      variable = "s3:prefix"
      values   = [local.db_backup_own_prefix, "${local.db_backup_own_prefix}/*"]
    }
  }
  statement {
    sid = "ObjectOpsOwnPrefix"
    # barman-cloud needs delete for its retention sweep of expired base backups. With bucket
    # versioning that delete only adds a delete marker; DeleteObjectVersion is denied in the
    # bucket policy.
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.db_backups.arn}/${local.db_backup_own_prefix}/*"]
  }
  # The one deliberate cross-prefix grant: the restore-drill cluster (runbook-0003) recovers
  # FROM ledger-db's archive. Read-only, and only for that exact (namespace, SA) pair.
  statement {
    sid       = "LedgerDrillReadsLedgerArchive"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.db_backups.arn}/ledger-db/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-service-account"
      values   = ["ledger-db-drill"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-namespace"
      values   = ["ledger"]
    }
  }
  statement {
    sid       = "LedgerDrillListsLedgerArchive"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.db_backups.arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["ledger-db", "ledger-db/*"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-service-account"
      values   = ["ledger-db-drill"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-namespace"
      values   = ["ledger"]
    }
  }
}

resource "aws_iam_role_policy" "db_backups" {
  name   = "s3-backup-rw"
  role   = aws_iam_role.db_backups.id
  policy = data.aws_iam_policy_document.db_backups.json
}

# The separately deployed developer-memory restore drill reads its own database's
# archive. Keep the cross-prefix grant read-only and bound to its exact Pod Identity.
data "aws_iam_policy_document" "developer_memory_restore_read" {
  statement {
    sid       = "DeveloperMemoryRestoreListsSourceArchive"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [aws_s3_bucket.db_backups.arn]
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-service-account"
      values   = ["developer-memory-restore-test"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-namespace"
      values   = ["developer-memory"]
    }
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["developer-memory-db", "developer-memory-db/*"]
    }
  }
  statement {
    sid       = "DeveloperMemoryRestoreReadsSourceArchive"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.db_backups.arn}/developer-memory-db/*"]
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-service-account"
      values   = ["developer-memory-restore-test"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:PrincipalTag/kubernetes-namespace"
      values   = ["developer-memory"]
    }
  }
}

resource "aws_iam_role_policy" "developer_memory_restore_read" {
  name   = "developer-memory-restore-read"
  role   = aws_iam_role.db_backups.id
  policy = data.aws_iam_policy_document.developer_memory_restore_read.json
}

# CNPG runs the instance pods under a ServiceAccount named after the Cluster
# (statements-db). One association per backed-up cluster; add more as the
# pattern rolls out fleet-wide.
resource "aws_eks_pod_identity_association" "db_backups_statements" {
  cluster_name    = local.cluster_name
  namespace       = "statements"
  service_account = "statements-db"
  role_arn        = aws_iam_role.db_backups.arn
}

# Fleet rollout (critical money-path + compliance DBs). One association per CNPG cluster;
# the SA is named after the Cluster. All share the db_backups role, whose grants are scoped by
# the kubernetes-service-account session tag to s3://.../<sa>/ — so the SA name here MUST equal
# the cluster's destinationPath prefix (check-db-backup-prefix-scope.py). The matching gitops backup stanza +
# ScheduledBackup live in openbank-infra/gitops/components/<svc>/postgres.yaml.
locals {
  db_backup_clusters = {
    # Original fleet (compliance + money-path first)
    ledger = { namespace = "ledger", sa = "ledger-db" }
    # Restore-drill slot: permanent SA for point-in-time restore tests (runbook-0003).
    # Named "ledger-db-drill" so it never conflicts with the live cluster SA.
    ledger-drill = { namespace = "ledger", sa = "ledger-db-drill" }
    # Live backup and restore-drill identities for the separately deployed memory service.
    developer-memory         = { namespace = "developer-memory", sa = "developer-memory-db" }
    developer-memory-restore = { namespace = "developer-memory", sa = "developer-memory-restore-test" }
    balances                 = { namespace = "balances", sa = "balances-db" }
    accounts                 = { namespace = "accounts", sa = "accounts-db" }
    kyc                      = { namespace = "kyc", sa = "kyc-db" }
    consent                  = { namespace = "consent", sa = "consent-db" }
    sca                      = { namespace = "sca", sa = "sca-db" }
    audit                    = { namespace = "audit", sa = "audit-db" }
    sanctions                = { namespace = "sanctions", sa = "sanctions-db" }
    # Extended fleet — all remaining clusters with barmanObjectStore to openbank-sandbox-db-backups
    aml           = { namespace = "aml", sa = "aml-db" }
    dispute       = { namespace = "dispute", sa = "dispute-db" }
    fraud         = { namespace = "fraud", sa = "fraud-db" }
    fx            = { namespace = "fx", sa = "fx-db" }
    keycloak      = { namespace = "iam", sa = "keycloak-db" }
    interest      = { namespace = "interest", sa = "interest-db" }
    lending       = { namespace = "lending", sa = "lending-db" }
    factoring     = { namespace = "factoring", sa = "factoring-db" }
    apicurio      = { namespace = "messaging", sa = "apicurio-db" }
    notifications = { namespace = "notifications", sa = "notifications-db" }
    onboarding    = { namespace = "onboarding", sa = "onboarding-db" }
    pact-broker   = { namespace = "pact-broker", sa = "pact-broker-db" }
    party         = { namespace = "party", sa = "party-db" }
    card-issuance = { namespace = "payments", sa = "card-issuance-db" }
    # ADR-0283 phase 1 (#8809). Added in the same PR as the cluster, which is the WRONG order:
    # GitOps created the Cluster ~4 min after merge, this association existed only after a later
    # `tofu apply`, and EKS Pod Identity injects credentials at pod ADMISSION — so the primary
    # archived no WAL for ~8.7 h ("Unable to locate credentials") until it was recreated.
    # check-db-backup-associations.py --base now rejects that shape: association first (merged
    # and applied), backup config in a later gitops PR.
    card-processing  = { namespace = "payments", sa = "card-processing-db" }
    settlement       = { namespace = "payments", sa = "settlement-service-db" }
    swift-service    = { namespace = "payments", sa = "swift-service-db" }
    transaction      = { namespace = "payments", sa = "transaction-db" }
    sepa-payment     = { namespace = "payments", sa = "sepa-payment-db" }
    domestic-payment = { namespace = "payments", sa = "domestic-payment-db" }
    sepa-instant     = { namespace = "payments", sa = "sepa-instant-db" }
    clearing         = { namespace = "payments", sa = "clearing-db" }
    standing-order   = { namespace = "payments", sa = "standing-order-db" }
    pid              = { namespace = "pid", sa = "pid-db" }
    agent            = { namespace = "platform", sa = "agent-db" }
    case-coordinator = { namespace = "platform", sa = "case-coordinator-db" }
    psd2             = { namespace = "psd2", sa = "psd2-db" }
    security-scanner = { namespace = "security-scanner", sa = "security-scanner-db" }
    temporal         = { namespace = "temporal", sa = "temporal-db" }
    # Added by #1444. These three declared barmanObjectStore -> this bucket but were never
    # added here, so every WAL archive failed with "Unable to locate credentials" and they had
    # no backups at all — sdd-db for three days, alerting the whole time. The comment above
    # claiming "all remaining clusters" was simply untrue; check-db-backup-associations.py now
    # asserts it instead of trusting it.
    sdd = { namespace = "sdd", sa = "sdd-db" }
    # ADR-0301. Declared from the first commit rather than after the fact: a CNPG cluster whose
    # barmanObjectStore has no matching association archives to NOWHERE and says it succeeded —
    # archived_count rises, failed_count stays 0, ContinuousArchiving reads True, and the bucket
    # is empty. Only `aws s3 ls` can tell the two apart.
    wealth       = { namespace = "wealth", sa = "wealth-db" }
    tpp-registry = { namespace = "tpp-registry", sa = "tpp-registry-db" }
    # JiRaska/openbank-pricing#1: pricing moves under GitOps with a barmanObjectStore. Declared
    # BEFORE the manifest lands, so WAL archiving never runs without credentials.
    pricing = { namespace = "pricing", sa = "pricing-db" }
    vop     = { namespace = "payments", sa = "vop-db" }
    # pension-db (#12350): association lands and is applied BEFORE the cluster that archives with it.
    pension = { namespace = "pension", sa = "pension-db" }
    # pension-fund-db (#12350): association lands and is applied BEFORE the cluster
    # that archives with it (#12355), so WAL archiving never runs without credentials.
    pension-fund = { namespace = "pension-fund", sa = "pension-fund-db" }
    # tax-reporting-db (#5760): the owner decided to deploy tax-reporting-service. Association
    # lands and is applied BEFORE the cluster that archives with it, so WAL archiving never runs
    # without credentials.
    tax-reporting = { namespace = "tax-reporting", sa = "tax-reporting-db" }
    # Apply this Pod Identity association before syncing the statutory legal-process CNPG backup.
    legal-process = { namespace = "legal-process", sa = "legal-process-db" }
    # finrep-db: supervisory submission attempts + acknowledgements (ADR-0097 follow-up, #5914).
    # Association lands and is applied BEFORE the cluster that archives with it.
    finrep = { namespace = "finrep", sa = "finrep-db" }
    # ADR-0337: the pension company keeps its own books in its own ledger and treasury
    # instances (#12425). Associations land and are applied BEFORE the clusters that archive
    # with them, so WAL archiving never runs without credentials.
    ledger-pension-co   = { namespace = "ledger-pension-co", sa = "ledger-pension-co-db" }
    treasury-pension-co = { namespace = "treasury-pension-co", sa = "treasury-pension-co-db" }
    # Added by #1444 (second wave). These 11 declared NO backup at all — they never even
    # attempted an archive, so nothing alerted, and they would have had no recovery point the
    # first time anyone needed one. The matching barmanObjectStore + ScheduledBackup + a bounded
    # max_wal_size were added to their gitops manifests in the same change.
    anacredit  = { namespace = "anacredit", sa = "anacredit-db" }
    authzaudit = { namespace = "authz-policy-auditor", sa = "authzaudit-db" }
    billing    = { namespace = "billing", sa = "billing-db" }
    # campaign was the ONE cluster in the fleet whose backups had never worked. Its
    # gitops manifest declares a barmanObjectStore (s3://…/campaign-db) and a
    # ScheduledBackup, so Postgres kept trying to archive and kept failing —
    # `barman-cloud-wal-archive: exit status 4`, ContinuousArchiving=False, ~48h of
    # PostgresWALArchiveFailing. Backups were switched on and the permission to
    # perform them never was.
    #
    # This is NOT the 2026-07-19 failure mode (#1759), where the association existed
    # and EKS Pod Identity simply missed injecting credentials at admission during a
    # node roll; there the fix was a pod restart. Checked here first: the agent is
    # 31/31 healthy and a restart still produced a pod with no
    # AWS_CONTAINER_CREDENTIALS_FULL_URI, because there was no association to inject.
    #
    # Measured 2026-08-02 across the live fleet: 52 CNPG clusters declare
    # barmanObjectStore, 51 archive fine, and campaign was the only one broken.
    campaign         = { namespace = "campaign", sa = "campaign-db" }
    communication    = { namespace = "communication", sa = "communication-db" }
    referral         = { namespace = "referral", sa = "referral-db" }
    devops           = { namespace = "devops-agent", sa = "devops-db" }
    docstruth        = { namespace = "docs-truth-agent", sa = "docstruth-db" }
    document-service = { namespace = "documents", sa = "document-service-db" }
    finops           = { namespace = "finops-agent", sa = "finops-db" }
    flakytest        = { namespace = "flaky-test-hunter", sa = "flakytest-db" }
    govaudit         = { namespace = "governance-auditor", sa = "govaudit-db" }
    liveness         = { namespace = "control-liveness-sentinel", sa = "liveness-db" }
    product-catalog  = { namespace = "accounts", sa = "product-catalog-db" }
    releasesteward   = { namespace = "release-steward", sa = "releasesteward-db" }
    # delegation-db is the FOURTH time this list has been the thing that lagged a new cluster,
    # and the first one where the gate built to prevent it had already said so. It shipped
    # 2026-08-02 with a barmanObjectStore, a ScheduledBackup, and no association, so every WAL
    # archive failed from the first minute:
    #
    #   Barman cloud WAL archive check exception: Unable to locate credentials
    #
    # Confirmed the same way campaign was, rather than assumed: the pod carries no
    # AWS_CONTAINER_CREDENTIALS_FULL_URI at all (accounts-db-1 does), so this is a missing
    # association and not the #1759 admission-injection race a restart fixes. IMDS is
    # unreachable from pods, so there is no fallback credential path — the archive can only
    # ever fail.
    #
    # check-db-backup-associations.py flagged it correctly and the change merged anyway,
    # because the gate was advisory. That is the actual defect this entry pays for, and it is
    # fixed alongside: a check that can only ever be right about "this database has no
    # backups" has no judgement left to exercise, so advisory just made it mergeable. The gate
    # is now enforced.
    delegation = { namespace = "delegation", sa = "delegation-db" }
    kyb        = { namespace = "kyb", sa = "kyb-db" }
    # Added by #3555 with their barmanObjectStore + ScheduledBackup in the same change — the two
    # clusters that still declared NO backup at all, out of 55. Both are `instances: 1`, so they
    # had neither a replica nor a recovery point: a lost EBS volume was total data loss.
    #
    # They are the counterpart to the second wave above, and they stayed hidden for a different
    # reason. mcp-db's runbook actively asserted the opposite — "RPO target: <= 5 min (continuous
    # archiving)" — because the runbook generator decided "has a backup" with a whole-file
    # substring test that matched the OPA bundle's embedded rules.yaml prose (#3508, #3551).
    # litellm-db carried a comment declining backups "matching devops-agent's pattern", written
    # after #1444/#1452 had already given devops-agent and the other seven control-plane agent
    # DBs a barmanObjectStore each. Two different kinds of false statement, one effect.
    mcp     = { namespace = "platform", sa = "mcp-db" }
    litellm = { namespace = "ai-platform", sa = "litellm-db" }
    # langfuse-db arrives with the self-hosted LLM-observability store (ADR-0265). Same reason as
    # every entry above: its Cluster declares a barmanObjectStore into this bucket, and without the
    # association here every WAL archive fails with "Unable to locate credentials" while the pod
    # stays Ready — a cluster with no recovery point and nothing anywhere going red about it. The
    # `db-backup-association` gate is what caught this one before it merged.
    langfuse = { namespace = "ai-platform", sa = "langfuse-db" }
    # copilot-db arrives with the durable conversation-history store (#3710). Its gitops
    # manifest declares a barmanObjectStore into this bucket, so without the association here
    # every WAL archive would fail with "Unable to locate credentials" and the cluster would
    # have no recovery point at all — the #1444 failure mode, caught this time by
    # check-db-backup-associations.py before the cluster ever existed rather than days after.
    copilot = { namespace = "platform", sa = "copilot-db" }
    # engagement-db was the last cluster in the fleet with NO backup at all — no
    # barmanObjectStore, therefore no archive attempt, therefore no alert. The loud version of
    # this (campaign-db, above) failed for ~48h and was visible the whole time; the silent
    # version is worse and had been true since the cluster was created. Enumerated from the
    # `kind: Cluster` manifests rather than from the rollout comments in this file, which have
    # asserted "all remaining clusters" incorrectly three times now (#1444).
    engagement = { namespace = "engagement", sa = "engagement-db" }
    # Reserve the Pod Identity association before the reviewed Incentive CNPG Cluster is synced.
    # The future Cluster uses barmanObjectStore under incentive-db; declaring its service account
    # here prevents the otherwise silent "Ready but no WAL archive credentials" failure at first boot.
    incentive = { namespace = "incentive", sa = "incentive-db" }
    context   = { namespace = "context", sa = "context-db" }
    # ADR-0314. Declared with the cluster, never after: a barmanObjectStore with no association
    # archives to NOWHERE and reports success (only `aws s3 ls` tells the two apart).
    risk = { namespace = "risk", sa = "risk-db" }
    # #9800. Declared with the cluster, never after: a barmanObjectStore with no association
    # archives to NOWHERE and reports success (only `aws s3 ls` tells the two apart).
    loyalty = { namespace = "loyalty", sa = "loyalty-db" }
    # ADR-0315 (money-path). Declared with the cluster, never after: a barmanObjectStore with no
    # association archives to NOWHERE and reports success (only `aws s3 ls` tells the two apart).
    treasury = { namespace = "treasury", sa = "treasury-db" }
    # ADR-0408 S4: the vuln-intel-watcher keeps its triage notes and the record of what it decided
    # not to report only in this database. Applied BEFORE its cluster archives (Pod Identity injects
    # credentials at admission).
    vuln-intel-watcher = { namespace = "vuln-intel-watcher", sa = "vulnintel-db" }
  }
}

resource "aws_eks_pod_identity_association" "db_backups_fleet" {
  for_each = local.db_backup_clusters

  cluster_name    = local.cluster_name
  namespace       = each.value.namespace
  service_account = each.value.sa
  role_arn        = aws_iam_role.db_backups.arn
}

output "db_backups_bucket" {
  value = aws_s3_bucket.db_backups.bucket
}
