# ---------------------------------------------------------------------------
# Approval-receipt signing — dedicated asymmetric KMS key + EKS Pod Identity (ADR-0401 D2).
#
# Mirrors audit-anchor-kms.tf. A separate key from the audit anchors, so the two compromise
# domains stay apart. The workload gets only Sign/Verify (ECDSA_SHA_256 only) and the read-only
# GetPublicKey/DescribeKey for THIS key; the private key never leaves KMS. Rotation adds the new
# ARN and keeps this one until every receipt it signed is past its retention (10 years, ADR-0118):
# never replace the explicit list with a wildcard or tag selector.
#
# Applying this is an OWNER step. Until it is applied and the window env is set, delegation runs
# with DELEGATION_RECEIPT_SIGNER=none and receipts stay PENDING (signer_unconfigured, alerted).
# ---------------------------------------------------------------------------

resource "aws_kms_key" "delegation_receipt" {
  description              = "OpenBank approval-receipt signing (ADR-0401)"
  customer_master_key_spec = "ECC_NIST_P256"
  key_usage                = "SIGN_VERIFY"
  deletion_window_in_days  = 30
  enable_key_rotation      = false # asymmetric KMS keys do not support automatic rotation

  tags = { Project = "openbank", ManagedBy = "opentofu", Adr = "0401" }
}

resource "aws_kms_alias" "delegation_receipt" {
  name          = "alias/openbank-delegation-receipt"
  target_key_id = aws_kms_key.delegation_receipt.key_id
}

data "aws_iam_policy_document" "delegation_receipt_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "delegation_receipt" {
  name               = "${local.cluster_name}-delegation-receipt"
  assume_role_policy = data.aws_iam_policy_document.delegation_receipt_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Adr = "0401" }
}

data "aws_iam_policy_document" "delegation_receipt" {
  statement {
    sid       = "SignApprovalReceipts"
    actions   = ["kms:Sign", "kms:Verify"]
    resources = [aws_kms_key.delegation_receipt.arn]
    condition {
      test     = "StringEquals"
      variable = "kms:SigningAlgorithm"
      values   = ["ECDSA_SHA_256"]
    }
  }
  # GetPublicKey/DescribeKey carry no kms:SigningAlgorithm context: a separate statement, or IAM
  # would deny the key-set publication and the boot-time key-spec check.
  statement {
    sid       = "ReadApprovalReceiptKey"
    actions   = ["kms:GetPublicKey", "kms:DescribeKey"]
    resources = [aws_kms_key.delegation_receipt.arn]
  }
}

resource "aws_iam_role_policy" "delegation_receipt" {
  name   = "delegation-receipt-sign-verify"
  role   = aws_iam_role.delegation_receipt.id
  policy = data.aws_iam_policy_document.delegation_receipt.json
}

# The service account is ArgoCD-owned in gitops/components/delegation/delegation-service.yaml.
resource "aws_eks_pod_identity_association" "delegation_receipt" {
  cluster_name    = local.cluster_name
  namespace       = "delegation"
  service_account = "delegation-service"
  role_arn        = aws_iam_role.delegation_receipt.arn
}

output "delegation_receipt_kms_key_arn" {
  value = aws_kms_key.delegation_receipt.arn
}
