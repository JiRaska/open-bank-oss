locals {
  posture_audit_name = "posture-audit-reader"
}

resource "kubectl_manifest" "posture_audit_evidence" {
  ignore_fields = ["data"]
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ConfigMap"
    metadata   = { name = "openbao-audit-evidence", namespace = local.prowler_namespace }
  })
  depends_on = [kubectl_manifest.prowler_namespace]
}

resource "kubectl_manifest" "posture_audit_account" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ServiceAccount"
    metadata   = { name = local.posture_audit_name, namespace = "vault" }
  })
}

resource "kubectl_manifest" "posture_audit_writer" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "Role"
    metadata   = { name = local.posture_audit_name, namespace = local.prowler_namespace }
    rules = [{
      apiGroups     = [""]
      resources     = ["configmaps"]
      resourceNames = ["openbao-audit-evidence"]
      verbs         = ["patch"]
    }]
  })
  depends_on = [kubectl_manifest.posture_audit_evidence]
}

resource "kubectl_manifest" "posture_audit_binding" {
  yaml_body = yamlencode({
    apiVersion = "rbac.authorization.k8s.io/v1"
    kind       = "RoleBinding"
    metadata   = { name = local.posture_audit_name, namespace = local.prowler_namespace }
    roleRef    = { apiGroup = "rbac.authorization.k8s.io", kind = "Role", name = local.posture_audit_name }
    subjects   = [{ kind = "ServiceAccount", name = local.posture_audit_name, namespace = "vault" }]
  })
  depends_on = [kubectl_manifest.posture_audit_account, kubectl_manifest.posture_audit_writer]
}

resource "kubectl_manifest" "posture_audit_script" {
  yaml_body = yamlencode({
    apiVersion = "v1"
    kind       = "ConfigMap"
    metadata   = { name = local.posture_audit_name, namespace = "vault" }
    data       = { "check.py" = file("${path.module}/posture_openbao_audit.py") }
  })
}

resource "kubectl_manifest" "posture_audit_cron" {
  yaml_body = yamlencode({
    apiVersion = "batch/v1"
    kind       = "CronJob"
    metadata   = { name = local.posture_audit_name, namespace = "vault" }
    spec = {
      schedule                   = "53 4 * * *"
      timeZone                   = "Etc/UTC"
      concurrencyPolicy          = "Forbid"
      startingDeadlineSeconds    = 900
      successfulJobsHistoryLimit = 1
      failedJobsHistoryLimit     = 2
      jobTemplate = {
        spec = {
          backoffLimit          = 1
          activeDeadlineSeconds = 600
          template = {
            metadata = { labels = { "app.kubernetes.io/name" = local.posture_audit_name } }
            spec = {
              serviceAccountName = local.posture_audit_name
              restartPolicy      = "Never"
              securityContext    = { runAsNonRoot = true, runAsUser = 1000, runAsGroup = 1000, seccompProfile = { type = "RuntimeDefault" } }
              volumes = [
                { name = "script", configMap = { name = local.posture_audit_name } },
                { name = "ca", secret = { secretName = "openbao-tls", items = [{ key = "ca.crt", path = "ca.crt" }] } },
              ]
              containers = [{
                name            = "audit-reader"
                image           = local.prowler_image
                command         = ["/home/prowler/.venv/bin/python", "/app/check.py"]
                resources       = { requests = { cpu = "50m", memory = "64Mi" }, limits = { cpu = "250m", memory = "128Mi" } }
                securityContext = { allowPrivilegeEscalation = false, readOnlyRootFilesystem = true, capabilities = { drop = ["ALL"] } }
                volumeMounts    = [{ name = "script", mountPath = "/app", readOnly = true }, { name = "ca", mountPath = "/openbao-ca", readOnly = true }]
              }]
            }
          }
        }
      }
    }
  })
  depends_on = [kubectl_manifest.posture_audit_binding, kubectl_manifest.posture_audit_script]
}
