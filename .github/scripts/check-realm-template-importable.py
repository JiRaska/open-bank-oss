#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Gate: can the committed Keycloak realm templates actually be IMPORTED? (issue #3246)
#
# WHY THIS EXISTS
#   #3246 measured that the realm JSON Keycloak imports is a stale ancestor of the committed
#   template (4 roles / 2 clients against 14 / 10). Reconciling the two is an owner-gated Vault
#   write (runbook 0009). While preparing that write, the templates were run against the real
#   Keycloak the cluster deployed at the time (quay.io/keycloak/keycloak:26.6.3) and the CUSTOMERS template
#   did not import at all:
#
#     ERROR: Failed to run import
#     ERROR: Unrecognized field "comment" (class ...ProtocolMapperRepresentation), not marked as
#       ignorable ... ["clients"]->[0]->["protocolMappers"]->[1]->["comment"]
#
#   Keycloak deserializes a realm with Jackson and fails the WHOLE import on one unknown field.
#   JSON has no comment syntax and Keycloak's schema has no comment field, so the five `"comment"`
#   keys someone added for the next reader made the file unimportable. So the template was not
#   merely a superset of the deployed artifact — it could never have rebuilt its realm, which is
#   the property #3246 is actually about.
#
#   Nothing could have caught that. `--import-realm` runs on COLD START ONLY, and it skips a realm
#   that already exists, so the template is inert on every deploy, every restart and every DR
#   restore. ArgoCD is Synced/Healthy about a Secret it does not manage; the three existing realm
#   checks (check-roles-allowed-realm, check-realm-role-parity, check-realm-import-parity) all
#   compare NAME SETS and are perfectly happy with a document Keycloak refuses to parse. The first
#   observation of the defect is the rebuild it was supposed to survive.
#
# WHAT THIS CHECKS, AND WHAT IT HONESTLY CANNOT
#   A static gate CANNOT enumerate Keycloak's representation schema — that lives in Jackson
#   annotations inside the server jar, it is version-specific, and it is not published in any form
#   this repo can read offline. So this gate does not claim "the template imports". It claims:
#   none of the defect classes below is present. They are the ones that (a) fail the entire import
#   or silently produce a broken realm, and (b) are decidable from the file alone:
#
#     R1  a `comment`/`note`/`_comment`/`_doc`/`description_` key anywhere. Prose-in-JSON is the
#         measured defect. Prose goes in components/keycloak/README.md, keyed by path.
#     R2  a client `description` over 255 chars — Keycloak's column cap; a longer one fails the
#         whole import. `openbank-edge-webauthn` was at 490.
#     R3  a confidential client (`publicClient: false`) with no `secret`. Keycloak generates a
#         random one on import, so a rebuilt realm issues credentials the service does not
#         present — an auth outage that looks nothing like a missing JSON field. Exempt:
#         an ADR-0385 MCP client (attribute `openbank.mcp.tier`) with `clientAuthenticatorType:
#         client-jwt` — it authenticates with its pinned key set and presents no secret. Any
#         other client-jwt client still needs a placeholder secret. The dedicated, disabled
#         MCP read delegation client in the customers realm uses client-x509 and no secret.
#         A bearer-only resource client with every token-minting flow off presents no secret
#         either: it only names an audience and a role container.
#     R4  a `secret` or `credentials[].value` that is NOT a `__PLACEHOLDER__` token. This repo is
#         PUBLIC; a literal secret in a realm template is a disclosure, not a style problem.
#     R5  a login-capable user missing `firstName`/`lastName`/`email` — Keycloak 26 answers
#         "Account is not fully set up" at login with no hint why. `service-account-*` users are
#         exempt: they never log in interactively, both real ones lack all three fields, and the
#         template carrying them imports cleanly against 26.6.3. That carve-out exists because
#         the first run of this gate produced it as a false positive on a correct file.
#     R6  the file is not valid JSON at all.
#     R7  a duplicate key in the same JSON object. Every JSON parser silently keeps the LAST
#         occurrence, so the other one is discarded with no error anywhere — the same failure
#         mode the repo already documents for duplicate YAML keys in application.yaml.
#         `customers-realm-template.json` declared `authenticationFlows` twice, an empty array
#         and the real four-flow list.
#     R8  an `authenticationExecutions[].authenticator` over 36 characters. Keycloak's
#         AUTHENTICATION_EXECUTION.AUTHENTICATOR column is VARCHAR(36) in the Liquibase
#         changelog, so a longer value aborts the import mid-transaction with a raw SQL error
#         ("Value too long for column ..."), not a validation message. The customers template
#         carried `webauthn-register-passwordless-action` (37) — which also proves the live
#         realm cannot contain it, since the same constraint applies to the deployed Postgres.
#     R9  a composite realm role referencing a realm role the template does not declare. A full
#         import with an explicit `roles.realm` list does NOT get Keycloak's automatic built-in
#         realm roles, so the import aborts with "Unable to find composite realm role: <name>".
#         `default-roles-openbank-customers` composed `offline_access` and `uma_authorization`,
#         neither declared.
#
#     R10 a flow reference that names no flow in the template: a client's
#         `authenticationFlowBindingOverrides` value (a flow ID), a realm binding such as
#         `browserFlow` (an alias), or an execution's `flowAlias` (a sub-flow). Measured on 26.7.3
#         (#11797): an override pointing at a missing flow IMPORTS CLEANLY — zero ERROR lines — and
#         the client silently falls back to the realm flow. For the `openbao` client that fallback
#         is the step-up flow disappearing, i.e. MFA silently gone after a rebuild. The boot test
#         cannot see it; only this rule can.
#
#     R11 a `scopeMappings` entry that does not grant every realm role the template declares, or
#         that names a client the template does not declare. Every client sets
#         `fullScopeAllowed: false`, so its token carries ONLY the roles mapped to it; a role added
#         to `roles.realm` later but not appended to each entry silently vanishes from that
#         client's tokens after a cold-start import. Nothing errors: the import is clean, the role
#         exists, the user holds it, and `@RolesAllowed` answers 403. This happened within a week
#         of the rule being written down in prose (ROLE_MARKETING, ROLE_MERGE_RECORDER).
#         An ADR-0385 MCP client (attribute `openbank.mcp.tier`) is held to the opposite, stricter
#         shape: exactly ['offline_access'], so no realm role ever reaches a third-party token.
#         The two staff-realm M2M clients for certificate-bound balance reads require exactly
#         ['ROLE_API'] so an unrelated assignment cannot appear in their tokens.
#
#     R12 a `defaultClientScopes` / `optionalClientScopes` entry that no `clientScopes[].name`
#         declares. Keycloak logs "Referenced client scope ... doesn't exist" and silently drops
#         the assignment. The reserved OIDC protocol scope `openid` is not a client scope: it must
#         stay in the request's `scope` parameter and needs no definition or assignment here.
#
#     R13 the customers realm's app must carry signed edge and RUM audiences. Both are custom
#         audiences because target resource IDs are outside the customers realm's client registry.
#
#     R14 an `included.client.audience` that names no client declared in the same realm. Keycloak
#         imports it, then leaves the audience out of every token without an error. A resource that
#         starts to require the audience then answers 401 to valid tokens. It happened to the
#         synthetic customer on 2026-12-17, when customer-edge began to require `openbank-edge`.
#
#   Measured on the pre-fix templates: 12 findings, covering R1 (×5), R2, R3 (×2), R7, R8 and R9.
#   Each was independently confirmed against the real container — the customers realm needed all
#   four import-blockers removed before `Realm 'openbank-customers' imported` appeared.
#
#   The residual risk — an unknown field this list does not name — is unbounded and is why
#   README.md keeps the real `docker run ... --import-realm` recipe. Run it before changing a
#   template. This gate narrows the window; it does not close it.
#
# FALSIFIABILITY
#   `--self-test` builds an in-memory template for each rule, in BOTH directions: a clean document
#   that must pass, and a document carrying exactly that defect which must be flagged. It also
#   asserts the real committed templates are the ones being read, and every run prints how many
#   files, clients and users it compared — a green with `templates=0` is a gate that never opened
#   the file, and this makes that visible instead of silent.
#
# Run:
#   python3 .github/scripts/check-realm-template-importable.py
#   python3 .github/scripts/check-realm-template-importable.py --self-test

import argparse
import glob
import json
import sys

REALM_GLOB = "openbank-infra/gitops/components/keycloak/*realm-template*.json"

# R1. Keys a human adds for documentation. None exists in any Keycloak representation, so each
# one fails the entire import with "Unrecognized field".
PROSE_KEYS = {"comment", "_comment", "note", "_note", "doc", "_doc", "description_"}

# R2. Keycloak's client.description column.
DESCRIPTION_MAX = 255

# R5. Keycloak 26 user-profile required attributes for a login-capable user.
REQUIRED_USER_FIELDS = ("firstName", "lastName", "email")

# R8. AUTHENTICATION_EXECUTION.AUTHENTICATOR is VARCHAR(36) in Keycloak's Liquibase changelog.
AUTHENTICATOR_MAX = 36
MCP_SCOPED_M2M_CLIENTS = {"openbank-keycloak-mcp", "openbank-mcp-read-issuer", "openbank-balance-mcp-reader"}
# Least privilege for the staff MCP service: every staff MCP tool is an OPERATOR/ADMIN action
# (McpSessionResource @RolesAllowed, McpToolRegistry query.*.readonly), so a token minted for it must
# never carry the demo or the read-only viewer persona. Nor the legal-process roles (ADR-0397): an
# AI/MCP token able to read legal cases is a tipping-off risk. All OTHER realm roles stay mapped (R11).
LEGAL_ROLES = {"ROLE_LEGAL_INTAKE", "ROLE_LEGAL_OFFICER", "ROLE_LEGAL_APPROVER", "ROLE_LEGAL_COUNSEL", "ROLE_LEGAL_SUPERVISOR"}
# Every AI/agent client is barred from the legal roles for the same reason, not only the staff MCP service.
AI_AGENT_CLIENTS = ("openbank-mcp-service", "openbank-mcp", "openbank-agent", "openbank-copilot")
# The pension legal-review roles carry the same tipping-off exposure: an AI token that can act as
# pension legal counsel or approver is out of scope for every agent client.
PENSION_LEGAL_ROLES = {"ROLE_PENSION_LEGAL_COUNSEL", "PENSION_LEGAL_APPROVER"}
SCOPE_EXCLUDED_ROLES = {cid: LEGAL_ROLES | PENSION_LEGAL_ROLES for cid in AI_AGENT_CLIENTS}
SCOPE_EXCLUDED_ROLES["openbank-mcp-service"] |= {"ROLE_DEMO", "ROLE_VIEWER"}
# Explicit allowlist for the ADR-0397 legal-process roles: the ONLY clients whose tokens may carry
# them. R11's every-role rule exists so a human's role cannot silently vanish from the client they
# log in through; for the legal roles that client is the staff admin UI, where the legal inbox and
# case screens live. Every other client (M2M service-accounts, admin-cli, ops tooling such as
# argocd, grafana, openbao) has no legal-staff use, and a legal role in its token is pure exposure.
# Every other client in the staff realm must therefore NOT map them. Add a client here only with a
# legal-staff journey that runs through it.
LEGAL_ROLE_CLIENTS = {"openbank-admin-ui"}
# Least privilege for a dedicated per-service M2M client (#16324): its scope mapping must equal
# EXACTLY the realm roles its own service-account user holds. R11's every-role rule protects a
# human's roles on a login client; a service account logs nobody in, so mapping roles it does not
# hold only widens what the client's tokens could carry if the account were ever granted more.
# A role added to the service account without the mapping (or the reverse) is flagged.
SA_SCOPED_M2M_CLIENTS = {"openbank-balance", "openbank-legal-process", "openbank-synthetic-transfer-verifier"}
# Least privilege for a login client whose backend reads a FIXED set of realm roles: its scope
# mapping must equal exactly that set. developer-memory's console authorizes on ROLE_VIEWER,
# ROLE_OPERATOR, ROLE_AUDITOR and ROLE_ADMIN only (plus its own memory:* client roles), so every
# other realm role in its token is exposure with no reader. Change the set only with the backend.
BACKEND_SCOPED_LOGIN_CLIENTS = {
    "developer-memory-console": ["ROLE_ADMIN", "ROLE_AUDITOR", "ROLE_OPERATOR", "ROLE_VIEWER"],
    # The MobSF edge sign-in: the gate admits three roles and refuses the demo badge. The token is
    # forwarded to a third-party scanner, so it carries nothing another service would accept.
    "mobsf-edge": ["ROLE_ADMIN", "ROLE_AUDITOR", "ROLE_DEMO", "ROLE_SECURITY"],
}


class DuplicateKey(ValueError):
    """R7. Raised with every duplicated key path found while parsing."""


REALM_FLOW_BINDINGS = (
    "browserFlow", "directGrantFlow", "registrationFlow", "resetCredentialsFlow",
    "clientAuthenticationFlow", "dockerAuthenticationFlow", "firstBrokerLoginFlow",
)


def _no_duplicates(pairs):
    """json object_pairs_hook that rejects a repeated key instead of keeping the last."""
    seen, dupes = {}, []
    for k, v in pairs:
        if k in seen:
            dupes.append(k)
        seen[k] = v
    if dupes:
        raise DuplicateKey(", ".join(sorted(set(dupes))))
    return seen


def _is_placeholder(v):
    return isinstance(v, str) and v.startswith("__") and v.endswith("__") and len(v) > 4


def _walk_prose_keys(node, path=""):
    """Yield (path, key) for every documentation-only key, at any depth."""
    if isinstance(node, dict):
        for k, v in node.items():
            if k in PROSE_KEYS:
                yield (path or "/", k)
            yield from _walk_prose_keys(v, f"{path}/{k}")
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from _walk_prose_keys(v, f"{path}[{i}]")


def check_realm(name, realm):
    """Return (findings, counts) for one parsed realm document."""
    findings = []
    clients = realm.get("clients", []) or []
    users = realm.get("users", []) or []

    for path, key in _walk_prose_keys(realm):
        findings.append(
            f"[{name}] prose key `{key}` at {path} — Keycloak fails the WHOLE import on an "
            f"unrecognized field (R1). Move the text to components/keycloak/README.md."
        )

    for c in clients:
        cid = c.get("clientId", "<no clientId>")
        desc = c.get("description") or ""
        if len(desc) > DESCRIPTION_MAX:
            findings.append(
                f"[{name}] client `{cid}` description is {len(desc)} chars, over Keycloak's "
                f"{DESCRIPTION_MAX} cap (R2) — a longer one fails the entire import."
            )
        if c.get("publicClient") is False:
            if ("secret" not in c and c.get("clientAuthenticatorType") == "client-jwt"
                    and "openbank.mcp.tier" in (c.get("attributes") or {})):
                pass  # R3 carve-out: a private_key_jwt client authenticates with its key, never a secret
            elif ("secret" not in c and name == "openbank-customers" and cid == "openbank-mcp-read-delegation"
                  and c.get("clientAuthenticatorType") == "client-x509" and c.get("enabled") is False):
                pass  # R3 carve-out: the dormant MCP workload must authenticate with a TLS certificate
            elif ("secret" not in c and c.get("bearerOnly") is True and c.get("serviceAccountsEnabled") is not True
                  and c.get("standardFlowEnabled") is not True and c.get("directAccessGrantsEnabled") is not True
                  and c.get("implicitFlowEnabled") is not True):
                pass  # R3 carve-out: a bearer-only resource client never obtains a token, so no secret is presented
            elif "secret" not in c:
                findings.append(
                    f"[{name}] confidential client `{cid}` declares no `secret` (R3) — Keycloak "
                    f"generates a random one on import, so a rebuilt realm issues credentials the "
                    f"service does not present. Add a `__PLACEHOLDER__` token."
                )
            elif not _is_placeholder(c.get("secret")):
                findings.append(
                    f"[{name}] client `{cid}` carries a literal `secret` (R4) — this repo is "
                    f"PUBLIC. Use a `__PLACEHOLDER__` token."
                )
        for cred in c.get("credentials", []) or []:
            if "value" in cred and not _is_placeholder(cred["value"]):
                findings.append(
                    f"[{name}] client `{cid}` has a literal credentials[].value (R4) — this repo "
                    f"is PUBLIC. Use a `__PLACEHOLDER__` token."
                )

    for u in users:
        uname = u.get("username", "<no username>")
        # A service account never logs in interactively, so the user-profile requirement does not
        # apply to it. Both `service-account-*` entries in realm-template.json lack all three
        # fields and that template imports cleanly against 26.6.3 — measured, not assumed. Without
        # this carve-out R5 would be a permanent false positive on a correct file.
        is_service_account = uname.startswith("service-account-")
        missing = [] if is_service_account else [f for f in REQUIRED_USER_FIELDS if not u.get(f)]
        if missing:
            findings.append(
                f"[{name}] user `{uname}` is missing {missing} (R5) — Keycloak 26 answers "
                f'"Account is not fully set up" at login with no hint why.'
            )
        for cred in u.get("credentials", []) or []:
            if "value" in cred and not _is_placeholder(cred["value"]):
                findings.append(
                    f"[{name}] user `{uname}` has a literal credentials[].value (R4) — this repo "
                    f"is PUBLIC. Use a `__PLACEHOLDER__` token."
                )

    # R9. A full import with an explicit roles.realm list does NOT get Keycloak's automatic
    # built-in realm roles, so a composite referencing one aborts the import with
    # "Unable to find composite realm role: <name>". Measured: `default-roles-openbank-customers`
    # composed `offline_access` and `uma_authorization`, neither declared.
    realm_roles = realm.get("roles", {}).get("realm", []) or []
    declared = {r.get("name") for r in realm_roles}
    for r in realm_roles:
        for ref in (r.get("composites") or {}).get("realm", []) or []:
            if ref not in declared:
                findings.append(
                    f"[{name}] composite role `{r.get('name')}` references realm role `{ref}`, "
                    f"which the template does not declare (R9) — an explicit-roles import does "
                    f"not get Keycloak's built-ins, so this aborts with "
                    f"'Unable to find composite realm role: {ref}'."
                )

    for flow in realm.get("authenticationFlows", []) or []:
        for ex in flow.get("authenticationExecutions", []) or []:
            a = ex.get("authenticator")
            if isinstance(a, str) and len(a) > AUTHENTICATOR_MAX:
                findings.append(
                    f"[{name}] flow `{flow.get('alias')}` execution authenticator `{a}` is "
                    f"{len(a)} chars, over the VARCHAR({AUTHENTICATOR_MAX}) column (R8) — the "
                    f"import aborts with a raw SQL 'Value too long for column' error."
                )

    flows = realm.get("authenticationFlows", []) or []
    if flows:
        flow_ids = {f.get("id") for f in flows if f.get("id")}
        flow_aliases = {f.get("alias") for f in flows}
        for c in clients:
            for binding, ref in (c.get("authenticationFlowBindingOverrides") or {}).items():
                if ref not in flow_ids:
                    findings.append(
                        f"[{name}] client `{c.get('clientId')}` overrides its `{binding}` flow with "
                        f"`{ref}`, which is no flow id in this template (R10) — Keycloak imports it "
                        f"cleanly and silently falls back to the realm flow."
                    )
        for key in REALM_FLOW_BINDINGS:
            ref = realm.get(key)
            if ref is not None and ref not in flow_aliases:
                findings.append(
                    f"[{name}] realm `{key}` is `{ref}`, which is no flow alias in this template (R10)."
                )
        for flow in flows:
            for ex in flow.get("authenticationExecutions", []) or []:
                sub = ex.get("flowAlias")
                if sub is not None and sub not in flow_aliases:
                    findings.append(
                        f"[{name}] flow `{flow.get('alias')}` calls sub-flow `{sub}`, which the "
                        f"template does not declare (R10)."
                    )

    role_names = {r.get("name") for r in ((realm.get("roles") or {}).get("realm") or [])}
    client_ids = {c.get("clientId") for c in clients}
    mcp_ids = {c.get("clientId") for c in clients if "openbank.mcp.tier" in (c.get("attributes") or {})}
    scope_mappings = realm.get("scopeMappings", []) or []
    for cid in sorted(client_ids & MCP_SCOPED_M2M_CLIENTS):
        mappings = [m.get("roles") for m in scope_mappings if m.get("client") == cid]
        if name != "openbank" or mappings != [["ROLE_API"]]:
            findings.append(
                f"[{name}] scopeMappings for `{cid}` must have one staff-realm entry with exactly ['ROLE_API'] (R11)."
            )
    for m in scope_mappings:
        cid = m.get("client")
        if cid not in client_ids:
            findings.append(
                f"[{name}] scopeMappings names client `{cid}`, which the template does not "
                f"declare (R11)."
            )
        if cid in MCP_SCOPED_M2M_CLIENTS:
            continue
        if cid in BACKEND_SCOPED_LOGIN_CLIENTS:  # any realm: a renamed realm must not skip the check
            if sorted(m.get("roles") or []) != BACKEND_SCOPED_LOGIN_CLIENTS[cid]:
                findings.append(
                    f"[{name}] scopeMappings for `{cid}` must equal the realm roles its backend reads "
                    f"{BACKEND_SCOPED_LOGIN_CLIENTS[cid]}, got {sorted(m.get('roles') or [])} (R11, least privilege)."
                )
            continue
        if cid in SA_SCOPED_M2M_CLIENTS:
            sa_roles = [
                sorted(u.get("realmRoles") or [])
                for u in realm.get("users", []) or []
                if u.get("serviceAccountClientId") == cid
            ]
            if len(sa_roles) != 1 or sorted(m.get("roles") or []) != sa_roles[0]:
                findings.append(
                    f"[{name}] scopeMappings for dedicated M2M client `{cid}` must equal its service "
                    f"account's realm roles {sa_roles}, got {sorted(m.get('roles') or [])} (R11, least privilege)."
                )
            continue
        if cid in mcp_ids:
            # ADR-0385 D1: an MCP client is mapped to offline_access ONLY — no realm role reaches
            # its token. Stricter than the all-roles rule, not a hole in it.
            if sorted(m.get("roles") or []) != ["offline_access"]:
                findings.append(
                    f"[{name}] scopeMappings for MCP client `{cid}` must be exactly ['offline_access'] "
                    f"(R11, ADR-0385 D1), got {sorted(m.get('roles') or [])}."
                )
            continue
        excluded = set(SCOPE_EXCLUDED_ROLES.get(cid, set())) if name == "openbank" else set()
        if name == "openbank" and cid not in LEGAL_ROLE_CLIENTS:
            excluded |= LEGAL_ROLES
        leaked = sorted(excluded & set(m.get("roles") or []))
        if leaked:
            findings.append(
                f"[{name}] scopeMappings for `{cid}` must not map {leaked} (R11, least privilege)."
            )
        missing = sorted(role_names - excluded - set(m.get("roles") or []))
        if missing:
            findings.append(
                f"[{name}] scopeMappings for `{cid}` omits realm role(s) {missing} (R11) — with "
                f"fullScopeAllowed=false the client's tokens silently lose them after a rebuild."
            )

    declared_scopes = {s.get("name") for s in realm.get("clientScopes", []) or []}
    for c in clients:
        for field in ("defaultClientScopes", "optionalClientScopes"):
            for scope in c.get(field, []) or []:
                if scope not in declared_scopes:
                    findings.append(
                        f"[{name}] client `{c.get('clientId')}` assigns `{scope}` in `{field}`, "
                        f"which clientScopes does not declare (R12) — Keycloak logs "
                        f"'Referenced client scope ... doesn't exist' and silently ignores it. "
                        f"The reserved OIDC protocol scope `openid` needs no client-scope "
                        f"definition or assignment."
                    )

    for c in clients:
        if name != "openbank-customers" or c.get("clientId") != "openbank-app":
            continue
        mappers = c.get("protocolMappers") or []
        for audience in ("openbank-edge", "openbank-rum"):
            matching = [m for m in mappers if m.get("name") == f"{audience}-audience"]
            if len(matching) != 1:
                findings.append(f"[{name}] app requires one {audience} audience mapper (R13).")
                continue
            mapper = matching[0]
            config = mapper.get("config") or {}
            if (mapper.get("protocolMapper") != "oidc-audience-mapper"
                    or config.get("included.custom.audience") != audience
                    or "included.client.audience" in config or config.get("access.token.claim") != "true"):
                findings.append(
                    f"[{name}] app audience {audience} must be a custom target in access tokens (R13)."
                )

    declared_clients = {c.get("clientId") for c in clients}
    for kind, owners, key in (("client", clients, "clientId"),
                              ("client scope", realm.get("clientScopes", []) or [], "name")):
        for owner in owners:
            for mapper in owner.get("protocolMappers") or []:
                target = (mapper.get("config") or {}).get("included.client.audience")
                if target and target not in declared_clients:
                    findings.append(
                        f"[{name}] {kind} `{owner.get(key)}` mapper `{mapper.get('name')}` sets "
                        f"included.client.audience to `{target}`, which is not a client in this realm "
                        f"(R14) — Keycloak drops it without an error, so tokens carry no such audience "
                        f"and the resource answers 401. Use included.custom.audience."
                    )

    return findings, (len(clients), len(users))


def run(paths):
    findings, n_clients, n_users = [], 0, 0
    for p in paths:
        try:
            realm = json.loads(open(p, encoding="utf-8").read(), object_pairs_hook=_no_duplicates)
        except DuplicateKey as e:
            findings.append(
                f"[{p}] duplicate JSON key(s) `{e}` (R7) — every parser silently keeps the LAST "
                f"occurrence, so the other is discarded with no error anywhere."
            )
            continue
        except json.JSONDecodeError as e:
            findings.append(f"[{p}] is not valid JSON (R6): {e}")
            continue
        f, (c, u) = check_realm(realm.get("realm", p), realm)
        findings += f
        n_clients += c
        n_users += u
    return findings, n_clients, n_users


# --------------------------------------------------------------------------------------------
# Self-test: every rule, in BOTH directions.
# --------------------------------------------------------------------------------------------

def _clean():
    return {
        "realm": "t",
        "clients": [
            {"clientId": "pub", "publicClient": True, "description": "ok"},
            {"clientId": "conf", "publicClient": False, "secret": "__X_SECRET__"},
        ],
        "users": [
            {
                "username": "a@b.c",
                "firstName": "A",
                "lastName": "B",
                "email": "a@b.c",
                "credentials": [{"type": "password", "value": "__PW__"}],
            }
        ],
    }


def self_test():
    import copy

    cases = []

    ok, _ = check_realm("t", _clean())
    cases.append(("clean template passes", ok == [], ok))

    d = _clean()
    d["clients"][0]["protocolMappers"] = [{"name": "m", "comment": "why"}]
    f, _ = check_realm("t", d)
    cases.append(("R1 nested prose key flagged", any("prose key" in x for x in f), f))

    d = _clean()
    d["clients"][0]["description"] = "x" * 256
    f, _ = check_realm("t", d)
    cases.append(("R2 over-long description flagged", any("over Keycloak" in x for x in f), f))
    d["clients"][0]["description"] = "x" * 255
    f, _ = check_realm("t", d)
    cases.append(("R2 exactly 255 passes", f == [], f))

    d = _clean()
    del d["clients"][1]["secret"]
    f, _ = check_realm("t", d)
    cases.append(("R3 secret-less confidential client flagged", any("declares no" in x for x in f), f))

    d = _clean()
    del d["clients"][1]["secret"]
    d["clients"][1].update(bearerOnly=True, serviceAccountsEnabled=False, standardFlowEnabled=False,
                           directAccessGrantsEnabled=False)
    f, _ = check_realm("t", d)
    cases.append(("R3 secret-less bearer-only resource client NOT flagged", not any("declares no" in x for x in f), f))

    d = _clean()
    del d["clients"][1]["secret"]
    d["clients"][1].update(bearerOnly=True, serviceAccountsEnabled=True)
    f, _ = check_realm("t", d)
    cases.append(("R3 bearer-only client that can still mint tokens is flagged", any("declares no" in x for x in f), f))

    d = _clean()
    del d["clients"][1]["secret"]
    d["clients"][1].update(bearerOnly=True, serviceAccountsEnabled=False, standardFlowEnabled=False,
                           directAccessGrantsEnabled=False, implicitFlowEnabled=True)
    f, _ = check_realm("t", d)
    cases.append(("R3 bearer-only client with implicit flow on is flagged", any("declares no" in x for x in f), f))

    d = _clean()
    del d["clients"][1]["secret"]
    d["clients"][1]["clientAuthenticatorType"] = "client-jwt"
    f, _ = check_realm("t", d)
    cases.append(("R3 secret-less client-jwt client WITHOUT the MCP marker still flagged", any("declares no" in x for x in f), f))
    d["clients"][1]["attributes"] = {"openbank.mcp.tier": "H"}
    f, _ = check_realm("t", d)
    cases.append(("R3 secret-less private_key_jwt MCP client NOT flagged (ADR-0385 Tier H)", f == [], f))

    d = _clean()
    d["clients"][1] = {"clientId": "openbank-mcp-read-delegation", "publicClient": False,
                       "enabled": False, "clientAuthenticatorType": "client-x509"}
    f, _ = check_realm("openbank-customers", d)
    cases.append(("R3 dedicated dormant MCP X.509 client passes without a secret", f == [], f))
    f, _ = check_realm("t", d)
    cases.append(("R3 X.509 carve-out limited to the customers realm", any("declares no" in x for x in f), f))
    d["clients"][1]["clientId"] = "another-workload"
    f, _ = check_realm("openbank-customers", d)
    cases.append(("R3 X.509 carve-out limited to the dedicated client", any("declares no" in x for x in f), f))
    d["clients"][1].update(clientId="openbank-mcp-read-delegation", enabled=True)
    f, _ = check_realm("openbank-customers", d)
    cases.append(("R3 X.509 carve-out requires the realm client to stay dormant", any("declares no" in x for x in f), f))

    d = _clean()
    d["clients"][1]["secret"] = "s3cr3t-literal"
    f, _ = check_realm("t", d)
    cases.append(("R4 literal client secret flagged", any("literal `secret`" in x for x in f), f))

    d = _clean()
    d["users"][0]["credentials"][0]["value"] = "hunter2"
    f, _ = check_realm("t", d)
    cases.append(("R4 literal user password flagged", any("credentials[].value" in x for x in f), f))

    d = _clean()
    del d["users"][0]["email"]
    f, _ = check_realm("t", d)
    cases.append(("R5 incomplete user flagged", any("not fully set up" in x for x in f), f))

    # ...but a service account legitimately has none of the three. Both real ones in
    # realm-template.json are shaped this way and that template imports cleanly.
    d = _clean()
    d["users"] = [{"username": "service-account-openbank-edge"}]
    f, _ = check_realm("t", d)
    cases.append(("R5 does NOT flag a service account", f == [], f))

    # A public client with no secret must NOT be flagged — that is the correct shape.
    d = _clean()
    f, _ = check_realm("t", d)
    cases.append(("public client with no secret not flagged", f == [], f))

    # R7, exercised through run() because it is a parse-time rule, not a document rule.
    import tempfile, os

    with tempfile.TemporaryDirectory() as td:
        dup = os.path.join(td, "dup.json")
        open(dup, "w").write('{"realm":"t","authenticationFlows":[],"authenticationFlows":[1]}')
        f, _, _ = run([dup])
        cases.append(("R7 duplicate key flagged", any("duplicate JSON key" in x for x in f), f))

        okf = os.path.join(td, "ok.json")
        open(okf, "w").write(json.dumps(_clean()))
        f, nc, nu = run([okf])
        cases.append(("R7 non-duplicate file passes and IS read", f == [] and nc == 2 and nu == 1, (f, nc, nu)))

        badj = os.path.join(td, "bad.json")
        open(badj, "w").write("{not json")
        f, _, _ = run([badj])
        cases.append(("R6 invalid JSON flagged", any("not valid JSON" in x for x in f), f))

    # R8. 37 chars is the measured real defect (`webauthn-register-passwordless-action`).
    d = _clean()
    d["authenticationFlows"] = [
        {"alias": "f", "authenticationExecutions": [{"authenticator": "x" * 37}]}
    ]
    f, _ = check_realm("t", d)
    cases.append(("R8 37-char authenticator flagged", any("VARCHAR(36)" in x for x in f), f))
    d["authenticationFlows"][0]["authenticationExecutions"][0]["authenticator"] = "x" * 36
    f, _ = check_realm("t", d)
    cases.append(("R8 exactly 36 passes", f == [], f))

    # R9, both directions.
    d = _clean()
    d["roles"] = {"realm": [{"name": "a", "composites": {"realm": ["missing"]}}]}
    f, _ = check_realm("t", d)
    cases.append(("R9 undeclared composite ref flagged", any("(R9)" in x for x in f), f))
    d["roles"]["realm"].append({"name": "missing"})
    f, _ = check_realm("t", d)
    cases.append(("R9 declared composite ref passes", f == [], f))

    # Scope: the glob must actually find the committed templates.
    found = sorted(glob.glob(REALM_GLOB))
    cases.append((f"glob finds the committed templates ({len(found)} found)", len(found) >= 2, found))

    # And they must be the ones the gate is about.
    names = {p.split("/")[-1] for p in found}
    cases.append(
        (
            "both realm templates in scope",
            {"realm-template.json", "customers-realm-template.json"} <= names,
            sorted(names),
        )
    )

    flowed = _clean()
    flowed["authenticationFlows"] = [
        {"id": "f1", "alias": "browser", "authenticationExecutions": [{"flowAlias": "browser forms"}]},
        {"id": "f2", "alias": "browser forms", "authenticationExecutions": []},
    ]
    flowed["browserFlow"] = "browser"
    flowed["clients"][0]["authenticationFlowBindingOverrides"] = {"browser": "f1"}
    f, _ = check_realm("t", flowed)
    cases.append(("R10 resolvable flow references pass", f == [], f))
    d = copy.deepcopy(flowed)
    d["clients"][0]["authenticationFlowBindingOverrides"] = {"browser": "missing-id"}
    f, _ = check_realm("t", d)
    cases.append(("R10 dangling client flow override flagged", any("R10" in x and "overrides" in x for x in f), f))
    d = copy.deepcopy(flowed)
    d["browserFlow"] = "nope"
    f, _ = check_realm("t", d)
    cases.append(("R10 dangling realm flow binding flagged", any("R10" in x and "browserFlow" in x for x in f), f))
    d = copy.deepcopy(flowed)
    d["authenticationFlows"][0]["authenticationExecutions"][0]["flowAlias"] = "ghost"
    f, _ = check_realm("t", d)
    cases.append(("R10 dangling sub-flow flagged", any("R10" in x and "sub-flow" in x for x in f), f))

    # R11, backend-scoped login client: exact set passes, extra or missing role flagged.
    for label, roles, bad in (("exact", ["ROLE_ADMIN", "ROLE_AUDITOR", "ROLE_OPERATOR", "ROLE_VIEWER"], False),
                              ("extra", ["ROLE_ADMIN", "ROLE_AUDITOR", "ROLE_OPERATOR", "ROLE_VIEWER", "ROLE_API"], True),
                              ("missing", ["ROLE_ADMIN", "ROLE_OPERATOR", "ROLE_VIEWER"], True)):
        d = _clean()
        d["clients"].append({"clientId": "developer-memory-console", "publicClient": True})
        d["scopeMappings"] = [{"client": "developer-memory-console", "roles": roles}]
        f, _ = check_realm("openbank", d)
        hit = any("developer-memory-console" in x and "(R11" in x for x in f)
        cases.append((f"R11 backend-scoped login client {label} set {'flagged' if bad else 'passes'}", hit == bad, f))
    d = _clean()
    d["clients"].append({"clientId": "developer-memory-console", "publicClient": True})
    d["scopeMappings"] = [{"client": "developer-memory-console", "roles": ["ROLE_ADMIN", "ROLE_API"]}]
    f, _ = check_realm("openbank-renamed", d)
    cases.append(("R11 backend-scoped login client still checked in a renamed realm",
                  any("developer-memory-console" in x and "(R11" in x for x in f), f))

    # R11, both directions.
    sm = _clean()
    sm["roles"] = {"realm": [{"name": "A"}, {"name": "B"}]}
    sm["scopeMappings"] = [{"client": "conf", "roles": ["A", "B"]}]
    f, _ = check_realm("t", sm)
    cases.append(("R11 complete scope mapping passes", f == [], f))
    d = copy.deepcopy(sm)
    d["roles"]["realm"].append({"name": "C"})
    f, _ = check_realm("t", d)
    cases.append(("R11 role added without extending the mapping flagged", any("(R11)" in x and "'C'" in x for x in f), f))
    d = copy.deepcopy(sm)
    d["scopeMappings"].append({"client": "ghost", "roles": ["A", "B"]})
    f, _ = check_realm("t", d)
    cases.append(("R11 mapping for an undeclared client flagged", any("(R11)" in x and "ghost" in x for x in f), f))
    d = copy.deepcopy(sm)
    d["scopeMappings"] = []
    f, _ = check_realm("t", d)
    cases.append(("R11 a client with no entry is NOT flagged (deliberately role-less clients)", f == [], f))
    d = copy.deepcopy(sm)
    d["clients"][1]["attributes"] = {"openbank.mcp.tier": "H"}
    d["roles"]["realm"].append({"name": "offline_access"})
    d["scopeMappings"] = [{"client": "conf", "roles": ["offline_access"]}]
    f, _ = check_realm("t", d)
    cases.append(("R11 MCP client mapped to exactly offline_access passes", f == [], f))
    for cid in ("openbank-balance", "openbank-synthetic-transfer-verifier"):
        sa = copy.deepcopy(sm)
        sa["clients"][1]["clientId"] = cid
        sa["users"] = [{"username": f"service-account-{cid}", "serviceAccountClientId": cid, "realmRoles": ["A"]}]
        sa["scopeMappings"] = [{"client": cid, "roles": ["A"]}]
        f, _ = check_realm("t", sa)
        cases.append((f"R11 {cid} mapped to exactly its SA roles passes", f == [], f))
        sa["scopeMappings"] = [{"client": cid, "roles": ["A", "B"]}]
        f, _ = check_realm("t", sa)
        cases.append((f"R11 {cid} mapping a role its SA lacks flagged", any("dedicated M2M" in x for x in f), f))
        sa["scopeMappings"] = [{"client": cid, "roles": ["A"]}]
        sa["users"] = []
        f, _ = check_realm("t", sa)
        cases.append((f"R11 {cid} without a service-account user flagged", any("dedicated M2M" in x for x in f), f))
    d["scopeMappings"] = [{"client": "conf", "roles": ["offline_access", "A"]}]
    f, _ = check_realm("t", d)
    cases.append(("R11 MCP client mapped to a realm role flagged", any("(R11" in x and "MCP client" in x for x in f), f))
    ex = copy.deepcopy(sm)
    ex["realm"] = "openbank"
    ex["clients"][1]["clientId"] = "openbank-mcp-service"
    ex["roles"]["realm"] += [{"name": "ROLE_DEMO"}, {"name": "ROLE_VIEWER"}]
    ex["scopeMappings"] = [{"client": "openbank-mcp-service", "roles": ["A", "B"]}]
    f, _ = check_realm("openbank", ex)
    cases.append(("R11 openbank-mcp-service without DEMO/VIEWER passes", f == [], f))
    ex["scopeMappings"][0]["roles"].append("ROLE_DEMO")
    f, _ = check_realm("openbank", ex)
    cases.append(("R11 openbank-mcp-service mapped to ROLE_DEMO flagged",
                  any("ROLE_DEMO" in x and "least privilege" in x for x in f), f))
    ex["scopeMappings"][0]["roles"] = ["A", "B", "ROLE_LEGAL_COUNSEL"]
    ex["roles"]["realm"] += [{"name": r} for r in sorted(LEGAL_ROLES)]
    f, _ = check_realm("openbank", ex)
    cases.append(("R11 openbank-mcp-service mapped to a legal role flagged (ADR-0397)",
                  any("ROLE_LEGAL_COUNSEL" in x and "least privilege" in x for x in f), f))
    for cid in AI_AGENT_CLIENTS:
        ai = copy.deepcopy(sm)
        ai["realm"] = "openbank"
        ai["clients"][1]["clientId"] = cid
        ai["roles"]["realm"] += [{"name": r} for r in sorted(LEGAL_ROLES | SCOPE_EXCLUDED_ROLES[cid])]
        ai["scopeMappings"] = [{"client": cid, "roles": ["A", "B"]}]
        f, _ = check_realm("openbank", ai)
        cases.append((f"R11 {cid} without legal roles passes", f == [], f))
        ai["scopeMappings"][0]["roles"].append("ROLE_LEGAL_OFFICER")
        f, _ = check_realm("openbank", ai)
        cases.append((f"R11 {cid} mapped to a legal role flagged (ADR-0397)",
                      any(cid in x and "ROLE_LEGAL_OFFICER" in x and "least privilege" in x for x in f), f))
        ai["scopeMappings"][0]["roles"] = ["A", "B"] + sorted(PENSION_LEGAL_ROLES)
        f, _ = check_realm("openbank", ai)
        for role in sorted(PENSION_LEGAL_ROLES):
            cases.append((f"R11 {cid} mapped to {role} flagged (tipping-off)",
                          any(cid in x and role in x and "least privilege" in x for x in f), f))
    # Legal-role allowlist, both directions.
    lg = copy.deepcopy(sm)
    lg["realm"] = "openbank"
    lg["roles"]["realm"] += [{"name": r} for r in sorted(LEGAL_ROLES)]
    lg["clients"][1]["clientId"] = "openbank-admin-ui"
    lg["scopeMappings"] = [{"client": "openbank-admin-ui", "roles": ["A", "B"] + sorted(LEGAL_ROLES)}]
    f, _ = check_realm("openbank", lg)
    cases.append(("R11 openbank-admin-ui mapping every legal role passes", f == [], f))
    d = copy.deepcopy(lg)
    d["scopeMappings"][0]["roles"] = ["A", "B"]
    f, _ = check_realm("openbank", d)
    cases.append(("R11 openbank-admin-ui missing a legal role flagged",
                  any("openbank-admin-ui" in x and "omits" in x and "ROLE_LEGAL_INTAKE" in x for x in f), f))
    d = copy.deepcopy(lg)
    d["clients"][1]["clientId"] = "argocd"
    d["scopeMappings"] = [{"client": "argocd", "roles": ["A", "B"]}]
    f, _ = check_realm("openbank", d)
    cases.append(("R11 non-allowlisted client without legal roles passes", f == [], f))
    d["scopeMappings"][0]["roles"].append("ROLE_LEGAL_SUPERVISOR")
    f, _ = check_realm("openbank", d)
    cases.append(("R11 non-allowlisted client mapped to a legal role flagged",
                  any("argocd" in x and "ROLE_LEGAL_SUPERVISOR" in x and "least privilege" in x for x in f), f))
    for cid in sorted(MCP_SCOPED_M2M_CLIENTS):
        staff = copy.deepcopy(sm)
        staff["realm"] = "openbank"
        staff["clients"][1]["clientId"] = cid
        staff["roles"]["realm"].append({"name": "ROLE_API"})
        staff["scopeMappings"] = [{"client": cid, "roles": ["ROLE_API"]}]
        f, _ = check_realm("openbank", staff)
        cases.append((f"R11 {cid} mapped to ROLE_API passes", f == [], f))
        staff["scopeMappings"][0]["roles"].append("A")
        f, _ = check_realm("openbank", staff)
        cases.append((f"R11 {cid} mapped to an extra realm role flagged", any(cid in x and "(R11)" in x for x in f), f))
        staff["scopeMappings"] = []
        f, _ = check_realm("openbank", staff)
        cases.append((f"R11 {cid} missing the ROLE_API mapping flagged", any(cid in x and "(R11)" in x for x in f), f))

    # R12, both directions. `openid` is the reserved OIDC protocol scope, not a
    # client-scope definition; assigning it when clientScopes does not declare it
    # makes Keycloak log a warning and silently drop the assignment on import.
    scopes = _clean()
    scopes["clientScopes"] = [{"name": "profile"}]
    scopes["clients"][0]["defaultClientScopes"] = ["profile"]
    f, _ = check_realm("t", scopes)
    cases.append(("R12 declared client scope reference passes", f == [], f))
    d = copy.deepcopy(scopes)
    d["clients"][0]["optionalClientScopes"] = ["openid"]
    f, _ = check_realm("t", d)
    cases.append(("R12 undeclared client scope reference flagged", any("(R12)" in x and "openid" in x for x in f), f))

    app = _clean()
    app["clients"][0]["clientId"] = "openbank-app"
    mappers = [{
        "name": f"{audience}-audience", "protocolMapper": "oidc-audience-mapper",
        "config": {"included.custom.audience": audience, "access.token.claim": "true"},
    } for audience in ("openbank-edge", "openbank-rum")]
    app["clients"][0]["protocolMappers"] = mappers
    f, _ = check_realm("openbank-customers", app)
    cases.append(("R13 customer app publishes both custom access-token audiences", f == [], f))
    mappers[0]["config"] = {"included.client.audience": "openbank-edge", "access.token.claim": "true"}
    f, _ = check_realm("openbank-customers", app)
    cases.append(("R13 unresolved client audience target flagged", any("openbank-edge" in x and "(R13)" in x for x in f), f))
    del mappers[1]
    f, _ = check_realm("openbank-customers", app)
    cases.append(("R13 absent RUM audience flagged", any("openbank-rum" in x and "(R13)" in x for x in f), f))

    for holder, label in (("clients", "client"), ("clientScopes", "client scope")):
        d = _clean()
        d.setdefault("clientScopes", [{"name": "scoped"}])
        config = {"included.client.audience": "conf", "access.token.claim": "true"}
        d[holder][0]["protocolMappers"] = [{
            "name": "aud", "protocolMapper": "oidc-audience-mapper", "config": config,
        }]
        f, _ = check_realm("t", d)
        cases.append((f"R14 {label} audience naming a declared client passes", f == [], f))
        config["included.client.audience"] = "ghost"
        f, _ = check_realm("t", d)
        cases.append((f"R14 {label} audience naming no client flagged",
                      len(f) == 1 and "(R14)" in f[0] and "ghost" in f[0], f))
        del config["included.client.audience"]
        config["included.custom.audience"] = "ghost"
        f, _ = check_realm("t", d)
        cases.append((f"R14 {label} custom audience passes", f == [], f))

    bad = 0
    for label, passed, detail in cases:
        print(f"  {'PASS' if passed else 'FAIL'}  {label}")
        if not passed:
            bad += 1
            print(f"        got: {detail}")
    print(f"self-test: {len(cases) - bad}/{len(cases)} passed")
    _ = copy  # keep the import honest for future cases
    return 1 if bad else 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--self-test", action="store_true")
    args = ap.parse_args()

    if args.self_test:
        return self_test()

    paths = sorted(glob.glob(REALM_GLOB))
    if not paths:
        print(f"::error::no realm template matched {REALM_GLOB} — the gate read nothing.")
        return 1

    findings, n_clients, n_users = run(paths)
    print(
        f"realm-template-importable: compared {len(paths)} template(s), "
        f"{n_clients} client(s), {n_users} user(s) against 14 rules."
    )
    for p in paths:
        print(f"  - {p}")
    for f in findings:
        print(f"::error::{f}")
    if findings:
        print(
            f"::error::{len(findings)} finding(s). Keycloak imports a realm on COLD START ONLY, "
            f"so a malformed template ships silently — see "
            f"openbank-infra/gitops/components/keycloak/README.md."
        )
        return 1
    print("OK — no known-fatal shape in any committed realm template.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
