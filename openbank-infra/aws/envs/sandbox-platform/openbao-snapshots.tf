# ---------------------------------------------------------------------------
# OpenBao snapshots (runbook 0044). OpenBao keeps the Transit keys and the secrets of the platform on
# one volume; a value encrypted with a lost key cannot be recovered from a database backup.
#
#   writer: EKS Pod Identity for vault/openbao-snapshot; s3:PutObject under raft/ only. It cannot
#           read, list or delete, and the bucket policy stops it from shortening a lock.
#
# A snapshot is already encrypted by the OpenBao barrier. The bucket adds AES256 and deliberately no
# KMS key of its own: a second key would be one more thing without which no restore works.
# ---------------------------------------------------------------------------

resource "aws_s3_bucket" "openbao_snapshots" {
  # Must equal SNAPSHOT_BUCKET in gitops/components/openbao/snapshot-job.yaml.
  bucket              = "${local.cluster_name}-openbao-snapshots"
  object_lock_enabled = true
  force_destroy       = false
  tags                = { Project = "openbank", ManagedBy = "opentofu", Adr = "0172" }
}

resource "aws_s3_bucket_versioning" "openbao_snapshots" {
  bucket = aws_s3_bucket.openbao_snapshots.id
  versioning_configuration {
    status = "Enabled"
  }
}

# GOVERNANCE, not COMPLIANCE: an administrator with the bypass permission can still correct a mistake.
resource "aws_s3_bucket_object_lock_configuration" "openbao_snapshots" {
  bucket     = aws_s3_bucket.openbao_snapshots.id
  depends_on = [aws_s3_bucket_versioning.openbao_snapshots]
  rule {
    default_retention {
      mode = "GOVERNANCE"
      days = 35
    }
  }
}

resource "aws_s3_bucket_public_access_block" "openbao_snapshots" {
  bucket                  = aws_s3_bucket.openbao_snapshots.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_server_side_encryption_configuration" "openbao_snapshots" {
  bucket = aws_s3_bucket.openbao_snapshots.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# S3 rounds lifecycle times up to the next midnight UTC and removes versions asynchronously, so a snapshot
# is gone after about 38 days, sometimes later. A key that is destroyed for an erasure stays recoverable
# from the snapshots for that long.
resource "aws_s3_bucket_lifecycle_configuration" "openbao_snapshots" {
  bucket     = aws_s3_bucket.openbao_snapshots.id
  depends_on = [aws_s3_bucket_versioning.openbao_snapshots]
  rule {
    id     = "snapshot-expiry"
    status = "Enabled"
    filter {}
    expiration {
      days = 35
    }
    noncurrent_version_expiration {
      noncurrent_days = 1
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 1
    }
  }
  rule {
    id     = "delete-marker-cleanup"
    status = "Enabled"
    filter {}
    expiration {
      expired_object_delete_marker = true
    }
  }
}

data "aws_iam_policy_document" "openbao_snapshots_bucket" {
  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      aws_s3_bucket.openbao_snapshots.arn,
      "${aws_s3_bucket.openbao_snapshots.arn}/*",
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
  # In the bucket policy, so that a later change of the role's own grants cannot undo it.
  statement {
    sid    = "DenyWriterEverythingButPut"
    effect = "Deny"
    not_actions = [
      "s3:PutObject",
    ]
    resources = [
      aws_s3_bucket.openbao_snapshots.arn,
      "${aws_s3_bucket.openbao_snapshots.arn}/*",
    ]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:PrincipalArn"
      values   = [aws_iam_role.openbao_snapshot_writer.arn]
    }
  }
}

resource "aws_s3_bucket_policy" "openbao_snapshots" {
  bucket     = aws_s3_bucket.openbao_snapshots.id
  policy     = data.aws_iam_policy_document.openbao_snapshots_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.openbao_snapshots]
}

data "aws_iam_policy_document" "openbao_snapshot_writer_assume" {
  statement {
    actions = ["sts:AssumeRole", "sts:TagSession"]
    principals {
      type        = "Service"
      identifiers = ["pods.eks.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "openbao_snapshot_writer" {
  name               = "${local.cluster_name}-openbao-snapshot-writer"
  assume_role_policy = data.aws_iam_policy_document.openbao_snapshot_writer_assume.json
  tags               = { Project = "openbank", ManagedBy = "opentofu", Adr = "0172" }
}

data "aws_iam_policy_document" "openbao_snapshot_writer" {
  statement {
    sid       = "PutSnapshotsOnly"
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.openbao_snapshots.arn}/raft/*"]
  }
}

resource "aws_iam_role_policy" "openbao_snapshot_writer" {
  name   = "openbao-snapshot-put"
  role   = aws_iam_role.openbao_snapshot_writer.id
  policy = data.aws_iam_policy_document.openbao_snapshot_writer.json
}

resource "aws_eks_pod_identity_association" "openbao_snapshot_writer" {
  cluster_name    = local.cluster_name
  namespace       = "vault"
  service_account = "openbao-snapshot"
  role_arn        = aws_iam_role.openbao_snapshot_writer.arn
}
