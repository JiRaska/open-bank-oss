"""Evaluate named sandbox resources. Publish statuses only, without configuration values."""
import json
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import URLError

TARGETS = json.loads(Path(__file__).with_name("posture-platform-targets.json").read_text())
MAX_BACKUP_AGE = timedelta(hours=30)


def keycloak_tls(document, _now):
    containers = document["spec"]["template"]["spec"]["containers"]
    container = next(item for item in containers if item["name"] == "keycloak")
    env = {item["name"]: item.get("value") for item in container["env"]}
    return all(env.get(key) for key in ("KC_HTTPS_CERTIFICATE_FILE", "KC_HTTPS_CERTIFICATE_KEY_FILE"))


def kafka_mtls(document, _now):
    listeners = document["spec"]["kafka"]["listeners"]
    return bool(listeners) and all(
        listener.get("tls") is True and (listener.get("authentication") or {}).get("type") == "tls"
        for listener in listeners
    )


def kafka_acl(document, _now):
    spec = document["spec"]["kafka"]
    default = (spec.get("config") or {}).get("allow.everyone.if.no.acl.found")
    return (spec.get("authorization") or {}).get("type") == "simple" and (
        default is False or default == "false"
    )


def openbao_tls(document, _now):
    values = document["spec"]["source"]["helm"]["valuesObject"]
    return values["global"].get("tlsDisable") is False


def cnpg_backup(document, now):
    value = document.get("status", {}).get("lastSuccessfulBackup")
    if value is None:
        return None
    finished = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if finished.tzinfo is None or finished > now:
        return None
    return now - finished <= MAX_BACKUP_AGE


def fresh_timestamp(value, now, max_age):
    recorded = datetime.fromisoformat(value.replace("Z", "+00:00"))
    return recorded.tzinfo is not None and timedelta(0) <= now - recorded <= max_age


def keycloak_roles(document, now):
    report = json.loads(document["data"]["keycloak-realm-drift.json"])
    if not fresh_timestamp(report["scannedAt"], now, timedelta(hours=48)):
        return None
    assignments = report["userRoleParity"]
    drift = False
    incomplete = False
    for realm in ("openbank", "openbank-customers"):
        roles = report["realms"][realm]
        grants = assignments["realms"][realm]
        if roles["status"] != "checked" or grants["status"] != "checked":
            return None
        drift |= roles["inSync"] is False or any(grants[field] for field in (
            "overGranted", "underGranted", "privilegedServiceAccountDrift", "undeclaredServiceAccountGrants",
        ))
        if type(roles["inSync"]) is not bool:
            return None
        incomplete |= bool(grants["uncheckedPrincipals"])
    return False if drift else None if incomplete else True


def kafka_ui_acl(document, _now):
    status = document.get("status", {})
    generation = document["metadata"]["generation"]
    if status.get("observedGeneration") != generation or not any(
        item.get("type") == "Ready" and item.get("status") == "True"
        for item in status.get("conditions", [])
    ):
        return None
    rules = document["spec"]["authorization"]["acls"]
    if not rules:
        return None
    for rule in rules:
        resource = rule["resource"]
        for operation in rule["operations"]:
            if operation in ("Describe", "DescribeConfigs"):
                continue
            if operation == "Read" and resource.get("patternType") == "prefix" and (
                (resource["type"] == "topic" and resource.get("name") == "openbank.")
                or (resource["type"] == "group" and resource.get("name") == "kafka-ui-")
            ):
                continue
            return False
    return True


def kafka_fleet_acl(document, _now):
    """Check all discovered Strimzi users for this cluster. No principal or ACL is published."""
    if document.get("kind") != "KafkaUserList" or document.get("metadata", {}).get("continue"):
        return None
    users = document["items"]
    if not isinstance(users, list) or not users:
        return None
    passed = failed = unknown = 0
    for user in users:
        metadata = user["metadata"]
        if metadata.get("labels", {}).get("strimzi.io/cluster") != "openbank-cluster":
            continue
        spec = user["spec"]
        policy = spec.get("authorization") or {}
        rules = policy.get("acls") or []
        if policy.get("type") != "simple" or not rules:
            failed += 1
            continue
        if any(isinstance(rule.get("resource"), dict)
               and rule["resource"].get("name") == "*"
               and any(operation in {"All", "Write", "Create", "Delete", "Alter", "AlterConfigs"}
                       for operation in rule["operations"])
               for rule in rules):
            failed += 1
            continue
        status = user.get("status", {})
        generation = metadata.get("generation")
        if type(generation) is not int or status.get("observedGeneration") != generation or not any(
            item.get("type") == "Ready" and item.get("status") == "True" for item in status.get("conditions", [])
        ):
            unknown += 1
        else:
            passed += 1
    if not passed and not failed and not unknown:
        return None
    return {"passed": passed, "failed": failed, "unknown": unknown}


def cnpg_restore(document, now):
    receipt = json.loads(document["data"]["receipt.json"])
    if not fresh_timestamp(receipt["recorded_at"], now, timedelta(days=100)):
        return None
    expected = {"restored_database_ready", "ledger_ready", "trial_balance_verified", "namespace_deleted"}
    elapsed, target = receipt["restore_check_seconds"], receipt["rto_target_seconds"]
    return (
        receipt["schema_version"] == 1
        and receipt["workflow_path"] == ".github/workflows/dr-restore-verify.yml"
        and receipt["result"] == "verified-ledger-restore"
        and receipt["restore_verified"] is True
        and receipt["namespace_deleted"] is True
        and receipt["rto_target_met"] is True
        and type(elapsed) is int and type(target) is int and 0 <= elapsed <= target
        and expected <= set(receipt["checks"])
    )


def openbao_audit(document, now):
    evidence = json.loads(document["data"]["audit.json"])
    if not fresh_timestamp(evidence["observedAt"], now, timedelta(hours=48)):
        return None
    return {"pass": True, "fail": False}.get(evidence["status"])


CHECKS = {
    "keycloak": [("keycloak.https_config", "configuration", keycloak_tls)],
    "kafka": [("kafka.mtls_listeners", "configuration", kafka_mtls),
              ("kafka.acl_default_deny", "configuration", kafka_acl)],
    "openbao": [("openbao.chart_tls", "configuration", openbao_tls)],
    "cnpg": [("cnpg.ledger_backup_freshness", "operator-status", cnpg_backup)],
    "keycloak_roles": [("keycloak.live_role_drift", "reconciliation", keycloak_roles)],
    "kafka_acl": [("kafka.ui_acl_policy", "reconciliation", kafka_ui_acl)],
    "openbao_audit": [("openbao.audit_device_inventory", "runtime-audit", openbao_audit)],
    "kafka_fleet": [("kafka.fleet_acl_policy", "reconciliation", kafka_fleet_acl)],
    "cnpg_restore": [("cnpg.ledger_restore_drill", "restore-drill", cnpg_restore)],
}


def observe(read, now=None):
    now = now or datetime.now(timezone.utc)
    rows = []
    for target in TARGETS:
        path = f'{target["prefix"]}/namespaces/{target["namespace"]}/{target["resource"]}'
        if target["name"] is not None:
            path += "/" + target["name"]
        try:
            document = read(path)
        except (URLError, OSError, ValueError):
            document = None
        for check, evidence, evaluate in CHECKS[target["id"]]:
            try:
                result = evaluate(document, now) if document is not None else None
            except (KeyError, TypeError, ValueError, StopIteration, AttributeError):
                result = None
            row = {"check": check, "evidence": evidence}
            if isinstance(result, dict):
                status = "fail" if result["failed"] else "unknown" if result["unknown"] else "pass"
                row["counts"] = result
            else:
                status = "pass" if result is True else "fail" if result is False else "unknown"
            rows.append(row | {"status": status})
    return {"observedAt": now.isoformat(), "checks": rows}
