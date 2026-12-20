#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Gate: synthetic-customer-identity (ADR-0331, ADR-0252 phase 1, #4348).
#
# WHAT IT HOLDS
#   A bank-owned canary authenticates as a confidential `openbank-synthetic-*` client in the
#   customers realm whose service-account user IS the customer. That identity is safe only in
#   one shape, and every part of the shape is a line someone could change in a JSON file:
#
#   1. The client has no browser, password or implicit flow, and is confidential with a service
#      account. A canary with a password grant re-opens the surface ADR-0066 closed.
#   2. The client emits `party_id` from the user attribute, the claim customer-edge scopes
#      every call by, and `preferred_username`, the claim the edge's principal name comes from.
#      Without party_id the canary is nobody; without preferred_username its principal is a
#      UUID that no trust list names (measured live 2026-10-04: the first canary token had none).
#   3. Its service-account user holds EXACTLY `ROLE_CUSTOMER` and no client role, and carries a
#      `party_id` attribute. One extra role turns a canary into a privileged customer.
#   4. `openbank.synthetic.trusted-principals` is set only to principals that may assert the
#      taint: in customer-edge, the declared canary clients; anywhere else, customer-edge's own
#      service account, the one relay the edge forwards the taint through. Any other value lets
#      a caller drop real activity out of the regulatory aggregates by sending one header.
#      The value must be a literal in the container's `env`. One supplied through valueFrom,
#      envFrom or a property file in an in-tree ConfigMap cannot be judged here, so it fails.
#      One principal is trusted only until a date (LEDGER_DATED_PRINCIPALS), read as a UTC date: the
#      entry is valid until that day ends in UTC.
#   5. While ledger-service trusts factoring, or an exception for it exists here, the account pairs it may
#      post (ledger) and record (transaction) are the same set, each a literal value on the container of
#      that service. Missing pairs, or two different sets, let a journal be posted that can never be
#      recorded. Pairs without the trust entry refuse every factoring journal. A manifest, workload or
#      container that is not found is a finding, so a rename cannot switch this rule off.
#
# WHAT IT DOES NOT DO
#   It reads the committed realm template and standalone transfer persona. The live realm is
#   imported from Vault and provisioned by kcadm
#   (ADR-0331 D5), so this gate cannot see the running Keycloak. ADR-0331's Delivery check is
#   the live half.
#   It also cannot see a property file mounted from a ConfigMap or Secret that is not in this tree.
#   envFrom with such a source is a finding; a volume mount of one is NOT, because secret and
#   certificate mounts look the same.
#
# Exit: 0 clean; 2 findings; prints SUBJECTS=<n>.
import argparse
import contextlib
import datetime as dt
import io
import json
import pathlib
import sys
import tempfile

# The checkers run as scripts from the repo root, so this directory is not on sys.path.
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))

import gatelib  # noqa: E402  (path insert must precede the import)

REALM = "openbank-infra/gitops/components/keycloak/customers-realm-template.json"
TRANSFER_PERSONA = "openbank-infra/sandbox/synthetic-transfer/customer-persona.json"
GITOPS = "openbank-infra/gitops"
EDGE_MANIFEST_DIR = "openbank-infra/gitops/components/customer-edge"
PREFIX = "openbank-synthetic-"
SA_PREFIX = "service-account-"
ENV_NAME = "OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS"
PROPERTY_NAME = "openbank.synthetic.trusted-principals"
# The last segment finds the property in nested YAML too, inside a ConfigMap value or not.
PROPERTY_LEAF = "trusted-principals"
# The one principal a downstream service may trust: customer-edge's M2M identity, which
# forwards the taint only after its own trusted-principal decision (UpstreamClient, #12050).
RELAY_PRINCIPALS = {"service-account-openbank-edge"}
# #14058 — ledger-service's deterministic fixture seed (ADR-0252): the account-overview k6
# journey is seeded by ONE posting from this dedicated machine identity, admitted by OPA to
# exactly ledger.create (ledger_rest_ext.rego: synthetic-ledger-seed-post). Unlike the relay
# path, ledger trusts the seed DIRECTLY — the taint travels on the x-openbank-synthetic header
# and postJournal checks the caller principal against this env (#14059). This allowlist is
# deliberately one name long and lives next to the ledger manifest it guards.
LEDGER_MANIFEST = "openbank-infra/gitops/components/ledger/ledger-service.yaml"
LEDGER_SEED_PRINCIPALS = {"service-account-openbank-synthetic-ledger-seed"}
# Dated exceptions: principals ledger-service (and only ledger-service) may trust for a limited time.
# Each needs `expires` (ISO date, last valid day) and `reason`. After that day this gate fails while the
# manifest still names the principal: remove the name, bind it to synthetic accounts, or renew the date
# in a reviewed change. A ::warning:: is printed on every run in the last EXPIRY_WARN_DAYS.
LEDGER_DATED_PRINCIPALS = {
    "service-account-openbank-factoring": {
        "expires": "2027-01-31",
        "reason": "synthetic data only, on the accounts in OPENBANK_LEDGER_FACTORING_BINDINGS",
    },
}
EXPIRY_WARN_DAYS = 14
FACTORING_PRINCIPAL = "service-account-openbank-factoring"
LEDGER_BINDINGS_ENV = "OPENBANK_LEDGER_FACTORING_BINDINGS"
TRANSACTION_BINDINGS_ENV = "OPENBANK_TRANSACTION_RECORD_ONLY_FACTORING_BINDINGS"
TRANSACTION_MANIFEST = "openbank-infra/gitops/components/payments/payments-services.yaml"
WORKLOAD_KINDS = ("Rollout", "Deployment")
FLOWS_OFF = ("standardFlowEnabled", "implicitFlowEnabled", "directAccessGrantsEnabled")


def _username_mapper(client: dict) -> bool:
    """preferred_username is the claim Quarkus takes the principal name from (after upn); without
    it the principal is the service-account user's UUID and no trust list can name it."""
    for m in client.get("protocolMappers") or []:
        cfg = m.get("config") or {}
        if (
            m.get("protocolMapper") == "oidc-usermodel-property-mapper"
            and cfg.get("user.attribute") == "username"
            and cfg.get("claim.name") == "preferred_username"
            and str(cfg.get("access.token.claim")).lower() == "true"
        ):
            return True
    return False


def _party_id_mapper(client: dict) -> bool:
    for m in client.get("protocolMappers") or []:
        cfg = m.get("config") or {}
        if (
            m.get("protocolMapper") == "oidc-usermodel-attribute-mapper"
            and cfg.get("user.attribute") == "party_id"
            and cfg.get("claim.name") == "party_id"
            and str(cfg.get("access.token.claim")).lower() == "true"
        ):
            return True
    return False


def check_realm(realm: dict, source: str = REALM) -> tuple[list[str], set[str]]:
    findings: list[str] = []
    principals: set[str] = set()
    users = {u.get("serviceAccountClientId"): u for u in realm.get("users") or [] if u.get("serviceAccountClientId")}
    for c in realm.get("clients") or []:
        cid = c.get("clientId", "")
        if not cid.startswith(PREFIX):
            continue
        where = f"{source}: client {cid}"
        if c.get("publicClient") is not False:
            findings.append(f"{where}: must be confidential (publicClient: false)")
        if c.get("serviceAccountsEnabled") is not True:
            findings.append(f"{where}: must have serviceAccountsEnabled: true — its service-account user is the customer")
        for flow in FLOWS_OFF:
            if c.get(flow) is not False:
                findings.append(f"{where}: {flow} must be explicitly false — a canary authenticates by client_credentials only")
        if not _username_mapper(c):
            findings.append(f"{where}: no preferred_username mapper on the access token — the principal would be a UUID the trust list cannot name")
        if not _party_id_mapper(c):
            findings.append(f"{where}: no party_id user-attribute mapper on the access token — the edge would scope it by sub")
        user = users.get(cid)
        if user is None:
            findings.append(f"{where}: no service-account user (serviceAccountClientId: {cid}) declaring its role and party_id")
            continue
        roles = user.get("realmRoles") or []
        if roles != ["ROLE_CUSTOMER"]:
            findings.append(f"{where}: service-account user must hold exactly [ROLE_CUSTOMER], holds {roles}")
        if user.get("clientRoles"):
            findings.append(f"{where}: service-account user must hold no client roles, holds {sorted(user['clientRoles'])}")
        if not (user.get("attributes") or {}).get("party_id"):
            findings.append(f"{where}: service-account user has no party_id attribute — it must name one SYNTHETIC party")
        principals.add(SA_PREFIX + cid)
    return findings, principals


def trusted_declarations(root: pathlib.Path) -> list[tuple[str, list[str]]]:
    """Every OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS env value in the GitOps tree."""
    out: list[tuple[str, list[str]]] = []
    for path in sorted(gatelib.rglob(root / GITOPS, "*.yaml")):
        text = gatelib.read_text(path, errors="replace")
        if ENV_NAME not in text:
            continue
        rel = str(path.relative_to(root))
        try:
            docs = gatelib.loads_all(text)
        except Exception as exc:  # a manifest we cannot parse cannot be cleared either
            out.append((rel, [f"<unparseable: {exc.__class__.__name__}>"]))
            continue
        for doc in docs:
            for value in _env_values(doc):
                out.append((rel, [p.strip() for p in str(value).split(",") if p.strip()]))
    return out


def _env_values(node):
    if isinstance(node, dict):
        if node.get("name") == ENV_NAME and "value" in node:
            yield node["value"]
        for v in node.values():
            yield from _env_values(v)
    elif isinstance(node, list):
        for v in node:
            yield from _env_values(v)


def indirect_declarations(root: pathlib.Path) -> list[str]:
    """Ways to set the trust list whose value this gate cannot read. Each one is a finding."""
    findings: list[str] = []
    config_maps: set[tuple[str, str]] = set()
    env_from: list[tuple[str, str, dict]] = []
    for path in sorted(gatelib.rglob(root / GITOPS, "*.yaml")):
        text = gatelib.read_text(path, errors="replace")
        if not any(s in text for s in (ENV_NAME, PROPERTY_LEAF, "envFrom", "kind: ConfigMap")):
            continue
        rel = str(path.relative_to(root))
        try:
            docs = [d for d in gatelib.loads_all(text) if isinstance(d, dict)]
        except Exception:  # trusted_declarations() reports the file when it names the variable
            if ENV_NAME not in text:
                findings.append(f"{rel}: unparseable, so its envFrom and property files cannot be cleared")
            continue
        for doc in docs:
            namespace = str((doc.get("metadata") or {}).get("namespace", ""))
            if doc.get("kind") == "ConfigMap":
                config_maps.add((namespace, str((doc.get("metadata") or {}).get("name", ""))))
            findings.extend(f"{rel}: {reason}" for reason in _indirect(doc))
            env_from.extend((rel, namespace, source) for source in _env_from(doc))
    for rel, namespace, source in env_from:
        name = (source.get("configMapRef") or {}).get("name")
        # A ConfigMap in this tree is searched above for the key; anything else is out of sight.
        if source.get("prefix") or (namespace, str(name)) not in config_maps:
            findings.append(f"{rel}: envFrom source {json.dumps(source, sort_keys=True)} cannot be read here, so it could set "
                            f"{ENV_NAME}; use an unprefixed ConfigMap from this tree or explicit env entries")
    return findings


def _indirect(node):
    if isinstance(node, dict):
        is_env = node.get("name") == ENV_NAME
        if is_env and not isinstance(node.get("value"), str):
            yield f"{ENV_NAME} has no literal value (valueFrom or empty), so the gate cannot read whom it trusts"
        for k, v in node.items():
            if k == ENV_NAME or PROPERTY_LEAF in str(k):
                yield f"{ENV_NAME} is set through a data key, not a literal env value"
            elif not (is_env and k in ("name", "valueFrom")):
                yield from _indirect(v)
    elif isinstance(node, list):
        for v in node:
            yield from _indirect(v)
    elif isinstance(node, str) and any(
        (ENV_NAME in line or PROPERTY_LEAF in line) and not line.lstrip().startswith("#") for line in node.splitlines()
    ):  # a comment, such as one in an embedded policy, sets nothing
        yield f"{ENV_NAME} is supplied indirectly, not as a literal env value"


def _env_from(node):
    if isinstance(node, dict):
        yield from (s for s in node.get("envFrom") or [] if isinstance(s, dict))
        for v in node.values():
            yield from _env_from(v)
    elif isinstance(node, list):
        for v in node:
            yield from _env_from(v)


def dated_exceptions(used: set[str], today: dt.date, entries: dict[str, dict]) -> tuple[list[str], list[str]]:
    """(findings, warnings) about the dated exceptions the ledger manifest actually uses."""
    findings: list[str] = []
    warnings: list[str] = []
    for name in sorted(used & entries.keys()):
        entry = entries[name]
        if not str(entry.get("reason") or "").strip():
            findings.append(f"dated exception {name}: no reason")
        try:
            expires = dt.date.fromisoformat(str(entry.get("expires")))
        except ValueError:
            findings.append(f"dated exception {name}: expires must be YYYY-MM-DD, is {entry.get('expires')!r}")
            continue
        if today > expires:
            findings.append(f"{LEDGER_MANIFEST}: the exception for {name} expired {expires}; remove the name, "
                            "bind it to synthetic accounts, or renew the date in a reviewed change")
        elif (expires - today).days <= EXPIRY_WARN_DAYS:
            warnings.append(f"the exception for {name} expires {expires}; after that day this gate fails for every PR")
    return findings, warnings


def factoring_env(root: pathlib.Path, manifest: str, service: str, env_name: str) -> tuple[str | None, list[dict]]:
    """(problem, entries named env_name) for the container `service` of the workload `service`."""
    path = root / manifest
    if not path.is_file():
        return f"{manifest}: missing, so the factoring pairs cannot be checked", []
    try:
        docs = [d for d in gatelib.loads_all(gatelib.read_text(path)) if isinstance(d, dict)]
    except Exception as exc:
        return f"{manifest}: unparseable ({exc.__class__.__name__}), so the factoring pairs cannot be checked", []
    workloads = [d for d in docs if d.get("kind") in WORKLOAD_KINDS and (d.get("metadata") or {}).get("name") == service]
    if len(workloads) != 1:
        return f"{manifest}: {len(workloads)} workloads named {service}, expected one, so the factoring pairs cannot be checked", []
    pod = ((workloads[0].get("spec") or {}).get("template") or {}).get("spec") or {}
    containers = [c for c in pod.get("containers") or [] if c.get("name") == service]
    if len(containers) != 1:
        return f"{manifest}: {len(containers)} containers named {service}, expected one, so the factoring pairs cannot be checked", []
    return None, [e for e in containers[0].get("env") or [] if e.get("name") == env_name]


def factoring_bindings(root: pathlib.Path, trusted: bool, excepted: bool) -> list[str]:
    """Rule 5. `trusted`: the ledger manifest names factoring. `excepted`: a dated exception for it exists."""
    findings: list[str] = []
    sets: list[set[str]] = []
    for manifest, service, env_name in (
        (LEDGER_MANIFEST, "ledger-service", LEDGER_BINDINGS_ENV),
        (TRANSACTION_MANIFEST, "transaction-service", TRANSACTION_BINDINGS_ENV),
    ):
        problem, entries = factoring_env(root, manifest, service, env_name)
        if problem:
            findings.append(problem)
            continue
        if entries and not trusted:
            findings.append(f"{manifest}: {env_name} is set but {ENV_NAME} in {LEDGER_MANIFEST} does not name "
                            f"{FACTORING_PRINCIPAL}, so every factoring journal is refused; set both or neither")
        value = entries[0].get("value") if len(entries) == 1 else None
        pairs = {pair.strip() for pair in value.split(",") if pair.strip()} if isinstance(value, str) else set()
        if pairs:
            sets.append(pairs)
        elif entries or trusted or excepted:
            findings.append(f"{manifest}: container {service} needs exactly one literal, non-empty {env_name} while "
                            f"{FACTORING_PRINCIPAL} is trusted or has an exception here; found {len(entries)} entries, no readable pairs")
    if len(sets) == 2 and sets[0] != sets[1]:
        findings.append(f"{LEDGER_BINDINGS_ENV} in {LEDGER_MANIFEST} and {TRANSACTION_BINDINGS_ENV} in {TRANSACTION_MANIFEST} "
                        f"must name the same pairs; only in ledger: {sorted(sets[0] - sets[1])}, "
                        f"only in transaction: {sorted(sets[1] - sets[0])}")
    return findings


def check(
    root: pathlib.Path, today: dt.date | None = None, dated: dict[str, dict] | None = None,
) -> tuple[list[str], int]:
    """Everything this gate holds: the identities and their trust list (rules 1-4) and the factoring pairs (rule 5)."""
    findings, subjects = check_identities(root, today, dated)
    trusted = any(FACTORING_PRINCIPAL in principals for rel, principals in trusted_declarations(root) if rel == LEDGER_MANIFEST)
    excepted = FACTORING_PRINCIPAL in (LEDGER_DATED_PRINCIPALS if dated is None else dated)
    return findings + factoring_bindings(root, trusted, excepted), subjects


def check_identities(
    root: pathlib.Path, today: dt.date | None = None, dated: dict[str, dict] | None = None,
) -> tuple[list[str], int]:
    today = today or dt.datetime.now(dt.timezone.utc).date()
    dated = LEDGER_DATED_PRINCIPALS if dated is None else dated
    realm_path = root / REALM
    if not realm_path.is_file():
        return [f"{REALM}: missing — cannot check the synthetic identity"], 0
    findings, canaries = check_realm(json.loads(gatelib.read_text(realm_path)))
    persona_path = root / TRANSFER_PERSONA
    if persona_path.is_file():
        persona_findings, persona_canaries = check_realm(
            json.loads(gatelib.read_text(persona_path)), TRANSFER_PERSONA,
        )
        findings.extend(persona_findings)
        canaries.update(persona_canaries)
    decls = trusted_declarations(root)
    findings.extend(indirect_declarations(root))
    for rel, principals in decls:
        in_edge = rel.startswith(EDGE_MANIFEST_DIR + "/")
        in_ledger = rel == LEDGER_MANIFEST
        if in_edge:
            allowed = canaries
            role = "a declared openbank-synthetic-* client"
        elif in_ledger:
            allowed = RELAY_PRINCIPALS | LEDGER_SEED_PRINCIPALS | dated.keys()
            expiry_findings, warnings = dated_exceptions(set(principals), today, dated)
            findings.extend(expiry_findings)
            for w in warnings:
                print(f"::warning::synthetic-customer-identity: {w}")
            role = "customer-edge's relay identity, the ledger fixture-seed identity (#14058) or a dated exception"
        else:
            allowed = RELAY_PRINCIPALS
            role = "customer-edge's relay identity"
        for p in principals:
            if p not in allowed:
                findings.append(f"{rel}: {ENV_NAME} trusts {p!r}, which is not {role} — that caller could taint real activity")
    return findings, len(canaries) + len(decls)


GOOD_CLIENT = {
    "clientId": "openbank-synthetic-retail",
    "publicClient": False,
    "serviceAccountsEnabled": True,
    "standardFlowEnabled": False,
    "implicitFlowEnabled": False,
    "directAccessGrantsEnabled": False,
    "protocolMappers": [
        {
            "protocolMapper": "oidc-usermodel-property-mapper",
            "config": {"user.attribute": "username", "claim.name": "preferred_username", "access.token.claim": "true"},
        },
        {
            "protocolMapper": "oidc-usermodel-attribute-mapper",
            "config": {"user.attribute": "party_id", "claim.name": "party_id", "access.token.claim": "true"},
        }
    ],
}
GOOD_USER = {
    "username": "service-account-openbank-synthetic-retail",
    "serviceAccountClientId": "openbank-synthetic-retail",
    "realmRoles": ["ROLE_CUSTOMER"],
    "attributes": {"party_id": ["__P__"]},
}


def _tree(tmp: pathlib.Path, client: dict, user: dict | None, edge_env: str | None, other_env: str | None, ledger_env: str | None = None) -> pathlib.Path:
    realm = {"clients": [client], "users": [user] if user else []}
    (tmp / REALM).parent.mkdir(parents=True, exist_ok=True)
    (tmp / REALM).write_text(json.dumps(realm))
    for d, val in ((EDGE_MANIFEST_DIR, edge_env), (f"{GITOPS}/components/wealth", other_env), ("openbank-infra/gitops/components/ledger", ledger_env)):
        if val is None:
            continue
        (tmp / d).mkdir(parents=True, exist_ok=True)
        (tmp / d / ("ledger-service.yaml" if d.endswith("/ledger") else "deploy.yaml")).write_text(
            "spec:\n  template:\n    spec:\n      containers:\n        - env:\n"
            f"            - name: {ENV_NAME}\n              value: \"{val}\"\n"
        )
    return tmp


def factoring_self_test(today: dt.date) -> int:
    """Rule 5. Every failing case lists the texts of all its findings, so it cannot pass on another one."""
    ledger_names, transaction_names = ("ledger-service", "ledger-service"), ("transaction-service", "transaction-service")
    trust = {"name": ENV_NAME, "value": FACTORING_PRINCIPAL}
    pairs = "CREDIT:a1,DEBIT:b2"
    exception = {FACTORING_PRINCIPAL: {"expires": "2027-01-31", "reason": "r"}}
    same, literal, orphan = "must name the same pairs", "needs exactly one literal", "set both or neither"

    def workload(names: tuple[str, str], env: list[dict], config_map: dict | None = None, **container) -> str:
        pod = {"containers": [{"name": names[1], "env": env, **container}]}
        doc = {"kind": "Rollout", "metadata": {"name": names[0], "namespace": "n"}, "spec": {"template": {"spec": pod}}}
        cm = {"kind": "ConfigMap", "metadata": {"name": "cm", "namespace": "n"}, "data": config_map or {}}
        return json.dumps(doc) + "\n---\n" + json.dumps(cm)

    def ledger(*env: dict, names: tuple[str, str] = ledger_names, **kw) -> str:
        return workload(names, list(env), **kw)

    def transaction(*env: dict, names: tuple[str, str] = transaction_names, **kw) -> str:
        return workload(names, list(env), **kw)

    def lp(value: str = pairs) -> dict:
        return {"name": LEDGER_BINDINGS_ENV, "value": value}

    def tp(value: str = pairs) -> dict:
        return {"name": TRANSACTION_BINDINGS_ENV, "value": value}

    def from_config_map(name: str) -> dict:
        return {"name": name, "valueFrom": {"configMapKeyRef": {"name": "cm", "key": name}}}

    env_from = {"envFrom": [{"configMapRef": {"name": "cm"}}]}
    ok_ledger, ok_transaction = ledger(trust, lp()), transaction(tp())
    failed = 0
    for name, ledger_yaml, transaction_yaml, dated, want in (
        ("trusted and equal", ok_ledger, ok_transaction, exception, []),
        ("equal in another order", ok_ledger, transaction(tp("DEBIT:b2, CREDIT:a1")), exception, []),
        ("everything removed", ledger(), transaction(), {}, []),
        ("both manifests missing", None, None, exception, [f"{LEDGER_MANIFEST}: missing", f"{TRANSACTION_MANIFEST}: missing"]),
        ("both manifests missing, nothing trusted", None, None, {}, [f"{LEDGER_MANIFEST}: missing", f"{TRANSACTION_MANIFEST}: missing"]),
        ("transaction manifest missing", ok_ledger, None, exception, [f"{TRANSACTION_MANIFEST}: missing"]),
        ("ledger workload renamed", ledger(trust, lp(), names=("ledger", "ledger-service")), ok_transaction, exception,
         ["0 workloads named ledger-service"]),
        ("transaction workload renamed", ok_ledger, transaction(tp(), names=("tx", "transaction-service")), exception,
         ["0 workloads named transaction-service"]),
        ("transaction container renamed", ok_ledger, transaction(tp(), names=("transaction-service", "tx")), exception,
         ["0 containers named transaction-service"]),
        ("unparseable manifest", ok_ledger, "a: [", exception, ["unparseable"]),
        ("ConfigMap key on both sides",
         ledger(trust, from_config_map(LEDGER_BINDINGS_ENV), config_map={LEDGER_BINDINGS_ENV: pairs}),
         transaction(from_config_map(TRANSACTION_BINDINGS_ENV), config_map={TRANSACTION_BINDINGS_ENV: pairs}), exception, [literal, literal]),
        ("envFrom on both sides", ledger(trust, config_map={LEDGER_BINDINGS_ENV: pairs}, **env_from),
         transaction(config_map={TRANSACTION_BINDINGS_ENV: pairs}, **env_from), exception, [literal, literal]),
        ("pairs removed, trust and exception remain", ledger(trust), transaction(), exception, [literal, literal]),
        ("pairs removed, trust remains, exception removed", ledger(trust), transaction(), {}, ["which is not", literal, literal]),
        ("pairs and trust removed, exception remains", ledger(), transaction(), exception, [literal, literal]),
        ("pairs only in transaction", ledger(trust), ok_transaction, exception, [literal]),
        ("pairs only in ledger", ok_ledger, transaction(), exception, [literal]),
        ("empty value", ledger(trust, lp(" , ")), ok_transaction, exception, [literal]),
        ("set twice", ledger(trust, lp(), lp()), ok_transaction, exception, [literal]),
        ("pairs without the trust entry", ledger(lp()), ok_transaction, exception, [orphan, orphan]),
        ("pairs without trust or exception", ledger(), ok_transaction, {}, [orphan]),
        ("another account in transaction", ok_ledger, transaction(tp("CREDIT:a1,DEBIT:c3")), exception, [same]),
        ("one pair missing in ledger", ledger(trust, lp("CREDIT:a1")), ok_transaction, exception, [same]),
    ):
        with tempfile.TemporaryDirectory() as d:
            root = _tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, None, None)
            for manifest, content in ((LEDGER_MANIFEST, ledger_yaml), (TRANSACTION_MANIFEST, transaction_yaml)):
                if content is not None:
                    (root / manifest).parent.mkdir(parents=True, exist_ok=True)
                    (root / manifest).write_text(content)
            findings, _ = check(root, today, dated)
        ok = len(findings) == len(want) and all(w in f for w, f in zip(want, findings, strict=True))
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} factoring pairs: {name}: {findings or 'clean'}")
    # Through main(), as CI runs it, and with the exception this file commits: nothing else asks for pairs here.
    with tempfile.TemporaryDirectory() as d:
        root = _tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, None, None)
        for manifest, content in ((LEDGER_MANIFEST, ledger()), (TRANSACTION_MANIFEST, transaction())):
            (root / manifest).parent.mkdir(parents=True, exist_ok=True)
            (root / manifest).write_text(content)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = main(["--root", d])
    ok = code == 2 and out.getvalue().count(literal) == 2
    failed += 0 if ok else 1
    print(f"  {'ok  ' if ok else 'FAIL'} factoring pairs: the committed exception requires pairs, through main()")
    return failed


def self_test() -> int:
    edge_ok = "service-account-openbank-synthetic-retail"
    relay_ok = "service-account-openbank-edge"
    cases = [
        ("conformant tree", GOOD_CLIENT, GOOD_USER, edge_ok, relay_ok, 0),
        ("password grant enabled", {**GOOD_CLIENT, "directAccessGrantsEnabled": True}, GOOD_USER, edge_ok, relay_ok, 1),
        ("flow key omitted", {k: v for k, v in GOOD_CLIENT.items() if k != "standardFlowEnabled"}, GOOD_USER, None, None, 1),
        ("public client", {**GOOD_CLIENT, "publicClient": True}, GOOD_USER, None, None, 1),
        ("no party_id mapper", {**GOOD_CLIENT, "protocolMappers": GOOD_CLIENT["protocolMappers"][:1]}, GOOD_USER, None, None, 1),
        ("no preferred_username mapper", {**GOOD_CLIENT, "protocolMappers": GOOD_CLIENT["protocolMappers"][1:]}, GOOD_USER, None, None, 1),
        ("extra realm role", GOOD_CLIENT, {**GOOD_USER, "realmRoles": ["ROLE_CUSTOMER", "ROLE_OPERATOR"]}, None, None, 1),
        ("client role", GOOD_CLIENT, {**GOOD_USER, "clientRoles": {"realm-management": ["manage-users"]}}, None, None, 1),
        ("no party_id attribute", GOOD_CLIENT, {**GOOD_USER, "attributes": {}}, None, None, 1),
        ("no service-account user", GOOD_CLIENT, None, None, None, 1),
        ("edge trusts an unknown principal", GOOD_CLIENT, GOOD_USER, "alice", None, 1),
        ("edge trusts the relay identity", GOOD_CLIENT, GOOD_USER, relay_ok, None, 1),
        ("downstream trusts the canary directly", GOOD_CLIENT, GOOD_USER, None, edge_ok, 1),
    ]
    ledger_cases = [
        ("ledger trusts the seed identity", "service-account-openbank-synthetic-ledger-seed", 0),
        ("ledger trusts a non-seed principal", "service-account-openbank-mcp-service", 1),
        ("downstream (wealth) trusts the seed identity", "service-account-openbank-synthetic-ledger-seed", 1),
        ("ledger trusts the seed and factoring", "service-account-openbank-synthetic-ledger-seed,service-account-openbank-factoring", 0),
        ("ledger trusts a name that only starts like factoring", "service-account-openbank-factoring-x", 1),
        ("downstream (wealth) trusts factoring", "service-account-openbank-factoring", 1),
    ]
    failed = 0
    for name, client, user, edge_env, other_env, want in cases:
        with tempfile.TemporaryDirectory() as d:
            findings, _ = check_identities(_tree(pathlib.Path(d), client, user, edge_env, other_env))
        got = 1 if findings else 0
        ok = got == want
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} {name}: {'finding' if got else 'clean'} (want {'finding' if want else 'clean'})")
    # Pinned, so the cases do not change verdict when the real exception expires.
    factoring = "service-account-openbank-factoring"
    today = dt.date(2027, 1, 1)
    for name, ledger_env, want in ledger_cases:
        other_env = ledger_env if name.startswith("downstream") else None
        with tempfile.TemporaryDirectory() as d:
            findings, _ = check_identities(_tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, None, other_env, ledger_env), today)
        got = 1 if findings else 0
        ok = got == want
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} {name}: {'finding' if got else 'clean'} (want {'finding' if want else 'clean'})")
    good = {"expires": "2027-01-31", "reason": "r"}
    for name, entry, day, trusts, want, want_warning in (
        ("dated exception, valid", good, "2027-01-16", factoring, 0, False),
        ("dated exception, 14 days left warns", good, "2027-01-17", factoring, 0, True),
        ("dated exception, last valid day warns", good, "2027-01-31", factoring, 0, True),
        ("dated exception, expired", good, "2027-02-01", factoring, 1, False),
        ("dated exception, expired but the name is gone", good, "2027-02-01", relay_ok, 0, False),
        ("dated exception without an expiry", {"reason": "r"}, "2027-01-01", factoring, 1, False),
        ("dated exception with a malformed expiry", {**good, "expires": "soon"}, "2027-01-01", factoring, 1, False),
        ("dated exception without a reason", {"expires": "2027-01-31"}, "2027-01-01", factoring, 1, False),
        ("the committed exception, valid", LEDGER_DATED_PRINCIPALS[factoring], "2027-01-01", factoring, 0, False),
    ):
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as d, contextlib.redirect_stdout(out):
            root = _tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, None, None, trusts)
            findings, _ = check_identities(root, dt.date.fromisoformat(day), {factoring: entry})
        ok = len(findings) == want and ("::warning::" in out.getvalue()) == want_warning
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} {name}: {findings or 'clean'}")
    failed += factoring_self_test(today)
    # The value must be readable: every indirect way to set it is a finding.
    config_map = "kind: ConfigMap\nmetadata: {name: cm, namespace: wealth}\ndata:\n"
    pod = "\n---\nkind: Deployment\nmetadata: {name: w, namespace: wealth}\nspec:\n  containers:\n  - name: c\n"
    from_cm = pod + "    envFrom: [{configMapRef: {name: cm}}]\n"
    indirect_cases = [
        ("literal relay value", f"{pod}    env: [{{name: {ENV_NAME}, value: {relay_ok}}}]\n", 0),
        ("value from a Secret key", f"{pod}    env: [{{name: {ENV_NAME}, valueFrom: {{secretKeyRef: {{name: s, key: k}}}}}}]\n", 1),
        ("value from a ConfigMap key", f"{pod}    env: [{{name: {ENV_NAME}, valueFrom: {{configMapKeyRef: {{name: s, key: {ENV_NAME}}}}}}}]\n", 1),
        ("name without any value", f"{pod}    env: [{{name: {ENV_NAME}}}]\n", 1),
        ("envFrom an in-tree ConfigMap without the key", f"{config_map}  OTHER: x{from_cm}", 0),
        ("envFrom an in-tree ConfigMap with the key", f"{config_map}  {ENV_NAME}: {relay_ok}{from_cm}", 1),
        ("envFrom a ConfigMap outside the tree", from_cm, 1),
        ("envFrom a Secret", f"{config_map}  OTHER: x{pod}    envFrom: [{{secretRef: {{name: cm}}}}]\n", 1),
        ("envFrom with a prefix", f"{config_map}  OTHER: x{pod}    envFrom: [{{prefix: A_, configMapRef: {{name: cm}}}}]\n", 1),
        ("ConfigMap data key named as the variable", f"{config_map}  {ENV_NAME}: {relay_ok}\n", 1),
        ("ConfigMap data key named as the property", f"{config_map}  {PROPERTY_NAME}: {relay_ok}\n", 1),
        ("nested YAML inside a ConfigMap value",
         f"{config_map}  application.yaml: |\n    openbank:\n      synthetic:\n        trusted-principals: {relay_ok}\n", 1),
        ("variable name inside a ConfigMap value", f"{config_map}  app.env: |\n    {ENV_NAME}={relay_ok}\n", 1),
        ("property in a resource that is not a ConfigMap",
         f"kind: Custom\nmetadata: {{name: x, namespace: wealth}}\nspec:\n  settings:\n    {PROPERTY_NAME}: {relay_ok}\n", 1),
        ("variable name only in a comment inside a ConfigMap value", f"{config_map}  p.rego: |\n    # see {ENV_NAME}\n    x := 1\n", 0),
        ("property in a mounted file", f"{config_map}  override.properties: |\n    {PROPERTY_NAME}=alice\n", 1),
    ]
    for name, manifest, want in indirect_cases:
        with tempfile.TemporaryDirectory() as d:
            root = _tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, None, None)
            path = root / GITOPS / "components/wealth/deploy.yaml"
            path.parent.mkdir(parents=True)
            path.write_text(manifest)
            findings, _ = check_identities(root)
        got = 1 if findings else 0
        ok = got == want
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} {name}: {'finding' if got else 'clean'} (want {'finding' if want else 'clean'})")
    transfer_client = {**GOOD_CLIENT, "clientId": "openbank-synthetic-transfer"}
    transfer_user = {
        **GOOD_USER,
        "username": "service-account-openbank-synthetic-transfer",
        "serviceAccountClientId": "openbank-synthetic-transfer",
    }
    for name, user, want in (
        ("standalone transfer persona is a trusted edge principal", transfer_user, 0),
        ("standalone transfer persona rejects an extra role", {**transfer_user, "realmRoles": ["ROLE_CUSTOMER", "ROLE_ADMIN"]}, 1),
    ):
        with tempfile.TemporaryDirectory() as d:
            root = _tree(pathlib.Path(d), GOOD_CLIENT, GOOD_USER, "service-account-openbank-synthetic-transfer", relay_ok)
            persona = root / "openbank-infra/sandbox/synthetic-transfer/customer-persona.json"
            persona.parent.mkdir(parents=True)
            persona.write_text(json.dumps({"clients": [transfer_client], "users": [user]}))
            findings, _ = check_identities(root)
        got = 1 if findings else 0
        ok = got == want
        failed += 0 if ok else 1
        print(f"  {'ok  ' if ok else 'FAIL'} {name}: {'finding' if got else 'clean'} (want {'finding' if want else 'clean'})")
    print("self-test: PASS" if not failed else f"self-test: FAIL ({failed})")
    return 0 if not failed else 1


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args(argv)
    if args.self_test:
        return self_test()
    findings, n = check(pathlib.Path(args.root))
    gatelib.subjects(n, "synthetic clients + trusted-principal declarations")
    for f in findings:
        print(f"::error::synthetic-customer-identity: {f}")
    if findings:
        print(f"check-synthetic-customer-identity: {len(findings)} finding(s)")
        return 2
    print("check-synthetic-customer-identity: OK — every synthetic customer identity has the ADR-0331 shape.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
