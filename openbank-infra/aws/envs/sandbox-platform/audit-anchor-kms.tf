# ---------------------------------------------------------------------------
# Audit-anchor signing — dedicated asymmetric KMS key + EKS Pod Identity.
#
# ADR-0031 D5 requires an anchor that survives a rewrite of the audit database.
# This key is deliberately NOT the release/cosign key: compromise of the audit workload
# must not grant the ability to sign deployable artefacts. The workload gets only Sign,
# Verify and GetPublicKey for this ECC key; the private key never leaves KMS. A key rotation must
# add the replacement ARN and retain this ARN in the policy until every anchor signed by it has
# passed its retention period. Do not replace this explicit list with a wildcard or tag selector.
# ---------------------------------------------------------------------------

resource "aws_kms_key" "audit_anchor" {
  description              = "OpenBank audit hash-chain anchor signing (ADR-0031 D5)"
  customer_master_key_spec = "ECC_NIST_P256"
  key_usage                = "SIGN_VERIFY"
  deletion_window_in_days  = 30
  enable_key_rotation      = false # asymmetric KMS keys do not support automatic rotation

  tags = { Project = "openbank", ManagedBy = "opentofu", Adr = "0031" }
}

resource "aws_kms_alias" "audit_anchor" {
  name          = "alias/openbank-audit-anchor"
  target_key_id = aws_kms_key.audit_anchor.key_id
}

# ADR-0403 D5: dual-signed anchors = ECDSA_SHA_256 + ML-DSA-87 over the same digest. Dual anchors are
# signed under a FRESH ECC key that has never signed a classical-only anchor (it is the cutover key
# marker, AUDIT_ANCHOR_DUAL_REQUIRED_KEY_IDS), plus a dedicated ML-DSA-87 key. Both are created here
# so the operator can flip AUDIT_ANCHOR_FORMAT=dual. The original key above stays in the policy:
# every anchor it signed must remain verifiable for the full audit retention.
resource "aws_kms_key" "audit_anchor_v2_ecc" {
  description              = "OpenBank audit anchor dual-signature ECC half (ADR-0031 D5, ADR-0403)"
  customer_master_key_spec = "ECC_NIST_P256"
  key_usage                = "SIGN_VERIFY"
  deletion_window_in_days  = 30
  enable_key_rotation      = false # asymmetric KMS keys do not support automatic rotation

  tags = { Project = "openbank", ManagedBy = "opentofu", Adr = "0403" }
}

resource "aws_kms_alias" "audit_anchor_v2_ecc" {
  name          = "alias/openbank-audit-anchor-v2-ecc"
  target_key_id = aws_kms_key.audit_anchor_v2_ecc.key_id
}

resource "aws_kms_key" "audit_anchor_ml_dsa" {
  description              = "OpenBank audit anchor ML-DSA-87 signing (ADR-0403)"
  customer_master_key_spec = "ML_DSA_87"
  key_usage                = "SIGN_VERIFY"
  deletion_window_in_days  = 30
  enable_key_rotation      = false # asymmetric KMS keys do not support automatic rotation

  tags = { Project = "openbank", ManagedBy = "opentofu", Adr = "0403" }
}

resource "aws_kms_alias" "audit_anchor_ml_dsa" {
  name          = "alias/openbank-audit-anchor-ml-dsa"
  target_key_id = aws_kms_key.audit_anchor_ml_dsa.key_id
}

data "aws_iam_policy_document" "audit_anchor_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "audit_anchor" {
  name               = "${local.cluster_name}-audit-anchor"
  assume_role_policy = data.aws_iam_policy_document.audit_anchor_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Adr = "0031" }
}

data "aws_iam_policy_document" "audit_anchor" {
  statement {
    sid = "SignAndVerifyAuditAnchors"
    actions = [
      "kms:Sign",
      "kms:Verify",
    ]
    resources = [aws_kms_key.audit_anchor.arn, aws_kms_key.audit_anchor_v2_ecc.arn]
    condition {
      test     = "StringEquals"
      variable = "kms:SigningAlgorithm"
      values   = ["ECDSA_SHA_256"]
    }
  }
  # The ML-DSA half: RAW messages only (the anchor input is a 64-byte digest), so kms:MessageType
  # refuses EXTERNAL_MU even if a client were changed to send it. Sign only: the service verifies
  # locally against the public key, so kms:Verify is not granted on this key.
  statement {
    sid       = "SignAuditAnchorsMlDsa"
    actions   = ["kms:Sign"]
    resources = [aws_kms_key.audit_anchor_ml_dsa.arn]
    condition {
      test     = "StringEquals"
      variable = "kms:SigningAlgorithm"
      values   = ["ML_DSA_SHAKE_256"]
    }
    condition {
      test     = "StringEquals"
      variable = "kms:MessageType"
      values   = ["RAW"]
    }
  }
  # GetPublicKey/DescribeKey carry no kms:SigningAlgorithm request context. Keep them separate from
  # the constrained Sign/Verify statements or IAM would deny the public verification endpoint and
  # the boot-time key checks (key spec, usage, enabled, distinct ARN).
  statement {
    sid     = "ReadAuditAnchorPublicKey"
    actions = ["kms:GetPublicKey", "kms:DescribeKey"]
    resources = [
      aws_kms_key.audit_anchor.arn,
      aws_kms_key.audit_anchor_v2_ecc.arn,
      aws_kms_key.audit_anchor_ml_dsa.arn,
    ]
  }
}

resource "aws_iam_role_policy" "audit_anchor" {
  name   = "audit-anchor-sign-verify"
  role   = aws_iam_role.audit_anchor.id
  policy = data.aws_iam_policy_document.audit_anchor.json
}

# The service account is ArgoCD-owned in gitops/components/audit/audit-service.yaml.
# Pod Identity matches namespace/name, so this can be applied before its Deployment rolls out.
resource "aws_eks_pod_identity_association" "audit_anchor" {
  cluster_name    = local.cluster_name
  namespace       = "audit"
  service_account = "audit-service"
  role_arn        = aws_iam_role.audit_anchor.arn
}

output "audit_anchor_kms_key_arn" {
  value = aws_kms_key.audit_anchor.arn
}

output "audit_anchor_v2_ecc_kms_key_arn" {
  value = aws_kms_key.audit_anchor_v2_ecc.arn
}

output "audit_anchor_ml_dsa_kms_key_arn" {
  value = aws_kms_key.audit_anchor_ml_dsa.arn
}
