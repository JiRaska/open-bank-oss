locals {
  prowler_name      = "sandbox-posture"
  prowler_namespace = "sandbox-posture"
  # Docker Hub origin image addressed through the private ECR pull-through rule, written
  # verbatim as Kyverno's ecr-pull-through-rewrite-cel would rewrite it (see arc-runner-reaper.tf).
  prowler_image = "${data.aws_caller_identity.current.account_id}.dkr.ecr.${data.aws_region.current.region}.amazonaws.com/${aws_ecr_pull_through_cache_rule.docker.ecr_repository_prefix}/prowlercloud/prowler:5.55.0@sha256:04538c3d4e52f7ec31317ed4f6e3869ab497a0ab8145ec76c480b25a0ab4f86f"
}

data "aws_eks_cluster" "prowler" {
  name = local.cluster_name
}

resource "aws_s3_bucket" "prowler_reports" {
  bucket = "${local.cluster_name}-posture-reports"
}

resource "aws_s3_bucket_public_access_block" "prowler_reports" {
  bucket                  = aws_s3_bucket.prowler_reports.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "prowler_reports" {
  bucket = aws_s3_bucket.prowler_reports.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "prowler_reports" {
  bucket = aws_s3_bucket.prowler_reports.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "prowler_reports" {
  bucket = aws_s3_bucket.prowler_reports.id
  rule {
    id     = "expire-pilot-evidence"
    status = "Enabled"
    filter { prefix = "reports/" }
    expiration { days = 30 }
  }
}

data "aws_iam_policy_document" "prowler_trust" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/eks-cluster-name"
      values   = [local.cluster_name]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/kubernetes-namespace"
      values   = [local.prowler_namespace]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:RequestTag/kubernetes-service-account"
      values   = [local.prowler_name]
    }
  }
}

resource "aws_iam_role" "prowler" {
  name               = "${local.cluster_name}-posture"
  assume_role_policy = data.aws_iam_policy_document.prowler_trust.json
}

data "aws_iam_policy_document" "prowler" {
  statement {
    actions   = ["s3:ListAllMyBuckets", "s3:GetAccountPublicAccessBlock", "eks:ListClusters"]
    resources = ["*"]
  }
  statement {
    actions   = ["eks:DescribeCluster"]
    resources = [data.aws_eks_cluster.prowler.arn]
  }
  statement {
    actions = [
      "s3:GetBucketLocation", "s3:GetBucketPublicAccessBlock", "s3:GetBucketPolicy",
      "s3:GetEncryptionConfiguration", "s3:GetBucketAcl", "s3:GetBucketOwnershipControls",
    ]
    resources = [aws_s3_bucket.db_backups.arn, aws_s3_bucket.prowler_reports.arn]
  }
  statement {
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.prowler_reports.arn}/reports/*"]
  }
}

resource "aws_iam_role_policy" "prowler" {
  name   = "posture-evidence"
  role   = aws_iam_role.prowler.id
  policy = data.aws_iam_policy_document.prowler.json
}

resource "aws_eks_pod_identity_association" "prowler" {
  cluster_name    = local.cluster_name
  namespace       = local.prowler_namespace
  service_account = local.prowler_name
  role_arn        = aws_iam_role.prowler.arn
}

resource "kubectl_manifest" "prowler_namespace" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "Namespace"
    metadata = {
      name   = local.prowler_namespace
      labels = { "pod-security.kubernetes.io/enforce" = "restricted" }
    }
  })
}

# The scanner is a batch Job with no inbound traffic. The namespace is tofu-managed, so the
# gitops NetworkPolicy generator never sees it; select every pod with an empty ingress list so
# nothing can reach the scanner (egress to the AWS and Kubernetes APIs is untouched).
resource "kubectl_manifest" "prowler_ingress_deny" {
  yaml_body = yamlencode({
    apiVersion = "networking.k8s.io/v1"
    kind       = "NetworkPolicy"
    metadata   = { name = "default-deny-ingress", namespace = local.prowler_namespace }
    spec       = { podSelector = {}, policyTypes = ["Ingress"] }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "prowler_account" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ServiceAccount"
    metadata   = { name = local.prowler_name, namespace = local.prowler_namespace }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "prowler_role" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = local.prowler_name, namespace = "ledger" }
    rules      = [{ apiGroups = [""], resources = ["pods"], verbs = ["get", "list"] }]
  })
}

resource "kubectl_manifest" "prowler_binding" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = local.prowler_name, namespace = "ledger" }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = local.prowler_name }
    subjects   = [{ kind = "ServiceAccount", name = local.prowler_name, namespace = local.prowler_namespace }]
  })
  depends_on = [kubectl_manifest.prowler_account, kubectl_manifest.prowler_role]
}

locals {
  prowler_platform_namespaces = setsubtract(
    toset(jsondecode(file("${path.module}/posture-namespaces.json"))),
    toset(["ledger"]),
  )
}

resource "kubectl_manifest" "prowler_platform_role" {
  for_each = local.prowler_platform_namespaces
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = local.prowler_name, namespace = each.key }
    rules      = [{ apiGroups = [""], resources = ["pods"], verbs = ["get", "list"] }]
  })
}

resource "kubectl_manifest" "prowler_platform_binding" {
  for_each = local.prowler_platform_namespaces
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = local.prowler_name, namespace = each.key }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = local.prowler_name }
    subjects   = [{ kind = "ServiceAccount", name = local.prowler_name, namespace = local.prowler_namespace }]
  })
  depends_on = [kubectl_manifest.prowler_account, kubectl_manifest.prowler_platform_role]
}

resource "kubectl_manifest" "prowler_script" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ConfigMap"
    metadata   = { name = local.prowler_name, namespace = local.prowler_namespace }
    data = {
      "prowler.py"              = file("${path.module}/prowler.py")
      "posture-namespaces.json" = file("${path.module}/posture-namespaces.json")
    }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "prowler_cron" {
  yaml_body = yamlencode({
    apiVersion = "batch/v1"
    kind       = "CronJob"
    metadata   = { name = local.prowler_name, namespace = local.prowler_namespace }
    spec = {
      schedule                   = "23 4 * * *"
      timeZone                   = "Etc/UTC"
      concurrencyPolicy          = "Forbid"
      startingDeadlineSeconds    = 1800
      successfulJobsHistoryLimit = 1
      failedJobsHistoryLimit     = 2
      jobTemplate = {
        spec = {
          backoffLimit          = 1
          activeDeadlineSeconds = 1800
          template = {
            metadata = { labels = { "app.kubernetes.io/name" = local.prowler_name } }
            spec = {
              serviceAccountName = local.prowler_name
              restartPolicy      = "Never"
              securityContext    = { runAsNonRoot = true, runAsUser = 1000, runAsGroup = 1000, fsGroup = 1000, seccompProfile = { type = "RuntimeDefault" } }
              volumes            = [{ name = "script", configMap = { name = local.prowler_name } }, { name = "tmp", emptyDir = { sizeLimit = "128Mi" } }]
              containers = [{
                name    = "prowler"
                image   = local.prowler_image
                command = ["/home/prowler/.venv/bin/python", "/app/prowler.py"]
                env = [
                  { name = "HOME", value = "/tmp" },
                  { name = "AWS_EC2_METADATA_DISABLED", value = "true" },
                  { name = "AWS_REGION", value = local.region },
                  { name = "REPORT_BUCKET", value = aws_s3_bucket.prowler_reports.id },
                  { name = "REPORT_BUCKET_ARN", value = aws_s3_bucket.prowler_reports.arn },
                  { name = "CLUSTER_ARN", value = data.aws_eks_cluster.prowler.arn },
                  { name = "BACKUP_BUCKET_ARN", value = aws_s3_bucket.db_backups.arn },
                ]
                resources       = { requests = { cpu = "100m", memory = "256Mi" }, limits = { cpu = "1", memory = "768Mi" } }
                securityContext = { allowPrivilegeEscalation = false, readOnlyRootFilesystem = true, capabilities = { drop = ["ALL"] } }
                volumeMounts    = [{ name = "script", mountPath = "/app", readOnly = true }, { name = "tmp", mountPath = "/tmp" }]
              }]
            }
          }
        }
      }
    }
  })
  depends_on = [
    kubectl_manifest.prowler_platform_binding,
    aws_eks_pod_identity_association.prowler, aws_iam_role_policy.prowler, aws_s3_bucket_public_access_block.prowler_reports,
    aws_s3_bucket_server_side_encryption_configuration.prowler_reports, aws_s3_bucket_policy.prowler_reports,
    kubectl_manifest.prowler_binding, kubectl_manifest.prowler_script, kubectl_manifest.prowler_ingress_deny,
  ]
}

# Account-wide read-only CI roles also have S3 reads. Keep evidence restricted to Identity Center
# administrators, and check counts to the overview projector, whatever identity allow a caller has.
data "aws_iam_policy_document" "prowler_reports" {
  statement {
    sid       = "DenyNonAdminReportReads"
    effect    = "Deny"
    actions   = ["s3:GetObject*", "s3:ListBucketVersions", "s3:ListBucketMultipartUploads"]
    resources = [aws_s3_bucket.prowler_reports.arn, "${aws_s3_bucket.prowler_reports.arn}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnNotLike"
      variable = "aws:PrincipalArn"
      values = [
        "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_AdministratorAccess_*",
        "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/aws-reserved/sso.amazonaws.com/*/AWSReservedSSO_AdministratorAccess_*",
        aws_iam_role.posture_overview.arn,
      ]
    }
  }

  # HeadBucket is authorised by s3:ListBucket. The AWS provider reads a 403 from it as "bucket
  # gone", drops the bucket from state and replaces its public access block, encryption and
  # policy. The tofu roles must therefore pass this check; report contents stay denied above.
  statement {
    sid       = "DenyNonAdminReportListing"
    effect    = "Deny"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.prowler_reports.arn]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnNotLike"
      variable = "aws:PrincipalArn"
      values = [
        "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_AdministratorAccess_*",
        "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/aws-reserved/sso.amazonaws.com/*/AWSReservedSSO_AdministratorAccess_*",
        aws_iam_role.posture_overview.arn,
        aws_iam_role.ci_tofu_plan.arn,
        aws_iam_role.ci_tofu_apply.arn,
      ]
    }
  }

  # The overview projector passes the two denies above only to read check counts. Raw OCSF and
  # scanner logs name resources, so they stay out of its reach whatever its own policy says.
  statement {
    sid           = "DenyOverviewRawEvidence"
    effect        = "Deny"
    actions       = ["s3:GetObject*"]
    not_resources = ["${aws_s3_bucket.prowler_reports.arn}/reports/*/summary.json"]
    principals {
      type        = "AWS"
      identifiers = [aws_iam_role.posture_overview.arn]
    }
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.prowler_reports.arn, "${aws_s3_bucket.prowler_reports.arn}/*"]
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

resource "aws_s3_bucket_policy" "prowler_reports" {
  bucket     = aws_s3_bucket.prowler_reports.id
  policy     = data.aws_iam_policy_document.prowler_reports.json
  depends_on = [aws_s3_bucket_public_access_block.prowler_reports]
}
