# Daily refresh of the private posture overview in the admin console. A separate identity from the
# scanner: it can read the scan's check counts and change one Secret, and nothing else.
locals {
  posture_overview_name = "posture-overview"
  # Published by the full review, together with the Role that lets the console read it.
  posture_overview_namespace = "sandbox-posture-poc"
  posture_overview_secret    = "posture-admin-overview"
}

data "aws_iam_policy_document" "posture_overview_trust" {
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
      values   = [local.posture_overview_name]
    }
  }
}

resource "aws_iam_role" "posture_overview" {
  name               = "${local.cluster_name}-posture-overview"
  assume_role_policy = data.aws_iam_policy_document.posture_overview_trust.json
}

data "aws_iam_policy_document" "posture_overview" {
  statement {
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.prowler_reports.arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["reports/*"]
    }
  }
  statement {
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.prowler_reports.arn}/reports/*/summary.json"]
  }
}

resource "aws_iam_role_policy" "posture_overview" {
  name   = "posture-check-counts"
  role   = aws_iam_role.posture_overview.id
  policy = data.aws_iam_policy_document.posture_overview.json
}

resource "aws_eks_pod_identity_association" "posture_overview" {
  cluster_name    = local.cluster_name
  namespace       = local.prowler_namespace
  service_account = local.posture_overview_name
  role_arn        = aws_iam_role.posture_overview.arn
}

resource "kubectl_manifest" "posture_overview_account" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ServiceAccount"
    metadata   = { name = local.posture_overview_name, namespace = local.prowler_namespace }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "posture_overview_role" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = local.posture_overview_name, namespace = local.posture_overview_namespace }
    rules = [{
      apiGroups     = [""]
      resources     = ["secrets"]
      resourceNames = [local.posture_overview_secret]
      verbs         = ["get", "patch"]
    }]
  })
}

resource "kubectl_manifest" "posture_overview_binding" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = local.posture_overview_name, namespace = local.posture_overview_namespace }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = local.posture_overview_name }
    subjects   = [{ kind = "ServiceAccount", name = local.posture_overview_name, namespace = local.prowler_namespace }]
  })
  depends_on = [kubectl_manifest.posture_overview_account, kubectl_manifest.posture_overview_role]
}

locals {
  posture_platform_targets = {
    for target in jsondecode(file("${path.module}/posture-platform-targets.json")) : target.namespace => target...
  }
}

resource "kubectl_manifest" "posture_platform_read_role" {
  for_each = local.posture_platform_targets
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = local.posture_overview_name, namespace = each.key }
    rules = concat(
      [for target in each.value : {
        apiGroups     = [target.group]
        resources     = [target.resource]
        resourceNames = [target.name]
        verbs         = ["get"]
      } if target.name != null],
      [for target in each.value : {
        apiGroups = [target.group]
        resources = [target.resource]
        verbs     = ["list"]
      } if target.name == null],
    )
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "posture_platform_read_binding" {
  for_each = local.posture_platform_targets
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = local.posture_overview_name, namespace = each.key }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = local.posture_overview_name }
    subjects   = [{ kind = "ServiceAccount", name = local.posture_overview_name, namespace = local.prowler_namespace }]
  })
  depends_on = [kubectl_manifest.posture_overview_account, kubectl_manifest.posture_platform_read_role]
}

resource "kubectl_manifest" "posture_overview_script" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ConfigMap"
    metadata   = { name = local.posture_overview_name, namespace = local.prowler_namespace }
    data = {
      "posture-cis-mappings.json"     = file("${path.module}/posture-cis-mappings.json")
      "posture_cis_catalog.py"        = file("${path.module}/posture_cis_catalog.py")
      "posture_platform.py"           = file("${path.module}/posture_platform.py")
      "posture-platform-targets.json" = file("${path.module}/posture-platform-targets.json")
      "posture_overview.py"           = file("${path.module}/posture_overview.py")
      "posture-namespaces.json"       = file("${path.module}/posture-namespaces.json")
    }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "posture_overview_cron" {
  yaml_body = yamlencode({
    apiVersion = "batch/v1"
    kind       = "CronJob"
    metadata = {
      name      = local.posture_overview_name
      namespace = local.prowler_namespace
      # Budget for CronJobSuccessStale (prometheus-rules-jobs.yaml): two missed daily runs plus slack.
      annotations = { "openbank.tech/max-success-age-seconds" = "180000" }
    }
    spec = {
      # The scan starts at 04:23, at most 30 minutes late, and may retry once within 10 minutes.
      schedule                   = "23 5 * * *"
      timeZone                   = "Etc/UTC"
      concurrencyPolicy          = "Forbid"
      startingDeadlineSeconds    = 1800
      successfulJobsHistoryLimit = 1
      failedJobsHistoryLimit     = 2
      jobTemplate = {
        spec = {
          backoffLimit          = 2
          activeDeadlineSeconds = 900 # a cold node first pulls the large scanner image
          template = {
            metadata = { labels = { "app.kubernetes.io/name" = local.posture_overview_name } }
            spec = {
              serviceAccountName = local.posture_overview_name
              restartPolicy      = "Never"
              securityContext    = { runAsNonRoot = true, runAsUser = 1000, runAsGroup = 1000, fsGroup = 1000, seccompProfile = { type = "RuntimeDefault" } }
              volumes            = [{ name = "script", configMap = { name = local.posture_overview_name } }, { name = "tmp", emptyDir = { sizeLimit = "16Mi" } }]
              containers = [{
                name    = "projector"
                image   = local.prowler_image # already pinned and cached; provides Python and boto3
                command = ["/home/prowler/.venv/bin/python", "/app/posture_overview.py"]
                env = [
                  { name = "HOME", value = "/tmp" },
                  { name = "AWS_EC2_METADATA_DISABLED", value = "true" },
                  { name = "AWS_REGION", value = local.region },
                  { name = "REPORT_BUCKET", value = aws_s3_bucket.prowler_reports.id },
                  { name = "OVERVIEW_PATH", value = "/api/v1/namespaces/${local.posture_overview_namespace}/secrets/${local.posture_overview_secret}" },
                ]
                resources       = { requests = { cpu = "50m", memory = "128Mi" }, limits = { cpu = "500m", memory = "256Mi" } }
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
    aws_eks_pod_identity_association.posture_overview, aws_iam_role_policy.posture_overview, aws_s3_bucket_policy.prowler_reports,
    kubectl_manifest.posture_platform_read_binding,
    kubectl_manifest.posture_overview_binding, kubectl_manifest.posture_overview_script, kubectl_manifest.prowler_ingress_deny,
  ]
}

moved {
  from = kubectl_manifest.posture_platform_read_role["keycloak"]
  to   = kubectl_manifest.posture_platform_read_role["iam"]
}

moved {
  from = kubectl_manifest.posture_platform_read_role["kafka"]
  to   = kubectl_manifest.posture_platform_read_role["messaging"]
}

moved {
  from = kubectl_manifest.posture_platform_read_role["openbao"]
  to   = kubectl_manifest.posture_platform_read_role["argocd"]
}

moved {
  from = kubectl_manifest.posture_platform_read_role["cnpg"]
  to   = kubectl_manifest.posture_platform_read_role["ledger"]
}

moved {
  from = kubectl_manifest.posture_platform_read_binding["keycloak"]
  to   = kubectl_manifest.posture_platform_read_binding["iam"]
}

moved {
  from = kubectl_manifest.posture_platform_read_binding["kafka"]
  to   = kubectl_manifest.posture_platform_read_binding["messaging"]
}

moved {
  from = kubectl_manifest.posture_platform_read_binding["openbao"]
  to   = kubectl_manifest.posture_platform_read_binding["argocd"]
}

moved {
  from = kubectl_manifest.posture_platform_read_binding["cnpg"]
  to   = kubectl_manifest.posture_platform_read_binding["ledger"]
}
