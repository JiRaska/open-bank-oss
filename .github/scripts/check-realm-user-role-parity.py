#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Detector: do the users in the LIVE Keycloak realm hold the roles the realm template
# assigns them — and only those? (issue #2540 follow-up)
#
# WHY THIS EXISTS
#   check-realm-role-parity.py compares role EXISTENCE, template vs live, and says so itself:
#   its published report carries
#       "doesNotVerify": "role ASSIGNMENTS to users/service accounts (#2540 follow-up)"
#   That is this script. The gap matters because the two drifts fail in opposite directions and
#   only one of them is visible:
#
#     - a MISSING role is loud downstream. Nothing can mint it, so a caller is denied and someone
#       eventually notices.
#     - a MISPLACED role is silent by construction. Every role involved exists in both the
#       template and the live realm, so the existence check is green; what changed is only WHO
#       holds it. Nothing 403s. The account simply does more than the repo says it may.
#
#   The second direction is the dangerous one, and its worst case is specific: an account whose
#   credentials are deliberately published (a demo or guided-tour login) accumulating roles the
#   template never granted it. That is not a hypothetical shape — every realm here ships such an
#   account on purpose, and `--import-realm` runs on COLD START ONLY, so any grant made after the
#   realm first came up lives outside git forever with ArgoCD reporting Synced/Healthy throughout.
#
#   It also breaks separation of duties without touching a single role definition. A four-eyes
#   control needs two DIFFERENT principals; if one identity quietly accumulates both halves'
#   roles, the control still exists, still passes every gate, and can be satisfied by one person.
#
# WHY IT IS NOT A PR-TIME GATE
#   Same reason as its sibling: the live realm is unreachable from a PR runner (admin API blocked
#   at the edge, no workflow holds cluster access, the credential is out-of-band). So this is a
#   pure function over two snapshots — the templates in the repo, and user role mappings captured
#   in-cluster by the keycloak-realm-drift CronJob — which keeps the COMPARISON as ordinary,
#   reviewable, self-tested repo code.
#
# WHAT IT REPORTS — three kinds, because they are different defects:
#   over-granted    live holds a role the template does not assign that user. The silent
#                   direction above. Severity is raised for accounts flagged `published` (see
#                   PUBLISHED_CREDENTIAL_USERS): those credentials are handed out on purpose, so
#                   an extra role there is an extra role for everybody.
#   under-granted   the template assigns a role the live user does not hold. The grant never
#                   applied; anything relying on it degrades to whatever else the caller has.
#   undeclared-user a live user no template describes. It works today and a cold-started realm
#                   loses it — the same disaster-recovery landmine the sibling names.
#                   In a SELF-REGISTRATION realm (customers) this is the product working, and the
#                   report carries only a COUNT, never the usernames. A published list of
#                   "users the template does not declare" reads as a to-do list for anyone
#                   reconciling the report to zero, and deleting a customer identity is a one-way
#                   door: its id is the join key for passkeys and party links, so it can only be
#                   restored from a database backup, never recreated. The names are also personal
#                   data that do not belong in a ConfigMap. The remedy for an undeclared user is
#                   always to DECLARE it (or leave it); this report never asks for a deletion.
#
# Keycloak's own built-ins are excluded by name; they are server-managed, appear in no template,
# and a detector that always fires is a detector nobody reads.
#
# Run:
#   python3 .github/scripts/check-realm-user-role-parity.py \
#       --live openbank=/tmp/openbank-user-roles.json
#   where the file is {"user@example": ["ROLE_A", ...]} or [{"username": ..., "realmRoles": [...]}]
#
#   python3 .github/scripts/check-realm-user-role-parity.py --self-test
#
# A realm with no --live snapshot is reported as unchecked, never as clean.

import argparse
import json
import pathlib
import sys

REALM_GLOB = "openbank-infra/gitops/components/keycloak/*realm-template*.json"

# Accounts whose credentials are published on purpose. An extra role on one of these is an extra
# role for anyone who reads the docs, so it is reported at higher severity than ordinary drift.
# Matched on the username as the template spells it.
PUBLISHED_CREDENTIAL_USERS = {"demo@openbank.local"}

# Keycloak returns service-account principals from /clients/<id>/service-account-user,
# never from /users — so a snapshot that did not ask for them simply has none.
SERVICE_ACCOUNT_PREFIX = "service-account-"
CATALOG_READ_SCOPE = "catalog:read"

# Realm roles that make an M2M identity an operator. `rest.rego`'s `matrix-allows` turns every
# role_action_matrix entry into a permit for any HUMAN holding the role, and Keycloak
# service-accounts are classified HUMAN — so one of these on a service account is a fleet-wide
# grant to a machine. #10486: `service-account-openbank-services` held ROLE_OPERATOR live while
# the template grants only ROLE_API, and this script reported it as a ::warning:: that left the
# job green, so the drift detector read as parity. A privileged grant the template does not make
# is now an ::error:: (job fails -> KeycloakRealmDrift), for declared AND undeclared accounts.
PRIVILEGED_REALM_ROLES = {"ROLE_OPERATOR", "ROLE_ADMIN"}

# Every role of this built-in client administers the realm itself (manage-users, impersonation,
# realm-admin, ...), so an undeclared one on a service account is privileged too.
REALM_ADMIN_CLIENT_PREFIX = "realm-management/"


def is_privileged(role: str) -> bool:
    return role in PRIVILEGED_REALM_ROLES or role.startswith(REALM_ADMIN_CLIENT_PREFIX)


# Client roles are namespaced `<clientId>/<role>` on both sides so a client role can never
# collide with a realm role of the same name.
CLIENT_ROLE_SEP = "/"

# Marker put into a principal's live set when its capture included client-role mappings.
CLIENT_CAPTURED = "\x00client-roles-captured"


def keycloak_builtins(realm: str) -> set:
    """Roles the server assigns itself. Never in a template; excluded from both sides."""
    return {
        "offline_access",
        "uma_authorization",
        "uma_protection",
        f"default-roles-{realm.lower()}",
    }


# Realms whose users are created at runtime by a product journey rather than by the template.
# openbank-customers: self-registration is off (#16665) but onboarding provisions every retail
# customer (ADR-0069, user.id == partyId), so a live user the template does not name is still the
# product working, exactly as it was while the realm allowed self-registration.
PROVISIONED_USER_REALMS = {"openbank-customers"}


def template_assignments(root: pathlib.Path) -> tuple:
    """Read user roles, self-registration policy, Catalog readers and service-account clients.

    The registration flag matters: in a realm where anyone may sign up, a live user the template
    does not name is the PRODUCT WORKING, not drift. Reporting each retail customer would bury the
    one finding that matters under dozens that never will — the failure the sibling script calls
    out as "a detector that always fires is a detector nobody reads".
    """
    out, open_registration, catalog_readers, service_clients = {}, set(), {}, {}
    for p in sorted(root.glob(REALM_GLOB)):
        doc = json.loads(p.read_text())
        realm = doc.get("realm")
        if not realm:
            raise SystemExit(f"{p}: no `realm` key — cannot tell which realm it describes")
        if doc.get("registrationAllowed") or realm in PROVISIONED_USER_REALMS:
            open_registration.add(realm)
        catalog_readers.setdefault(realm, set()).update(
            client["clientId"]
            for client in doc.get("clients", []) or []
            if client.get("serviceAccountsEnabled")
            and CATALOG_READ_SCOPE in (client.get("defaultClientScopes") or [])
        )
        service_clients.setdefault(realm, set()).update(
            client["clientId"]
            for client in doc.get("clients", []) or []
            if client.get("serviceAccountsEnabled")
        )
        users = {}
        for u in doc.get("users", []) or []:
            name = u.get("username")
            if not name:
                raise SystemExit(f"{p}: a user entry has no `username`")
            roles = set(u.get("realmRoles") or [])
            for client, client_roles in (u.get("clientRoles", {}) or {}).items():
                roles |= {f"{client}{CLIENT_ROLE_SEP}{r}" for r in client_roles or []}
            users[name] = roles
        out.setdefault(realm, {}).update(users)
    return out, open_registration, catalog_readers, service_clients


def load_live(spec: str) -> tuple:
    """Parse a `realm=path` snapshot of user role mappings."""
    if "=" not in spec:
        raise SystemExit(f"--live expects realm=path, got {spec!r}")
    realm, _, path = spec.partition("=")
    raw = sys.stdin.read() if path == "-" else pathlib.Path(path).read_text()
    doc = json.loads(raw)
    users = {}
    if isinstance(doc, dict):
        for name, roles in doc.items():
            if isinstance(roles, dict):
                # Structured capture (#10486): {"realmRoles": [...], "clientRoles": {client: [...]}}.
                # Only this shape carries client-role mappings; the flat list shape means the
                # capture did not look at them, and the comparison then leaves them unchecked.
                s = {r if isinstance(r, str) else r.get("name") for r in roles.get("realmRoles") or []}
                for client, crs in (roles.get("clientRoles") or {}).items():
                    s |= {f"{client}{CLIENT_ROLE_SEP}{r if isinstance(r, str) else r.get('name')}"
                          for r in crs or []}
                s.add(CLIENT_CAPTURED)
                users[name] = s
                continue
            users[name] = {r if isinstance(r, str) else r.get("name") for r in roles or []}
    elif isinstance(doc, list):
        for entry in doc:
            if not isinstance(entry, dict) or not entry.get("username"):
                raise SystemExit(f"{path}: unrecognised user entry {entry!r}")
            roles = entry.get("realmRoles") or entry.get("roles") or []
            users[entry["username"]] = {r if isinstance(r, str) else r.get("name") for r in roles}
    else:
        raise SystemExit(f"{path}: expected an object or a list, got {type(doc).__name__}")
    if not users:
        # An empty snapshot is a capture failure (bad credential, wrong realm), not a realm with
        # no users — every realm here ships at least an admin. Refusing to treat it as data is
        # what stops this printing "everything is missing" on an auth error.
        raise SystemExit(f"{path}: no users parsed — treating as a failed capture, not an empty realm")
    users = {k: {r for r in v if r} for k, v in users.items()}
    return realm, users


REMEDIATION = (
    "Fix drift by changing the realm TEMPLATE or by adding/removing ROLE MAPPINGS. Never delete "
    "a user to make this report clean: a Keycloak user id is a join key (passkeys, party links) "
    "and a deleted user can only be restored from a database backup."
)


def compare(realm: str, declared: dict, live: dict, open_registration: bool = False,
            service_clients: frozenset = frozenset()) -> tuple:
    """Return (findings, report-fragment) for one realm. Pure — the whole point of the split."""
    builtins = keycloak_builtins(realm)
    findings, over, under, undeclared, unchecked = [], {}, {}, [], []
    # Does this snapshot cover service accounts at all? Derived from the snapshot itself rather
    # than assumed, so an older capture degrades to "unchecked" instead of to a false finding.
    saw_service_accounts = any(u.startswith(SERVICE_ACCOUNT_PREFIX) for u in live)

    privileged, undeclared_grants = [], {}
    for user in sorted(set(declared) | set(live)):
        want = (declared.get(user) or set()) - builtins
        have = live.get(user)
        # In a realm with provisioned customers the username is chosen by a person (an email), so
        # the prefix alone does not prove a machine identity and must not get a customer named in
        # the output. The client-role marker does: only the service-account capture sets it.
        is_sa = user.startswith(SERVICE_ACCOUNT_PREFIX) and (
            not open_registration or CLIENT_CAPTURED in (have or set()))
        if have is not None:
            if CLIENT_CAPTURED not in have:
                # Client mappings were not captured for this principal: compare realm roles only
                # rather than report every template client role as a missing grant.
                want = {r for r in want if CLIENT_ROLE_SEP not in r}
            have = have - {CLIENT_CAPTURED}
        if have is None:
            # Declared but absent live. The sibling reports missing ROLES; a missing USER is the
            # same class and equally invisible until someone tries to log in as them.
            #
            # EXCEPT for service accounts: Keycloak does not return them from /users, so their
            # absence from a snapshot means the CAPTURE did not look, not that the principal is
            # gone. Reporting it anyway would be a detector inventing a defect out of its own
            # blind spot — worse than silence, because it trains the reader to skip the output.
            if user.startswith(SERVICE_ACCOUNT_PREFIX) and not saw_service_accounts:
                unchecked.append(user)
                continue
            findings.append(
                f"::warning::[{realm}] user `{user}` is declared in the realm template but does "
                f"not exist in the live realm — its grants {sorted(want)} never applied",
            )
            under[user] = sorted(want)
            continue
        have = have - builtins
        bad = sorted(x for x in have - want if is_privileged(x)) if is_sa else []
        if bad:
            privileged.append(user)
            findings.append(
                f"::error::[{realm}] service account `{user}` holds {bad} which the realm "
                f"template {'does not grant it' if user in declared else 'does not declare it at all'}"
                f" (template: {sorted(want)}). A service account is classified HUMAN by the authz "
                f"interceptor, so role_action_matrix entries apply to it, and realm-management "
                f"roles administer the realm itself — remove the live mapping or declare it in the template",
            )
        if user not in declared:
            undeclared.append(user)
            # In a self-registration realm this is the product working. Still counted in the
            # report (so the number is visible) but not raised as a finding.
            if not open_registration and not user.startswith(SERVICE_ACCOUNT_PREFIX):
                findings.append(
                    f"::warning::[{realm}] user `{user}` exists live but no realm template "
                    f"declares it — a cold-started realm loses it, and its roles {sorted(have)} "
                    f"are outside git",
                )
            # A service account is never a self-registered customer, so it is checked in every
            # realm. Skipping it hid both customer-edge identities: their clients were declared,
            # their realm-management roles were not, and a cold start would have lost the grants.
            if is_sa and have:
                undeclared_grants[user] = sorted(have)
                client = user[len(SERVICE_ACCOUNT_PREFIX):]
                if bad:
                    pass  # already reported above as ::error::
                elif client in service_clients:
                    findings.append(
                        f"::error::[{realm}] service account `{user}` holds {sorted(have)} but the "
                        f"realm template declares only its client, not the account — a cold-started "
                        f"realm creates the client without these roles. Add the account under "
                        f"`users` in the template",
                    )
                else:
                    findings.append(
                        f"::warning::[{realm}] service account `{user}` holds {sorted(have)} and "
                        f"the realm template declares neither the account nor its client",
                    )
            continue
        extra, missing = sorted(have - want), sorted(want - have)
        if extra:
            over[user] = extra
            if bad and not set(extra) - set(bad):
                pass  # already reported above as ::error::
            elif user in PUBLISHED_CREDENTIAL_USERS:
                findings.append(
                    f"::error::[{realm}] user `{user}` has PUBLISHED credentials and holds "
                    f"{extra} which the realm template does not grant it — anyone holding those "
                    f"credentials holds those roles. Template grants: {sorted(want)}",
                )
            else:
                findings.append(
                    f"::warning::[{realm}] user `{user}` holds {extra} which the realm template "
                    f"does not grant it (template: {sorted(want)})",
                )
        if missing:
            under[user] = missing
            findings.append(
                f"::warning::[{realm}] user `{user}` is missing {missing} which the realm "
                f"template grants it — that grant never applied",
            )

    return findings, {
        "status": "checked",
        "overGranted": over,
        "underGranted": under,
        # Self-registration realm: count only (see the undeclared-user note in the header).
        "undeclaredUsers": [] if open_registration else sorted(undeclared),
        "undeclaredUserCount": len(undeclared),
        "undeclaredUsersReported": not open_registration,
        "remediation": REMEDIATION,
        "uncheckedPrincipals": sorted(unchecked),
        "privilegedServiceAccountDrift": privileged,
        "undeclaredServiceAccountGrants": undeclared_grants,
    }


def rego_service_account_clients(root: pathlib.Path) -> set:
    """Clients whose service account a non-test policy names (`service-account-<client>`)."""
    import re

    pat = re.compile(r"service-account-([a-z0-9][a-z0-9-]*[a-z0-9])")
    out = set()
    for p in root.rglob("*.rego"):
        if p.name.endswith("_test.rego") or {".git", "node_modules", "build"} & set(p.parts):
            continue
        out |= set(pat.findall(p.read_text()))
    return out


def compare_client_scopes(realm: str, referenced: set, live_scopes: dict,
                          declared_catalog_readers: set) -> tuple:
    """Check default scopes the live machine identities need to cross authorization boundaries.

    #10486: principal.id reaches the policy from `preferred_username`, which a client_credentials
    token carries only through the `profile` scope. The template is held to this statically
    (check-rego-service-account-profile-scope.py); this is the same rule against the RUNNING
    realm, which `--import-realm` stopped feeding the day it first came up. Dedicated Catalog
    readers also need the declared `catalog:read` scope to pass the resource's role gate.
    """
    checked = referenced & set(live_scopes)
    catalog_checked = checked & declared_catalog_readers
    findings, missing_profile, missing_catalog = [], [], []
    for client in sorted(checked):
        if "profile" not in live_scopes[client]:
            missing_profile.append(client)
            findings.append(
                f"::error::[{realm}] client `{client}` has no `profile` default scope in the live "
                f"realm ({sorted(live_scopes[client])}) — its tokens carry no preferred_username, "
                f"so every rego rule keyed on `service-account-{client}` never matches",
            )
        if client in catalog_checked and CATALOG_READ_SCOPE not in live_scopes[client]:
            missing_catalog.append(client)
            findings.append(
                f"::error::[{realm}] client `{client}` has no `{CATALOG_READ_SCOPE}` default scope in the live "
                "realm. Catalog derives its reader role from this scope.",
            )
    return findings, {
        "checkedClients": sorted(checked),
        "missingProfileScope": missing_profile,
        "checkedCatalogReaders": sorted(catalog_checked),
        "missingCatalogReadScope": missing_catalog,
    }


def self_test() -> int:
    """Feed the comparison inputs it MUST flag, and one it must NOT.

    A detector that has only ever seen agreeing snapshots is unfalsified, and this one's whole
    value is a red on the silent direction — so the over-grant case, the published-credential
    escalation, and the clean case are all exercised here rather than assumed.
    """
    failures = []

    def check(name, cond):
        if not cond:
            failures.append(name)

    # 1. identical sets are clean, and built-ins on the live side are not a finding
    f, r = compare(
        "openbank",
        {"admin@x": {"ROLE_ADMIN"}},
        {"admin@x": {"ROLE_ADMIN", "offline_access", "default-roles-openbank"}},
    )
    check("identical sets must be clean", f == [] and r["overGranted"] == {})

    # 2. an extra live role is an over-grant
    f, r = compare("openbank", {"ops@x": {"ROLE_VIEWER"}}, {"ops@x": {"ROLE_VIEWER", "ROLE_ADMIN"}})
    check("extra live role must be reported", r["overGranted"] == {"ops@x": ["ROLE_ADMIN"]})
    check("ordinary over-grant is a warning", any("::warning::" in x for x in f))

    # 3. the same drift on a published-credential account escalates to error
    f, r = compare(
        "openbank",
        {"demo@openbank.local": {"ROLE_VIEWER"}},
        {"demo@openbank.local": {"ROLE_VIEWER", "ROLE_ADMIN"}},
    )
    check("published-credential over-grant must be an error", any("::error::" in x for x in f))
    check("published-credential error names the role", any("ROLE_ADMIN" in x for x in f))

    # 4. a declared grant that never applied
    f, r = compare("openbank", {"a@x": {"ROLE_KYC"}}, {"a@x": set()})
    check("missing live role must be reported", r["underGranted"] == {"a@x": ["ROLE_KYC"]})

    # 5. a live user nothing declares
    f, r = compare("openbank", {}, {"ghost@x": {"ROLE_ADMIN"}})
    check("undeclared live user must be reported", r["undeclaredUsers"] == ["ghost@x"])
    check("undeclared live user is a finding in a closed realm", any("ghost@x" in x for x in f))

    # 5b. the same user in a SELF-REGISTRATION realm is the product working, not drift
    f, r = compare("openbank-customers", {}, {"someone@x": {"ROLE_CUSTOMER"}}, open_registration=True)
    check("self-registered user must not be a finding", f == [])
    check("…but is still counted", r["undeclaredUserCount"] == 1)
    check("…and its username is never published", r["undeclaredUsers"] == []
          and "someone@x" not in json.dumps(r))
    check("every realm report says deletion is never the remedy",
          "Never delete" in r["remediation"])

    # 5c. a declared service account missing from a snapshot that never captured any is UNCHECKED,
    #     not a defect — a detector must not invent findings out of its own blind spot
    f, r = compare(
        "openbank",
        {"service-account-x": {"ROLE_API"}, "admin@x": {"ROLE_ADMIN"}},
        {"admin@x": {"ROLE_ADMIN"}},
    )
    check("absent service account is unchecked, not a finding",
          f == [] and r["uncheckedPrincipals"] == ["service-account-x"])

    # 7. #10486 known-positive, in the LIVE shape: the shared client's service account holds
    #    ROLE_OPERATOR the template does not grant. Must be an ::error:: (fails the job), not the
    #    ::warning:: that let the 2026-09-21 run complete green.
    f, r = compare(
        "openbank",
        {"service-account-openbank-services": {"ROLE_API"}},
        {"service-account-openbank-services": {"ROLE_API", "ROLE_OPERATOR", "default-roles-openbank"}},
    )
    check("privileged SA over-grant must be an error",
          any(x.startswith("::error::") and "ROLE_OPERATOR" in x for x in f))
    check("…and listed in privilegedServiceAccountDrift",
          r["privilegedServiceAccountDrift"] == ["service-account-openbank-services"])

    # 7b. an UNDECLARED service account holding ROLE_ADMIN is also an error
    f, r = compare("openbank", {}, {"service-account-ghost": {"ROLE_ADMIN"}})
    check("undeclared privileged SA must be an error", any(x.startswith("::error::") for x in f))

    # 7e. the live 2026-12-18 shape: client declared, its account's client role not. Must fail the
    #     job even in the customers realm, where undeclared HUMANS are deliberately not findings.
    edge = {"service-account-edge": {CLIENT_CAPTURED, "realm-management/manage-users",
                                     "default-roles-openbank-customers"}}
    f, r = compare("openbank-customers", {}, edge, open_registration=True,
                   service_clients=frozenset({"edge"}))
    check("undeclared SA grant of a declared client must be an error",
          len(f) == 1 and f[0].startswith("::error::") and "manage-users" in f[0])
    check("…and is in the report", r["undeclaredServiceAccountGrants"]
          == {"service-account-edge": ["realm-management/manage-users"]})

    # 7f. an ordinary role on a client the template does not know: visible, not a job failure
    api = {"service-account-edge": {CLIENT_CAPTURED, "ROLE_API"}}
    f, r = compare("openbank-customers", {}, api, open_registration=True)
    check("undeclared SA of an undeclared client is a warning",
          len(f) == 1 and f[0].startswith("::warning::"))
    f, r = compare("openbank-customers", {}, api, open_registration=True,
                   service_clients=frozenset({"edge"}))
    check("…but an error when the client is declared", len(f) == 1 and f[0].startswith("::error::"))

    # 7h. an extra realm-management role on a DECLARED account fails the job too
    f, r = compare("openbank-customers", {"service-account-edge": {"realm-management/manage-users"}},
                   {"service-account-edge": {CLIENT_CAPTURED, "realm-management/manage-users",
                                             "realm-management/realm-admin"}}, open_registration=True)
    check("extra realm-management role on a declared SA must be an error",
          len(f) == 1 and f[0].startswith("::error::") and "realm-admin" in f[0])

    # 7i. a CUSTOMER whose email starts with the prefix is never named anywhere
    for role in ("ROLE_CUSTOMER", "ROLE_ADMIN"):
        f, r = compare("openbank-customers", {}, {"service-account-someone@x": {role}},
                       open_registration=True)
        check(f"customer with a service-account- email must not be named ({role})",
              "someone@x" not in json.dumps([f, r]) and r["undeclaredUserCount"] == 1)

    # 7g. an undeclared SA holding only built-in roles has nothing a cold start would lose
    f, r = compare("openbank", {}, {"service-account-edge": {CLIENT_CAPTURED, "default-roles-openbank"}},
                   service_clients=frozenset({"edge"}))
    check("undeclared SA with no grants is not a finding", f == [])

    # 7c. a non-privileged SA over-grant stays a warning; a HUMAN with ROLE_OPERATOR is not "SA"
    f, r = compare("openbank", {"service-account-x": {"ROLE_API"}},
                   {"service-account-x": {"ROLE_API", "ROLE_VIEWER"}})
    check("non-privileged SA over-grant is a warning", f and all("::warning::" in x for x in f))

    # 7d. client-role mappings, when captured, are compared; when not captured, not invented
    f, r = compare("openbank", {"service-account-x": {"ROLE_API"}},
                   {"service-account-x": {"ROLE_API", CLIENT_CAPTURED, "realm-management/manage-users"}})
    check("captured extra client role is an over-grant",
          r["overGranted"] == {"service-account-x": ["realm-management/manage-users"]})
    f, r = compare("openbank", {"service-account-x": {"ROLE_API", "c/r"}},
                   {"service-account-x": {"ROLE_API"}})
    check("uncaptured client roles are not reported missing", f == [])

    # 8. live default scopes: a referenced client without `profile` is an error
    f, r = compare_client_scopes("openbank", {"openbank-edge", "openbank-services"},
                                 {"openbank-edge": ["openid", "roles"],
                                  "openbank-services": ["openid", "profile", "roles"]}, set())
    check("live client without profile must be an error",
          r["missingProfileScope"] == ["openbank-edge"] and f[0].startswith("::error::"))

    # 6. an empty capture is a failure, never a clean realm — the difference between "this realm
    #    has no users" and "the credential was wrong" is the difference between silence and alarm
    import tempfile

    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as fh:
        fh.write("{}")
        empty_snapshot = fh.name
    try:
        load_live(f"openbank={empty_snapshot}")
        check("empty snapshot must raise", False)
    except SystemExit:
        pass

    for name in failures:
        sys.stderr.write(f"::error::self-test FAILED: {name}\n")
    if failures:
        return 1
    print("self-test OK")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument(
        "--live",
        action="append",
        default=[],
        metavar="REALM=PATH",
        help="live user role-mapping snapshot; PATH may be - for stdin. Repeatable.",
    )
    ap.add_argument(
        "--live-client-scopes",
        action="append",
        default=[],
        metavar="REALM=PATH",
        help="live {clientId: [default scope names]} snapshot (#10486). Repeatable.",
    )
    ap.add_argument("--self-test", action="store_true", help="run the falsifiability harness")
    ap.add_argument(
        "--enforce",
        action="store_true",
        help="exit non-zero on any finding (default: report and exit 0, like its sibling's intro)",
    )
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    root = pathlib.Path(args.root).resolve()
    declared, open_registration, catalog_readers, service_clients = template_assignments(root)
    if not declared:
        sys.stderr.write(f"::error::no realm template found under {REALM_GLOB} — cannot run blind\n")
        return 1

    live = dict(load_live(s) for s in args.live)
    findings, report = [], {"realms": {}}

    for realm in sorted(set(declared) | set(live)):
        if realm not in live:
            findings.append(
                f"::warning::realm `{realm}` has a template in git but no live user snapshot was "
                f"supplied — UNCHECKED, not clean.",
            )
            report["realms"][realm] = {"status": "unchecked"}
            continue
        f, r = compare(realm, declared.get(realm, {}), live[realm], realm in open_registration,
                       frozenset(service_clients.get(realm, set())))
        findings += f
        report["realms"][realm] = r

    if args.live_client_scopes:
        referenced = rego_service_account_clients(root)
        for spec in args.live_client_scopes:
            realm, _, path = spec.partition("=")
            f, r = compare_client_scopes(
                realm, referenced, json.loads(pathlib.Path(path).read_text()), catalog_readers.get(realm, set()),
            )
            findings += f
            report.setdefault("clientScopes", {})[realm] = r
    else:
        report["clientScopes"] = {"status": "unchecked — no --live-client-scopes snapshot"}

    report["privilegedServiceAccountDriftCount"] = sum(
        len(r.get("privilegedServiceAccountDrift", [])) for r in report["realms"].values())

    for line in findings:
        sys.stderr.write(line + "\n")
    print(json.dumps(report, indent=2, sort_keys=True))

    hard = [f for f in findings if f.startswith("::error::")]
    if args.enforce and findings:
        return 1
    return 1 if hard else 0


if __name__ == "__main__":
    raise SystemExit(main())
