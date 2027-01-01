# ---------------------------------------------------------------------------
# image-expiry-watch — EKS Pod Identity for a read-only look at ECR image ages.
#
# The daily CronJob (openbank-infra/gitops/components/image-expiry-watch/) compares
# the images in use in the cluster with the live lifecycle policies and fails when
# one is due to expire and cannot be fetched again (ecr-lifecycle-policies.tf).
#
# Least privilege: metadata reads only. No GetAuthorizationToken and no layer access,
# so the role cannot pull an image, and nothing here can change a policy or an image.
# ---------------------------------------------------------------------------

data "aws_iam_policy_document" "image_expiry_watch_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "image_expiry_watch" {
  name               = "${local.cluster_name}-image-expiry-watch"
  assume_role_policy = data.aws_iam_policy_document.image_expiry_watch_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Issue = "14189" }
}

data "aws_iam_policy_document" "image_expiry_watch" {
  statement {
    sid       = "ReadImageAgesAndPolicies"
    actions   = ["ecr:DescribeImages", "ecr:GetLifecyclePolicy"]
    resources = ["arn:aws:ecr:${local.region}:${data.aws_caller_identity.current.account_id}:repository/*"]
  }
  statement {
    sid       = "ReadCacheRules"
    actions   = ["ecr:DescribePullThroughCacheRules"]
    resources = ["*"] # a registry-level action, not scopable to a repository
  }
}

resource "aws_iam_role_policy" "image_expiry_watch" {
  name   = "ecr-image-age-read"
  role   = aws_iam_role.image_expiry_watch.id
  policy = data.aws_iam_policy_document.image_expiry_watch.json
}

# The service account is declared in the gitops manifests; Pod Identity matches by name.
resource "aws_eks_pod_identity_association" "image_expiry_watch" {
  cluster_name    = local.cluster_name
  namespace       = "observability"
  service_account = "image-expiry-watch"
  role_arn        = aws_iam_role.image_expiry_watch.arn
}
