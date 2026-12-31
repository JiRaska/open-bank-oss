resource "kubectl_manifest" "posture_restore_evidence" {
  # The scheduled DR workflow owns the receipt value after publishing it.
  ignore_fields = ["data"]
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ConfigMap"
    metadata   = { name = "ledger-restore-evidence", namespace = local.prowler_namespace }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "posture_restore_evidence_writer" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = "ledger-restore-evidence", namespace = local.prowler_namespace }
    rules = [{
      apiGroups     = [""]
      resources     = ["configmaps"]
      resourceNames = ["ledger-restore-evidence"]
      verbs         = ["patch"]
    }]
  })
  depends_on = [kubectl_manifest.posture_restore_evidence]
}

resource "kubectl_manifest" "posture_restore_evidence_binding" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = "ledger-restore-evidence", namespace = local.prowler_namespace }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = "ledger-restore-evidence" }
    subjects   = [{ kind = "ServiceAccount", name = "openbank-dr", namespace = "arc-runners" }]
  })
  depends_on = [kubectl_manifest.posture_restore_evidence_writer]
}
