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


CHECKS = {
    "keycloak": [("keycloak.https_config", "configuration", keycloak_tls)],
    "kafka": [("kafka.mtls_listeners", "configuration", kafka_mtls),
              ("kafka.acl_default_deny", "configuration", kafka_acl)],
    "openbao": [("openbao.chart_tls", "configuration", openbao_tls)],
    "cnpg": [("cnpg.ledger_backup_freshness", "operator-status", cnpg_backup)],
}


def observe(read, now=None):
    now = now or datetime.now(timezone.utc)
    rows = []
    for target in TARGETS:
        path = f'{target["prefix"]}/namespaces/{target["namespace"]}/{target["resource"]}/{target["name"]}'
        try:
            document = read(path)
        except (URLError, OSError, ValueError):
            document = None
        for check, evidence, evaluate in CHECKS[target["id"]]:
            try:
                result = evaluate(document, now) if document is not None else None
            except (KeyError, TypeError, ValueError, StopIteration, AttributeError):
                result = None
            status = "pass" if result is True else "fail" if result is False else "unknown"
            rows.append({"check": check, "evidence": evidence, "status": status})
    return {"observedAt": now.isoformat(), "checks": rows}
