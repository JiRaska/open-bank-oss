variable "region" {
  type    = string
  default = "eu-north-1"
}

variable "cluster_name" {
  type    = string
  default = "openbank-sandbox"
}

variable "kubernetes_version" {
  type = string
  # Held at the LIVE control-plane version. This value is applied as-is by any
  # substrate `tofu apply`, so declaring the target early would upgrade the
  # control plane and all six managed add-ons as a side effect of an unrelated
  # apply, out of the order the upgrade needs. The flip to 1.37 is step 4.0 of
  # docs/runbooks/0029-eks-minor-version-upgrade.md, made inside the window.
  default = "1.36"
}

# A scoped maintenance plan can preserve the live log settings while a separate
# reviewed control-plane logging change remains pending. The default retains
# the desired security posture and the tripwire requires audit logs.
variable "eks_cluster_log_types" {
  type    = list(string)
  default = ["api", "audit", "authenticator", "controllerManager", "scheduler"]

  validation {
    condition     = alltrue([for t in ["api", "audit", "authenticator"] : contains(var.eks_cluster_log_types, t)])
    error_message = "EKS API, audit and authenticator logs must remain enabled."
  }
}

# Update alongside the Kubernetes version after checking regional availability.
# This release includes the AL2023 kernel fix for CVE-2026-98432.
variable "node_ami_release_version" {
  type    = string
  default = "1.36.7-20261216"
}

# Explicit pins make add-on upgrades reviewable and avoid implicit changes when
# AWS changes its default. Recheck compatibility for each Kubernetes upgrade.
variable "eks_addon_versions" {
  type = map(string)
  default = {
    "aws-ebs-csi-driver"        = "v1.69.1-eksbuild.1"
    "coredns"                   = "v1.14.7-eksbuild.48"
    "eks-node-monitoring-agent" = "v1.7.8-eksbuild.1"
    "eks-pod-identity-agent"    = "v1.5.0-eksbuild.3"
    "kube-proxy"                = "v1.36.0-eksbuild.75"
    "vpc-cni"                   = "v1.23.4-eksbuild.3"
  }
}

variable "domain" {
  description = "Public apex domain for the sandbox (Route53 hosted zone + ACME). Delegate NS at the registrar after apply."
  type        = string
  default     = "open-bank.tech"
}

variable "admin_access_principal_arns" {
  description = "Extra IAM roles granted cluster-admin. The OpenTofu-running SSO role already gets admin via bootstrap_cluster_creator_admin_permissions, so this defaults empty."
  type        = list(string)
  default     = []
}

variable "eks_private_endpoint_only" {
  description = "Disable the public EKS API after the private runner and operator paths have been verified."
  type        = bool
  default     = false
}
