# ---------------------------------------------------------------------------
# Runtime vulnerability findings export (ADR-0408 S3b).
#
# The hourly vuln-findings CronJob already folds Trivy Operator reports into
# ConfigMap infra-vulns for admin-ui. vex-triage.py runs in GitHub Actions, and
# no workflow in this repo has cluster credentials. This bucket is the hand-off,
# same shape as the standing-critical digest (ADR-0382):
#
#   writer — EKS Pod Identity for admin-ui/vuln-findings; s3:PutObject on
#            runtime/vuln-findings.json.gz; Get only the exact scan cache. No List or Delete.
#   reader — GitHub OIDC, main of this repo, vex-triage.yml only; Get on that
#            one key. It cannot write, so triage cannot forge the inventory.
#   rescan — separate GitHub OIDC workflow, read primary export, read/write exact
#            scan cache only, pull immutable bank ECR images read-only.
#
# The private object and bounded admin UI projection share one collector observation.
# The private rescan inventory and all-severity index stay in the restricted object.
# Versioned so an overwrite stays recoverable.
# ---------------------------------------------------------------------------

resource "aws_s3_bucket" "vuln_findings" {
  # Must equal VULN_FINDINGS_BUCKET in gitops/components/infra-vuln-scanner/vuln-findings.yaml
  # and the bucket in .github/workflows/vex-triage.yml.
  bucket        = "${local.cluster_name}-vuln-findings"
  force_destroy = false
  tags          = { Project = "openbank", ManagedBy = "opentofu", Adr = "0408" }
}

resource "aws_s3_bucket_versioning" "vuln_findings" {
  bucket = aws_s3_bucket.vuln_findings.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_public_access_block" "vuln_findings" {
  bucket                  = aws_s3_bucket.vuln_findings.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_server_side_encryption_configuration" "vuln_findings" {
  bucket = aws_s3_bucket.vuln_findings.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

data "aws_iam_policy_document" "vuln_findings_bucket" {
  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      aws_s3_bucket.vuln_findings.arn,
      "${aws_s3_bucket.vuln_findings.arn}/*",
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
}

resource "aws_s3_bucket_policy" "vuln_findings" {
  bucket     = aws_s3_bucket.vuln_findings.id
  policy     = data.aws_iam_policy_document.vuln_findings_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.vuln_findings]
}

resource "aws_s3_bucket_lifecycle_configuration" "vuln_findings" {
  bucket = aws_s3_bucket.vuln_findings.id
  rule {
    id     = "findings-retention"
    status = "Enabled"
    filter {}
    expiration {
      days = 30
    }
    noncurrent_version_expiration {
      noncurrent_days = 90
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
  depends_on = [aws_s3_bucket_versioning.vuln_findings]
}

data "aws_iam_policy_document" "vuln_findings_writer_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "vuln_findings_writer" {
  name               = "${local.cluster_name}-vuln-findings-writer"
  assume_role_policy = data.aws_iam_policy_document.vuln_findings_writer_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Adr = "0408" }
}

data "aws_iam_policy_document" "vuln_findings_writer" {
  statement {
    sid       = "PutFindingsOnly"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.vuln_findings.arn}/runtime/vuln-findings.json.gz"]
  }
  statement {
    sid       = "ReadExactScanCache"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.vuln_findings.arn}/runtime/exact-scans.json.gz"]
  }
}

resource "aws_iam_role_policy" "vuln_findings_writer" {
  name   = "vuln-findings-put-export"
  role   = aws_iam_role.vuln_findings_writer.id
  policy = data.aws_iam_policy_document.vuln_findings_writer.json
}

resource "aws_eks_pod_identity_association" "vuln_findings_writer" {
  cluster_name    = local.cluster_name
  namespace       = "admin-ui"
  service_account = "vuln-findings"
  role_arn        = aws_iam_role.vuln_findings_writer.arn
}

data "aws_iam_policy_document" "vuln_findings_reader_assume" {
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github_actions.arn]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:sub"
      values   = ["repo:${local.ci_github_repo}:ref:refs/heads/main"]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:job_workflow_ref"
      values = [
        "${local.ci_github_repo}/.github/workflows/vex-triage.yml@refs/heads/main",
      ]
    }
  }
}

resource "aws_iam_role" "vuln_findings_reader" {
  name                 = "${local.cluster_name}-vuln-findings-reader"
  assume_role_policy   = data.aws_iam_policy_document.vuln_findings_reader_assume.json
  max_session_duration = 3600
  tags                 = { Project = "openbank", ManagedBy = "opentofu", Adr = "0408" }
}

data "aws_iam_policy_document" "vuln_findings_reader" {
  statement {
    sid       = "ReadFindings"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.vuln_findings.arn}/runtime/vuln-findings.json.gz"]
  }
}

resource "aws_iam_role_policy" "vuln_findings_reader" {
  name   = "vuln-findings-read-export"
  role   = aws_iam_role.vuln_findings_reader.id
  policy = data.aws_iam_policy_document.vuln_findings_reader.json
}

output "vuln_findings_reader_role_arn" {
  description = "Set as repository variable VULN_FINDINGS_READER_ROLE_ARN for vex-triage.yml."
  value       = aws_iam_role.vuln_findings_reader.arn
}

# The rescan workflow has no Kubernetes access and cannot replace the primary export.
data "aws_iam_policy_document" "vuln_findings_rescan_assume" {
  statement {
    actions = ["sts:AssumeRoleWithWebIdentity"]
    principals {
      type        = "Federated"
      identifiers = [aws_iam_openid_connect_provider.github_actions.arn]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:aud"
      values   = ["sts.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:sub"
      values   = ["repo:${local.ci_github_repo}:ref:refs/heads/main"]
    }
    condition {
      test     = "StringEquals"
      variable = "${local.ci_oidc_host}:job_workflow_ref"
      values   = ["${local.ci_github_repo}/.github/workflows/runtime-digest-rescan.yml@refs/heads/main"]
    }
  }
}

resource "aws_iam_role" "vuln_findings_rescan" {
  name                 = "${local.cluster_name}-vuln-findings-rescan"
  assume_role_policy   = data.aws_iam_policy_document.vuln_findings_rescan_assume.json
  max_session_duration = 10800
  tags                 = { Project = "openbank", ManagedBy = "opentofu", Adr = "0408" }
}

data "aws_iam_policy_document" "vuln_findings_rescan" {
  statement {
    sid       = "ReadRuntimeInventory"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.vuln_findings.arn}/runtime/vuln-findings.json.gz"]
  }
  statement {
    sid       = "ReadWriteExactScanCache"
    actions   = ["s3:GetObject", "s3:PutObject"]
    resources = ["${aws_s3_bucket.vuln_findings.arn}/runtime/exact-scans.json.gz"]
  }
  statement {
    sid       = "CheckOnlyExactCacheObject"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.vuln_findings.arn]
    condition {
      test     = "StringEquals"
      variable = "s3:prefix"
      values   = ["runtime/exact-scans.json.gz"]
    }
  }
  statement {
    sid       = "EcrRegistryAuthentication"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"] # This action cannot be scoped to an ECR repository.
  }
  statement {
    sid     = "PullOnlyBankRuntimeImages"
    actions = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
    resources = concat(
      ["arn:aws:ecr:${local.region}:${data.aws_caller_identity.current.account_id}:repository/openbank-*"],
      # Only already-cached immutable bytes from the declared pull-through
      # namespaces. No repository creation, image upload or upstream import.
      [for prefix in ["quay", "docker-hub", "ghcr", "k8s", "ecr-public"] :
      "arn:aws:ecr:${local.region}:${data.aws_caller_identity.current.account_id}:repository/${prefix}/*"],
      # Bank-owned mirror namespaces holding the platform infrastructure images
      # that run pinned by digest (Kyverno, Trivy + operator, Karpenter, and the
      # mirrored EKS add-on agents). They are not pull-through caches. Without
      # read access here the exact rescan can never verify these identities, so
      # exactScanCoverage never completes and the runtime VEX triage auto-close
      # deadlocks with every stale issue held open (ADR-0408 D6).
      [for prefix in ["eks", "karpenter", "mirror-gcr", "reg-kyverno"] :
      "arn:aws:ecr:${local.region}:${data.aws_caller_identity.current.account_id}:repository/${prefix}/*"],
      # Amazon publishes this EKS-managed registry account for eu-north-1:
      # https://docs.aws.amazon.com/eks/latest/userguide/add-ons-images.html
      # These exact add-on repository names are publisher-owned, not a grant
      # over the account or a wildcard namespace. Other regions fail closed.
      [for repository in [
        "amazon-k8s-cni",
        "amazon-k8s-cni-init",
        "amazon/aws-network-policy-agent",
        "eks/aws-ebs-csi-driver",
        "eks/coredns",
        "eks/csi-attacher",
        "eks/csi-node-driver-registrar",
        "eks/csi-provisioner",
        "eks/csi-resizer",
        "eks/csi-snapshotter",
        "eks/eks-node-monitoring-agent",
        "eks/eks-pod-identity-agent",
        "eks/kube-proxy",
        "eks/livenessprobe",
      ] : "arn:aws:ecr:${local.region}:602401143452:repository/${repository}" if local.region == "eu-north-1"]
    )
  }
}

resource "aws_iam_role_policy" "vuln_findings_rescan" {
  name   = "vuln-findings-rescan-cache-and-pull"
  role   = aws_iam_role.vuln_findings_rescan.id
  policy = data.aws_iam_policy_document.vuln_findings_rescan.json
}

output "vuln_findings_rescan_role_arn" {
  description = "Set as repository variable RUNTIME_DIGEST_RESCAN_ROLE_ARN for runtime-digest-rescan.yml."
  value       = aws_iam_role.vuln_findings_rescan.arn
}
