#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Every action an elevatable role may call is classified for admin elevation (ADR-0406 D2, D7).

An elevated admin holds a legal role for a limited time. `rules.yaml: admin_elevation` decides what
that role may then reach, in three lists: read_actions (READ and WRITE elevations), write_actions
(WRITE only) and excluded_actions (never). restricted.read_actions re-opens single excluded reads
for the separately approved restricted scope (D7). This gate fails when a service that accepts elevations
serves an action to an elevatable role and the action is in none of them, so each new action gets a
decision in the change that adds it. rest.rego refuses the same gap at run time.

SUBJECT, derived and never listed: the services whose main code contains an AdminElevationAugmentor
or whose application.yaml configures `admin-elevation`. The sandbox manifests in rules.yaml must
name exactly the same services.

WHAT COUNTS AS CALLABLE
  * an endpoint whose @RolesAllowed (method, else class) names an elevatable role;
  * an endpoint with no role restriction (@Authenticated, @PermitAll, nothing), unless the action is
    in MACHINE_ONLY below;
  * with --require-opa, also every action the real policy allows a person holding one elevatable
    role. That run also proves that nobody with those roles reaches a MACHINE_ONLY action, and it
    prints a notice for an action the policy grants such a role although no endpoint serves it.

FINDINGS: an unclassified action; an action in two lists; a listed action no endpoint serves; an
invalid name (it would void the whole block at run time); a READ action served by anything but GET;
a WRITE action served only by GET; a lifecycle action in a list; a restricted entry that is not
excluded, is not named `.read` or is served by anything but GET or HEAD (the scope could then change
or erase data); any other list under `restricted`; and any endpoint without @Authorize, whatever its
roles: OPA never sees such a request, so no list applies to it. NO_POLICY holds the few exceptions:
each covers exactly one read, names no elevatable role, and fails once the endpoint's access is no
longer the one written down. Endpoints inherited from an interface in the shared libraries count as
the service's own.

Anything the reader cannot parse is a finding too: an action that is not a string literal, a role
that does not resolve to one constant, an annotation bound to no function, an annotation list
(`@[...]`), an alias of an annotation read here, a custom HTTP method, a route outside JAX-RS, and a
direct use of a policy decision point, whose actions are not visible in annotations.

NOT COVERED: whether a decision is right. The lists are reviewed by people. Nor the shared libraries' own
endpoints (service info, configuration, SBOM, docs): they are reads and name no role.

Usage: check-admin-elevation-actions.py [--root .] [--require-opa] | --self-test
"""
from __future__ import annotations

import argparse
import functools
import json
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gatelib  # noqa: E402

RULES = "openbank-libs/governance/rules.yaml"
REST = "openbank-libs/governance/policies/rest.rego"
AGENTS = "openbank-infra/opa/policies/agents.rego"
ROLES = "openbank-libs-domain/src/main/kotlin/com/openbank/libs/security/Roles.kt"
LISTS = ("read_actions", "write_actions", "excluded_actions")
# Same pattern as admin_elevation_action_pattern in rest.rego; check() holds them together.
NAME = r"^[a-z][a-zA-Z0-9-]*(\.[a-z][a-zA-Z0-9-]*)+$"
# Open at the JAX-RS layer, closed to every person by policy. Proven with --require-opa.
MACHINE_ONLY = {"legal.admin-elevation.live.verify", "legal.admin-elevation.use.record"}
OPEN = None  # roles of an endpoint without a role restriction


@dataclass(frozen=True)
class Exempt:
    """Why an endpoint need not ask the policy, and the access that makes this true."""
    why: str
    roles: frozenset[str] | None = OPEN  # exactly these; OPEN needs @Authenticated and `check`
    check: tuple[str, ...] = ()  # the call in the function's own body, then what its file must call


# (file, function) -> the only endpoints that do not ask the policy.
NO_POLICY = {
    ("openbank-balance-service/src/main/kotlin/com/openbank/balance/infrastructure/rest/McpBalanceReadResource.kt",
     "read"): Exempt("needs a customer's own live MCP grant, bound to the token; no staff role is consulted",
                     check=("requireBinding(account)", "McpBalanceReadIdentity.resolve(jwt,")),
    ("openbank-account-service/src/main/kotlin/com/openbank/account/infrastructure/rest/AccountReconciliationResource.kt",
     "reconciliationSummary"): Exempt("ids, versions and counts, for roles no elevation carries",
                                      roles=frozenset({"ROLE_API", "ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE"})),
}
LIBS = "openbank-libs*/src/main"
VERBS = {"GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE"}
SAFE = {"GET", "HEAD", "OPTIONS"}
# What may serve an action the restricted scope re-opens.
RESTRICTED_VERBS = {"GET", "HEAD"}
# The only annotations a resource function without a HTTP method may carry; another may be a method.
INERT = {"Suppress", "Inject", "PostConstruct", "PreDestroy"}


class Unreadable(Exception):
    pass


@dataclass
class Endpoint:
    where: str
    key: tuple[str, str]
    verb: str
    action: str | None
    roles: frozenset[str] | None
    auth: frozenset[str] = frozenset()  # access annotations that apply
    own: str = ""  # the function's body, without comments
    code: str = ""  # its file, without comments

    def misses(self, expected: Exempt) -> str | None:
        """What differs from the access an exception was given for."""
        if self.verb not in SAFE:
            return f"it is a {self.verb}"
        if self.roles != expected.roles:
            return "its roles are gone" if self.roles is OPEN else f"its roles are {', '.join(sorted(self.roles)) or 'none'}"
        if expected.roles is OPEN:
            if self.auth != {"Authenticated"}:
                return "it is not @Authenticated"
            if not expected.check or expected.check[0] not in self.own or any(c not in self.code for c in expected.check):
                return "its token check is gone"
        return None


@functools.lru_cache(maxsize=None)  # the self-test reads the same files once per case
def blank(text: str) -> tuple[str, str]:
    """(code without comments, the same with string contents blanked); offsets are unchanged."""
    code, mask = list(text), list(text)
    i, n = 0, len(text)

    def wipe(target, a, b):
        for k in range(a, b):
            if target[k] != "\n":
                target[k] = " "

    while i < n:
        if text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            wipe(code, i, j), wipe(mask, i, j)
        elif text.startswith("/*", i):
            depth, j = 1, i + 2  # Kotlin block comments nest
            while j < n and depth:
                if text.startswith("/*", j):
                    depth, j = depth + 1, j + 2
                elif text.startswith("*/", j):
                    depth, j = depth - 1, j + 2
                else:
                    j += 1
            wipe(code, i, j), wipe(mask, i, j)
        elif text.startswith('"""', i):
            j = text.find('"""', i + 3)
            if j < 0:
                raise Unreadable("unterminated raw string")
            j += 3
            while j < n and text[j] == '"':
                j += 1
            wipe(mask, i + 3, j - 3)
        elif text[i] == '"':
            j = i + 1
            while j < n and text[j] != '"':
                if text[j] == "\n":
                    raise Unreadable("unterminated string")
                # A string inside `${ }` would end this one early: skip the template as a unit.
                if text.startswith("${", j):
                    depth, j = 1, j + 2
                    while j < n and depth:
                        if text[j] == '"':
                            j = text.find('"', j + 1)
                            if j < 0:
                                raise Unreadable("unterminated string")
                        depth += {"{": 1, "}": -1}.get(text[j], 0)
                        j += 1
                    continue
                j += 2 if text[j] == "\\" else 1
            wipe(mask, i + 1, j)
            j += 1
        elif text[i] == "'":
            m = re.compile(r"'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'").match(text, i)
            j = m.end() if m else i + 1
            wipe(mask, i, j) if m else None
        else:
            i += 1
            continue
        i = j
    return "".join(code), "".join(mask)


def close(mask: str, at: int) -> int:
    """Offset just after the bracket that closes the one at `at`."""
    pairs, stack = {"(": ")", "[": "]", "{": "}"}, []
    for i in range(at, len(mask)):
        if mask[i] in pairs:
            stack.append(pairs[mask[i]])
        elif mask[i] in ")]}":
            if not stack or stack.pop() != mask[i]:
                raise Unreadable("unbalanced brackets")
            if not stack:
                return i + 1
    raise Unreadable("unbalanced brackets")


ANNOTATION = re.compile(r"@(?:(?:file|field|get|set|param|property|receiver|delegate|setparam):)?([A-Za-z_][\w.]*)")
DECLARATION = re.compile(
    r"\s*(?:(?:public|internal|private|protected|open|override|suspend|abstract|final|inline|data|sealed|value"
    r"|enum|annotation|companion|operator|tailrec|infix|external|lateinit|const|inner|actual|expect)\b\s*)*"
    r"(fun|class|interface|object|val|var|typealias|constructor)\b")
AUTH = {"Authorize", "RolesAllowed", "PermitAll", "DenyAll", "Authenticated"}
KNOWN = "|".join(sorted(AUTH | VERBS | {"Path", "HttpMethod", "RegisterRestClient"}))
def patterns(*pairs):
    return [(re.compile(p, re.M), why) for p, why in pairs]


# Shapes this reader does not follow. Each is a finding, so none can hide an endpoint.
NOTATION = patterns(
    (r"@(?:\w+:)?\[", "an annotation list `@[...]`: write the annotations one by one"),
    (r"@(?:\w+:)?[\w.]*`", "an annotation in backticks"),
    (rf"^\s*import\s[^\n]*\b(?:{KNOWN})`?\s+as\b|\btypealias\s+\w+\s*=\s*[\w.]*\b(?:{KNOWN})\b",
     "an alias of an annotation this gate reads: use its own name"),
    (r"@(?:[\w.]+\.)?HttpMethod\b", "a custom HTTP method annotation"),
)
BYPASS = patterns(
    (r"\w*PolicyDecisionPoint|\bAuthzQuery\b",
     "PolicyDecisionPoint used directly: its actions cannot be read from annotations"),
    (r"\bio\.vertx\.(?:\w+\.)?ext\.web\.(?:Router?\b|\*)|\bio\.quarkus\.(?:vertx\.web|websockets|grpc)\b"
     r"|\bManagementInterface\b|\bvertx\.http\.runtime\.filters\b|\bcreateHttpServer\b"
     r"|\bjakarta\.(?:servlet|websocket)\b|\borg\.eclipse\.microprofile\.graphql\b", "a route outside JAX-RS"),
)


def blocks(code: str, mask: str):
    """(annotations, declaration keyword, offset) for every annotated declaration."""
    i = 0
    while (m := ANNOTATION.search(mask, i)):
        found, i = [], m.start()
        while (m := re.compile(r"\s*").match(mask, i)) and (a := ANNOTATION.match(mask, m.end())):
            end, args = a.end(), None
            if end < len(mask) and mask[end] == "(":
                end = close(mask, end)
                args = code[a.end() + 1:end - 1]
            found.append((a.group(1).rsplit(".", 1)[-1], args))
            i = end
        d = DECLARATION.match(mask, i)
        yield found, d.group(1) if d else None, i


def body(mask: str, at: int) -> tuple[int, int] | None:
    """Span of a class body whose header starts at `at`, or None for a class without one."""
    i = at
    while i < len(mask):
        if mask[i] in "([":
            i = close(mask, i)
            continue
        if mask[i] == "{":
            return i, close(mask, i)
        if mask[i] in "@}" or re.compile(r"\n(?:\S.*\b)?(?:fun|class|interface|object|val|var)\b").match(mask, i):
            return None
        i += 1
    return None


@functools.lru_cache(maxsize=None)
def constants_in(text: str) -> list[tuple[str, str]]:
    return re.findall(r'\bconst val (\w+)(?:\s*:\s*String)?\s*=\s*"((?:ROLE_|legal:)[^"$]*)"', text)


def constants(texts: dict[str, str]) -> dict[str, set[str]]:
    """Role constants by plain name; qualified uses resolve by their last part."""
    out: dict[str, set[str]] = {}
    for text in texts.values():
        for name, value in constants_in(text):
            out.setdefault(name, set()).add(value)
    return out


def roles_of(args: str | None, known: dict[str, set[str]]) -> frozenset[str]:
    out = set()
    for part in re.split(r",", re.sub(r"^\s*(?:value\s*=\s*)?\[(.*)\]\s*$", r"\1", args or "", flags=re.S)):
        part = part.strip()
        if not part:
            continue
        if m := re.fullmatch(r'"([^"$]+)"', part):
            out.add(m.group(1))
        elif re.fullmatch(r"[\w.]+", part) and len(known.get(part.rsplit(".", 1)[-1], ())) == 1:
            out |= known[part.rsplit(".", 1)[-1]]
        else:
            raise Unreadable(f"role `{part}` does not resolve to one constant")
    if not out:
        raise Unreadable("@RolesAllowed without a role")
    return frozenset(out)


def access(annotations, known) -> tuple[bool, frozenset[str] | None]:
    """(is there an access annotation, the roles it admits)."""
    names = dict(annotations)
    if "RolesAllowed" in names:
        return True, roles_of(names["RolesAllowed"], known)
    if "DenyAll" in names:
        return True, frozenset()
    return bool({"PermitAll", "Authenticated"} & set(names)), OPEN


def structure(code: str, mask: str, known: dict[str, set[str]]):
    """Annotated declarations, and the classes as (start, end, access, kind, annotations, name)."""
    classes = []
    found = list(blocks(code, mask))
    for marks, kind, at in found:
        if kind in ("class", "interface", "object"):
            span = body(mask, DECLARATION.match(mask, at).end())
            if span:
                head = DECLARATION.match(mask, at)
                name = re.compile(r"\s*(\w*)").match(mask, head.end()).group(1)
                kind = "abstract class" if re.search(r"\babstract\b", head.group(0)) else kind
                classes.append((*span, access(marks, known), kind, dict(marks), name))
    # A class with no annotation of its own still encloses functions.
    for m in re.finditer(r"^[ \t]*((?:\w+\s+)*)(class|interface|object)\s+(\w+)", mask, re.M):
        span = body(mask, m.end())
        if span and all(span[0] != c[0] for c in classes):
            kind = "abstract class" if "abstract" in m.group(1).split() else m.group(2)
            classes.append((*span, (False, OPEN), kind, {}, m.group(3)))
    return found, classes


def function(code: str, mask: str, at: int) -> str:
    """The block body of the function declared at `at`; empty for any other form."""
    end = close(mask, mask.index("(", DECLARATION.match(mask, at).end()))
    m = re.compile(r"[^{}=@]*(?=\{)").match(mask, end)
    return code[m.end():close(mask, m.end())] if m else ""


def enclosing(classes, at: int):
    return max((c for c in classes if c[0] < at < c[1]), key=lambda c: c[0], default=None)


def contracts(root: Path, known: dict[str, set[str]]) -> dict[str, list[tuple[str, str, frozenset[str] | None]]]:
    """Shared-library interfaces that declare endpoints: name -> (function, verb, roles)."""
    out: dict[str, list] = {}
    for path in sorted(p for lib in root.glob(LIBS) for p in lib.rglob("*.kt")):
        text = path.read_text()
        if re.search(rf"\b(?:{KNOWN})\b", text):
            for pattern, why in NOTATION:
                if pattern.search(blank(text)[1]):
                    raise Unreadable(f"{path.relative_to(root)}: {why}")
        if not re.search(rf"@(?:[\w.]+\.)?(?:{'|'.join(sorted(VERBS))})\b", text):
            continue
        code, mask = blank(text)
        found, classes = structure(code, mask, known)
        for marks, kind, at in found:
            owner = enclosing(classes, at)
            for verb in sorted({n for n, _ in marks} & VERBS):
                if kind == "fun" and owner and owner[3] in ("interface", "abstract class"):
                    own, roles = access(marks, known)
                    name = re.compile(r"[^(]*").match(mask, at).group(0).split()[-1]
                    out.setdefault(owner[5], []).append((name, verb, roles if own else owner[2][1]))
    return out


def endpoints(path: str, text: str, known: dict[str, set[str]], shared=None) -> list[Endpoint]:
    return read_file(path, text, *(tuple(sorted((k, tuple(sorted(v) if isinstance(v, set) else v))
                                                for k, v in (d or {}).items())) for d in (known, shared)))


@functools.lru_cache(maxsize=None)  # see blank()
def read_file(path: str, text: str, constant_items, shared_items) -> list[Endpoint]:
    known, shared = {k: set(v) for k, v in constant_items}, dict(shared_items)
    words = "|".join([KNOWN, *(shared or {})])
    if not re.search(rf"\b(?:{words})\b|PolicyDecisionPoint|AuthzQuery|createHttpServer|ManagementInterface"
                     r"|\b(?:io|jakarta|org)\.", text):
        return []
    code, mask = blank(text)
    for pattern, why in NOTATION + BYPASS:
        if pattern.search(mask):
            raise Unreadable(why)
    out, seen = [], 0
    found, classes = structure(code, mask, known)
    for name, declared in (shared or {}).items():
        if re.search(rf"^\s*import\s[^\n]*\b{name}`?\s+as\b|\btypealias\s+\w+\s*=\s*[\w.]*\b{name}\b", mask, re.M):
            raise Unreadable(f"an alias of the shared endpoint interface {name}: use its own name")
        m = re.search(rf"^(?!\s*import\b).*\b{name}\b", mask, re.M)
        if m:
            line = text.count(chr(10), 0, m.end()) + 1
            out += [Endpoint(f"{path}:{line} {fun}", (path, fun), verb, None, roles, code=code) for fun, verb, roles in declared]
    for marks, kind, at in found:
        names = dict(marks)
        if kind == "fun" and not set(names) & VERBS and (other := set(names) - AUTH - INERT - {"Path"}):
            owner = enclosing(classes, at)
            if owner and "Path" in owner[4]:
                raise Unreadable(f"@{sorted(other)[0]} on a resource function without a known HTTP method")
        if not (set(names) & (AUTH | VERBS | {"Path"})):
            continue
        if kind in ("class", "interface", "object"):
            if "Authorize" in names:
                raise Unreadable("@Authorize on a class")
            continue
        if kind != "fun" and not set(names) & (AUTH | VERBS):
            continue
        if kind != "fun":
            raise Unreadable("an access annotation is not followed by a function")
        seen += "Authorize" in names
        name = re.compile(r"[^(]*").match(mask, at).group(0).split()[-1]
        where = f"{path}:{text.count(chr(10), 0, at) + 1} {name}"
        owner = enclosing(classes, at)
        verbs = sorted(set(names) & VERBS)
        if owner and "RegisterRestClient" in owner[4]:
            if set(names) & AUTH or set(owner[4]) & AUTH:
                raise Unreadable(f"{name}: a REST client with an access annotation; is it served here?")
            continue  # outgoing client
        if owner and owner[3] in ("interface", "abstract class") and "Authorize" in names:
            raise Unreadable(f"{name}: @Authorize on an {owner[3]} is lost in the implementation")
        action = None
        if "Authorize" in names:
            m = re.search(r'(?:^|,)\s*action\s*=\s*"([^"$]*)"\s*(?:,|$)', names["Authorize"] or "")
            if not m:
                raise Unreadable(f"{name}: @Authorize without a literal action")
            action = m.group(1)
        if len(verbs) != 1:
            raise Unreadable(f"{name}: {len(verbs)} HTTP methods on an endpoint with an access or path annotation")
        own, roles = access(marks, known)
        if not own and owner:
            roles = owner[2][1]
        auth = set(names) & AUTH or (set(owner[4]) & AUTH if owner else set())
        out.append(Endpoint(where, (path, name), verbs[0], action, roles, frozenset(auth), function(code, mask, at), code))
    if seen != len(re.findall(r"@(?:[\w.]+\.)?Authorize\b", mask)):
        raise Unreadable("an @Authorize was not attached to a function")
    return out


def services(root: Path) -> list[str]:
    out = []
    for main in sorted(root.glob("openbank-*/src/main")):
        module = main.parts[-3]
        config = main / "resources/application.yaml"
        hosts = any(main.rglob("AdminElevationAugmentor.kt")) or (
            config.is_file() and re.search(r"^\s*admin-elevation\s*:", config.read_text(), re.M))
        if hosts:
            out.append(module)
    return out


def extension(root: Path, module: str) -> Path:
    stem = module.removeprefix("openbank-").removesuffix("-service").replace("-", "_")
    ext = sorted(root.glob(f"openbank-infra/gitops/components/*/{stem}_rest_ext.rego"))
    if len(ext) != 1:
        raise Unreadable(f"{module}: expected one {stem}_rest_ext.rego, found {len(ext)}")
    return ext[0]


def policy_grants(root: Path, module: str, rules: dict, actions: set[str], roles: list[str]) -> dict[str, set[str]]:
    """Which of `actions` the real policy allows a person holding exactly one of `roles`."""
    ext = extension(root, module)
    with tempfile.TemporaryDirectory() as td:
        (Path(td) / "data.json").write_text(json.dumps({"rules": rules}, default=str))
        (Path(td) / "input.json").write_text(json.dumps({"actions": sorted(actions), "roles": roles}))
        query = (
            '[[a, r] | some a in input.actions; some r in input.roles; '
            'd := data.openbank.rest.allow with input as {"principal": {"id": "person", "type": "HUMAN", '
            '"service_account": false, "roles": [r]}, "action": a, "resource": {"type": "probe", "id": "p"}, '
            '"attributes": {}}; d.allow == true]')
        policies = [root / REST, *([root / AGENTS] if (root / AGENTS).is_file() else []), ext]
        cmd = ["opa", "eval", "--import", "rego.v1", "-f", "json", "-d", f"{td}/data.json", "-i", f"{td}/input.json"]
        for p in policies:
            cmd += ["-d", str(p)]
        run = subprocess.run([*cmd, query], capture_output=True, text=True)
        if run.returncode != 0:
            raise Unreadable(f"{module}: opa eval failed: {(run.stderr or run.stdout).strip()[:300]}")
        rows = json.loads(run.stdout)["result"][0]["expressions"][0]["value"]
    out: dict[str, set[str]] = {}
    for action, role in rows:
        out.setdefault(action, set()).add(role)
    return out


def restricted_reads(block: dict, listed: dict[str, list[str]]) -> tuple[list[str], list[str]]:
    """The excluded actions the restricted scope re-opens, and what is wrong with that list."""
    at, findings = f"{RULES}: admin_elevation.restricted", []
    scope = block.get("restricted")
    if not isinstance(scope, dict):
        return [], [f"{at} is missing"]
    if extra := sorted(str(k) for k in set(scope) - {"ttl_minutes", "read_actions"}):
        findings.append(f"{at}: unknown key {', '.join(extra)}; the scope has one list, for reads")
    values = scope.get("read_actions")
    if not isinstance(values, list) or not values:
        return [], [*findings, f"{at}.read_actions is not a filled list"]
    for v in values:
        if not isinstance(v, str) or not re.fullmatch(NAME, v):
            findings.append(f"{at}.read_actions: invalid action name {v!r}; it would void the list")
            continue
        if not v.endswith(".read"):
            findings.append(f"{v}: the restricted scope may re-open only an action named `.read`")
        if listed.get(v) != ["excluded_actions"]:
            findings.append(f"{v}: in restricted.read_actions, but not only in excluded_actions")
        if values.count(v) > 1:
            findings.append(f"{v}: listed more than once in restricted.read_actions")
    return sorted({v for v in values if isinstance(v, str)}), findings


def named_in_policy(root: Path, module: str, rules: dict) -> set[str]:
    """Every action name written in the module's policies or in the role matrix."""
    text = "".join(p.read_text() for p in (root / REST, extension(root, module)))
    matrix = (rules.get("authz") or {}).get("role_action_matrix") or {}
    return {n for n in re.findall(r'"([^"\n]+)"', text + json.dumps(matrix)) if re.fullmatch(NAME, n)}


def check(root: Path, use_opa: bool = False, notices: list[str] | None = None) -> tuple[list[str], int]:
    findings: list[str] = []
    unserved: set[str] = set()
    rules = gatelib.load_yaml(root / RULES)
    block = (rules or {}).get("admin_elevation")
    if not isinstance(block, dict):
        return [f"{RULES}: no admin_elevation block"], 0
    listed: dict[str, list[str]] = {}
    for key in LISTS:
        values = block.get(key)
        if not isinstance(values, list) or not values:
            findings.append(f"{RULES}: admin_elevation.{key} is not a filled list")
            continue
        for v in values:
            if not isinstance(v, str) or not re.fullmatch(NAME, v):
                findings.append(f"{RULES}: admin_elevation.{key}: invalid action name {v!r}; it would void the block")
            else:
                listed.setdefault(v, []).append(key)
    elevatable = block.get("elevatable_roles") or []
    if not elevatable:
        findings.append(f"{RULES}: admin_elevation.elevatable_roles is empty")
    rego = (root / REST).read_text()
    if NAME.replace("\\", "\\\\") not in rego:
        findings.append(f"{REST}: admin_elevation_action_pattern differs from the pattern in this gate")
    m = re.search(r"^admin_elevation_lifecycle_actions := \{(.*?)^\}", rego, re.M | re.S)
    lifecycle = set(re.findall(r'"([^"]+)"', m.group(1))) if m else set()
    if not lifecycle:
        findings.append(f"{REST}: admin_elevation_lifecycle_actions not found")
    for action, keys in sorted(listed.items()):
        if len(keys) > 1:
            findings.append(f"{action}: listed more than once ({', '.join(keys)})")
        if action in lifecycle:
            findings.append(f"{action}: a lifecycle action is always reachable and must not be listed")
    restricted, found = restricted_reads(block, listed)
    findings += found

    modules = services(root)
    declared = {Path(p).name.removesuffix(".yaml") for p in block.get("sandbox_manifests") or []}
    if {m.removeprefix("openbank-") for m in modules} != declared:
        findings.append(f"services accepting elevations {modules} differ from admin_elevation.sandbox_manifests {sorted(declared)}")
    try:
        shared = contracts(root, constants({ROLES: (root / ROLES).read_text()}))
    except Unreadable as e:
        findings.append(f"shared libraries: cannot be read: {e}")
        shared = {}
    excused: list[tuple[str, str]] = []
    served: dict[str, list[Endpoint]] = {}
    count = 0
    for module in modules:
        files = {str(p.relative_to(root)): p.read_text() for p in sorted((root / module / "src/main").rglob("*.kt"))}
        known = constants({**files, ROLES: (root / ROLES).read_text()})
        mine: list[Endpoint] = []
        for path, text in files.items():
            try:
                mine += endpoints(path, text, known, shared)
            except Unreadable as e:
                findings.append(f"{path}: cannot be read: {e}")
        count += len(mine)
        callable_by: dict[str, str] = {}
        for e in mine:
            named = sorted((e.roles or frozenset()) & set(elevatable))
            if e.action is None:
                expected = NO_POLICY.get(e.key)
                excused += [e.key] if expected else []
                wrong = e.misses(expected) if expected else None
                if wrong or named or not expected:
                    who = f"served to {', '.join(named)}" if named else "served"
                    findings.append(f"{e.where}: {who} without @Authorize, so the policy is never asked ({e.verb})"
                                    + (f"; its NO_POLICY entry no longer holds: {wrong}" if wrong else ""))
                continue
            served.setdefault(e.action, []).append(e)
            if named:
                callable_by.setdefault(e.action, f"{e.where}, @RolesAllowed {', '.join(named)}")
            elif e.roles is OPEN and e.action not in MACHINE_ONLY:
                callable_by.setdefault(e.action, f"{e.where}, no role restriction")
        if use_opa:
            try:
                here = {e.action for e in mine if e.action}
                grants = policy_grants(root, module, rules, here | named_in_policy(root, module, rules), elevatable)
                unserved |= set(grants) - here
                grants = {a: by for a, by in grants.items() if a in here}
            except Unreadable as e:
                findings.append(str(e))
                grants = {}
            for action, by in sorted(grants.items()):
                callable_by.setdefault(action, f"policy allows {', '.join(sorted(by))}")
                if action in MACHINE_ONLY:
                    findings.append(f"{action}: MACHINE_ONLY, but the policy allows {', '.join(sorted(by))}")
        for action, why in sorted(callable_by.items()):
            if action not in listed and action not in lifecycle:
                findings.append(f"{action}: not classified as read, write or excluded ({why})")
    if notices is not None:
        # The policies of one service also carry grants for another's actions, so only now is it clear.
        notices += [f"{a}: the policy grants it to a legal role, but no endpoint here serves it"
                    for a in sorted(unserved - set(served))]
    for path, name in sorted(NO_POLICY):
        if (n := excused.count((path, name))) != 1:
            findings.append(f"{path} {name}: in NO_POLICY for one endpoint without @Authorize, but {n} exist")
    for action in restricted:
        verbs = {e.verb for e in served.get(action, [])}
        if not verbs:
            findings.append(f"{action}: listed in restricted.read_actions, but no endpoint serves it")
        elif wrong := sorted(verbs - RESTRICTED_VERBS):
            findings.append(f"{action}: the restricted scope may re-open reads only, but {', '.join(wrong)} serves it")
    for action, keys in sorted(listed.items()):
        verbs = {e.verb for e in served.get(action, [])}
        if not verbs:
            findings.append(f"{action}: listed in {keys[0]}, but no endpoint serves it")
        elif "read_actions" in keys and verbs - SAFE:
            findings.append(f"{action}: a READ action served by {', '.join(sorted(verbs - SAFE))}")
        elif "write_actions" in keys and not verbs - SAFE:
            findings.append(f"{action}: a WRITE action that only reads")
    return findings, count


def self_test(root: Path) -> int:
    """Runs on a copy of the real subject, so a fixture cannot drift from the code it stands for."""
    use_opa = shutil.which("opa") is not None
    with tempfile.TemporaryDirectory() as td:
        base = Path(td) / "base"
        keep = [RULES, REST, AGENTS, ROLES]
        # From the manifests, not services(): that reads every service's configuration, and the
        # self-test may read only what gates.yaml declares in selftest_inputs.
        manifests = gatelib.load_yaml(root / RULES)["admin_elevation"]["sandbox_manifests"]
        keep += [str(p.relative_to(root)) for m in manifests for p in (root / m).parent.glob(
            Path(m).name.removesuffix(".yaml").removesuffix("-service").replace("-", "_") + "_rest_ext.rego")]
        for module in ("openbank-" + Path(m).name.removesuffix(".yaml") for m in manifests):
            keep += [str(p.relative_to(root)) for p in (root / module / "src/main").rglob("*")
                     if p.suffix == ".kt" or p.name == "application.yaml"]
        keep += [str(p.relative_to(root)) for lib in root.glob(LIBS) for p in lib.rglob("*.kt")]
        for rel in keep:
            if (root / rel).is_file():
                (base / rel).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(root / rel, base / rel)
        case = "openbank-legal-process-service/src/main/kotlin/com/openbank/legalprocess/case/LegalCaseResource.kt"
        ext = "openbank-infra/gitops/components/legal-process/legal_process_rest_ext.rego"
        mcp, reconciliation = (p for p, _ in NO_POLICY)
        contract = "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/analytics/ReconciliationSummaryContract.kt"
        one = '    @GET\n    @Path("/new")\n    {0}\n    fun added(): String = ""\n'

        def resource(annotations: str, head: str = "@RolesAllowed(LEGAL_OFFICER)\n") -> dict:
            return {"new": (head + 'internal class AddedResource {\n' + one.format(annotations) + "}\n")}

        cases = [
            ("unchanged tree", {}, None),
            ("unclassified action", resource('@Authorize(action = "legal.case.added")'), "legal.case.added: not classified"),
            ("unclassified, role on the method", resource(
                '@RolesAllowed(Roles.ADMIN, LEGAL_COUNSEL)\n    @Authorize(action = "legal.case.added")',
                '@RolesAllowed("ROLE_API")\n'), "legal.case.added: not classified"),
            ("unclassified, multi-line roles", resource(
                '@RolesAllowed(\n        Roles.ADMIN,\n        LEGAL_COUNSEL, // why\n    )\n    @Authorize(\n'
                '        action = "legal.case.added",\n        resource = "#id",\n    )', ""), "legal.case.added: not classified"),
            ("unclassified, no role restriction", resource('@Authorize(action = "legal.case.added")', "@Authenticated\n"),
             "legal.case.added: not classified"),
            ("no elevatable role", resource('@Authorize(action = "legal.case.added")', '@RolesAllowed("ROLE_API")\n'), None),
            ("only in a comment", resource('// @Authorize(action = "legal.case.added")\n'
                '    @Authorize(action = "legal.case.browse")'), None),
            ("@Authorize commented out", resource('// @Authorize(action = "legal.case.browse")', '@RolesAllowed("ROLE_API")\n'),
             "without @Authorize"),
            # Requests that never reach the policy.
            ("no @Authorize, interface with a legal role", {"new": '@Path("/x")\n@RolesAllowed(LEGAL_OFFICER)\n'
                'interface AddedApi {\n    @GET\n    fun added(): String\n}\n'}, "without @Authorize"),
            ("no @Authorize, interface with a legal role on the function", {"new": 'interface AddedApi {\n    @POST\n'
                '    @RolesAllowed(LEGAL_OFFICER)\n    fun added(): String\n}\n'}, "without @Authorize"),
            ("no @Authorize, interface without roles", {"new": 'interface AddedApi {\n    @GET\n    fun added(): String\n}\n'},
             "without @Authorize"),
            ("client interface with a legal role", {"new": '@RegisterRestClient(configKey = "x")\n@RolesAllowed(LEGAL_OFFICER)\n'
                'interface AddedClient {\n    @GET\n    fun added(): String\n}\n'}, "REST client with an access annotation"),
            ("plain client interface", {"new": '@RegisterRestClient(configKey = "x")\ninterface AddedClient {\n    @GET\n'
                '    fun added(): String\n}\n'}, None),
            ("@Authorize on an interface", {"new": 'interface AddedApi {\n    @GET\n    @Authorize(action = "legal.case.browse")\n'
                '    fun added(): String\n}\n'}, "lost in the implementation"),
            ("@Authorize on an abstract class", {"new": 'abstract class AddedBase {\n    @GET\n'
                '    @Authorize(action = "legal.case.browse")\n    open fun added(): String = ""\n}\n'}, "lost in the implementation"),
            ("no @Authorize, role checked in code", resource('@Produces("text/plain")', "@Authenticated\n"), "without @Authorize"),
            ("no @Authorize, no access annotation", resource('@Produces("text/plain")', ""), "without @Authorize"),
            ("no @Authorize, another role", resource('@Produces("text/plain")', '@RolesAllowed("ROLE_API")\n'), "without @Authorize"),
            ("annotation list", resource("@[Produces RolesAllowed(LEGAL_OFFICER)]", ""), "annotation list"),
            ("annotation list with the verb", {"new": 'class AddedResource {\n    @[GET RolesAllowed(LEGAL_OFFICER)]\n'
                '    fun added(): String = ""\n}\n'}, "annotation list"),
            ("shared endpoint interface", {"new": 'class AddedResource : ReconciliationSummaryContract {\n}\n'}, "without @Authorize"),
            ("allowed exception turned into a write", {mcp: ("    @GET\n", "    @POST\n")}, "without @Authorize"),
            ("allowed exception opened to a legal role", {mcp: ("    @GET\n", "    @GET\n    @RolesAllowed(\"ROLE_LEGAL_OFFICER\")\n")},
             "served to ROLE_LEGAL_OFFICER without @Authorize"),
            ("allowed exception gone", {reconciliation: ("    ReconciliationSummaryContract {", "    Any() {")}, "but 0 exist"),
            ("allowed exception, class annotation removed", {mcp: ("@Authenticated\n", "")}, "it is not @Authenticated"),
            ("allowed exception, open to all", {mcp: ("@Authenticated\n", "@PermitAll\n")}, "it is not @Authenticated"),
            ("allowed exception, token check removed", {mcp: ("val binding = requireBinding(account)", "// requireBinding(account)")},
             "its token check is gone"),
            ("allowed exception, token check only in another function", {mcp: (
                "        val account = requireEnabledAccount(accountId)\n        val binding = requireBinding(account)\n",
                "        val account = requireEnabledAccount(accountId)\n        val binding = anyone(account)\n    }\n\n"
                "    private fun other(account: UUID) {\n        val binding = requireBinding(account)\n")}, "its token check is gone"),
            ("allowed exception written for a legal role", {"exempt": Exempt("x", roles=frozenset({"ROLE_LEGAL_OFFICER"})),
                mcp: ("    @GET\n", '    @GET\n    @RolesAllowed("ROLE_LEGAL_OFFICER")\n')}, "served to ROLE_LEGAL_OFFICER without @Authorize"),
            ("allowed exception, token check hollowed out", {mcp: ("McpBalanceReadIdentity.resolve(", "anyone(")},
             "its token check is gone"),
            ("allowed exception, another role", {mcp: ("    @GET\n", '    @GET\n    @RolesAllowed("ROLE_API")\n')}, "its roles are ROLE_API"),
            ("allowed exception, shared roles removed", {contract: ("    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.ADMIN, Roles.COMPLIANCE)\n", "")},
             "its roles are gone"),
            ("allowed exception, shared role added", {contract: ("@RolesAllowed(Roles.API,", "@RolesAllowed(Roles.OPERATOR, Roles.API,")},
             "its NO_POLICY entry no longer holds"),
            ("allowed exception, second function of that name", {mcp: ("    @GET\n", '    @GET\n    @Path("/all")\n    suspend fun read(): Response '
                '{\n        requireBinding(account)\n    }\n\n    @GET\n')}, "but 2 exist"),
            ("allowed exception, second function in the shared interface", {contract: ("interface ReconciliationSummaryContract {\n",
                'interface ReconciliationSummaryContract {\n    @GET\n    @Path("/all")\n    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.ADMIN, '
                'Roles.COMPLIANCE)\n    fun reconciliationSummary(): String\n')}, "but 2 exist"),
            # Shapes the reader refuses.
            ("aliased @Authorize", {"new": 'import com.openbank.libs.authz.Authorize as Guard\n' + resource(
                '@Guard(action = "legal.case.added")')["new"]}, "an alias of an annotation"),
            ("aliased verb", {"new": 'import jakarta.ws.rs.GET as Fetch\nclass AddedResource {\n    @Fetch\n    fun added() = ""\n}\n'},
             "an alias of an annotation"),
            ("aliased verb in backticks", {"new": 'import jakarta.ws.rs.`GET` as Fetch\n'}, "an alias of an annotation"),
            ("annotation in backticks", {"new": 'class AddedResource {\n    @`GET`\n    fun added() = ""\n}\n'}, "in backticks"),
            ("type alias", {"new": "typealias Guard = com.openbank.libs.authz.Authorize\n"}, "an alias of an annotation"),
            ("custom verb annotation", {"new": '@HttpMethod("PURGE")\nannotation class Purge\n'}, "custom HTTP method"),
            ("custom verb from elsewhere", {"new": 'class AddedResource {\n    @Purge\n    @Path("/x")\n    fun added() = ""\n}\n'},
             "0 HTTP methods"),
            ("sidecar client used directly", {"new": "class X(private val pdp: OpaSidecarPolicyDecisionPoint)\n"}, "PolicyDecisionPoint"),
            ("policy query built in code", {"new": 'fun ask() = AuthzQuery(action = "legal.case.added")\n'}, "PolicyDecisionPoint"),
            ("alias of a shared endpoint interface", {"new": 'import com.openbank.libs.analytics.ReconciliationSummaryContract as Summary\n'
                'class AddedResource : Summary {\n}\n'}, "an alias of the shared endpoint interface"),
            ("type alias of a shared endpoint interface", {"new": 'typealias Summary = com.openbank.libs.analytics.ReconciliationSummaryContract\n'},
             "an alias of the shared endpoint interface"),
            ("custom verb from elsewhere, no path", {"new": '@Path("/x")\nclass AddedResource {\n    @Purge\n    fun added() = ""\n}\n'},
             "@Purge on a resource function"),
            ("custom verb in a shared library", {"lib": '@HttpMethod("PURGE")\nannotation class Purge\n'}, "custom HTTP method"),
            ("aliased verb in a shared library", {"lib": 'import jakarta.ws.rs.GET as Fetch\n'}, "an alias of an annotation"),
            ("Router by full name", {"new": "fun f(@Observes r: io.vertx.ext.web.Router) = r.get()\n"}, "a route outside JAX-RS"),
            ("Router by wildcard import", {"new": "import io.vertx.ext.web.*\nfun f(@Observes r: Router) = r.get()\n"}, "a route outside JAX-RS"),
            ("Mutiny Route by full name", {"new": "fun f(r: io.vertx.mutiny.ext.web.Route) = r\n"}, "a route outside JAX-RS"),
            ("Quarkus @Route by full name", {"new": 'class X {\n    @io.quarkus.vertx.web.Route(path = "/x")\n    fun f() = ""\n}\n'},
             "a route outside JAX-RS"),
            ("management route", {"new": "import io.quarkus.vertx.http.*\nfun f(@Observes m: ManagementInterface) = m.router().get()\n"},
             "a route outside JAX-RS"),
            ("HTTP server of its own", {"new": "fun f(v: Vertx) = v.createHttpServer()\n"}, "a route outside JAX-RS"),
            ("request context only", {"new": "import io.vertx.ext.web.RoutingContext\nfun f(c: RoutingContext) = c.request()\n"}, None),
            ("route outside JAX-RS", {"new": "import io.quarkus.vertx.web.Route\n"}, "a route outside JAX-RS"),
            ("no @Authorize, legal role", resource('@Produces("text/plain")'), "without @Authorize"),
            ("no @Authorize, role on the method", resource("@RolesAllowed(LEGAL_OFFICER)", ""), "without @Authorize"),
            ("action is a constant", resource("@Authorize(action = ADDED)"), "without a literal action"),
            ("action is a template", resource('@Authorize(action = "legal.${X}")'), "without a literal action"),
            ("unknown role constant", resource('@Authorize(action = "legal.case.browse")', "@RolesAllowed(SOMEONE)\n"), "does not resolve"),
            ("direct policy call", {"new": "class X(private val pdp: PolicyDecisionPoint)\n"}, "PolicyDecisionPoint"),
            ("bound to a property", {"new": '@Authorize(action = "legal.case.added")\nval x = 1\n'}, "not followed by a function"),
            ("entry removed", {RULES: ("    - legal.reply.approve ", "    # legal.reply.approve ")}, "legal.reply.approve: not classified"),
            ("entry removed from read", {RULES: ("    - legal.restriction.inspect\n", "")}, "legal.restriction.inspect: not classified"),
            ("listed twice", {RULES: ("  write_actions:\n", "  write_actions:\n    - legal.case.inspect\n")}, "listed more than once"),
            ("stale entry", {RULES: ("  write_actions:\n", "  write_actions:\n    - legal.case.gone\n")}, "no endpoint serves it"),
            ("invalid name", {RULES: ("  write_actions:\n", "  write_actions:\n    - legal.Case.gone\n")}, "invalid action name"),
            ("write listed as read", {RULES: ("  read_actions:\n", "  read_actions:\n    - balance.approval.decide\n")}, "a READ action served by PATCH"),
            ("read listed as write", {RULES: ("  write_actions:\n", "  write_actions:\n    - account.search\n")}, "a WRITE action that only reads"),
            ("lifecycle listed", {RULES: ("  write_actions:\n", "  write_actions:\n    - legal.admin-elevation.end\n")}, "must not be listed"),
            ("list missing", {RULES: ("  write_actions:\n", "  other_actions:\n")}, "write_actions is not a filled list"),
            ("manifest missing", {RULES: ("    - openbank-infra/gitops/components/balances/balance-service.yaml\n", "")}, "differ from"),
            ("restricted re-opens an erasure", {RULES: [
                ("  excluded_actions:\n", "  excluded_actions:\n    - legal.reply.withdraw\n"), ("    - legal.reply.withdraw\n    - legal.reply.requeue", "    - legal.reply.requeue"),
                ("    read_actions:\n", "    read_actions:\n      - legal.reply.withdraw\n")]}, "only an action named `.read`"),
            ("restricted re-opens the real erasure", {
                RULES: [("    read_actions:\n", "    read_actions:\n      - account.protected.client-document-erase\n")],
            }, "account.protected.client-document-erase: the restricted scope may re-open only an action named `.read`"),
            ("restricted erasure named as a read", {
                "new": resource('@Authorize(action = "legal.made-up.read")')["new"].replace("@GET", "@DELETE"), RULES: [
                ("  excluded_actions:\n", "  excluded_actions:\n    - legal.made-up.read\n"),
                ("    read_actions:\n", "    read_actions:\n      - legal.made-up.read\n")]}, "re-open reads only, but DELETE serves it"),
            ("restricted read served by OPTIONS", {
                "new": resource('@Authorize(action = "legal.made-up.read")')["new"].replace("@GET", "@OPTIONS"), RULES: [
                ("  excluded_actions:\n", "  excluded_actions:\n    - legal.made-up.read\n"),
                ("    read_actions:\n", "    read_actions:\n      - legal.made-up.read\n")]}, "re-open reads only, but OPTIONS serves it"),
            ("restricted entry twice", {RULES: [("    read_actions:\n", "    read_actions:\n      - legal.court-notification.unmatched.read\n")]},
             "listed more than once in restricted.read_actions"),
            ("restricted entry not a string", {RULES: [("    read_actions:\n", "    read_actions:\n      - 7\n")]}, "invalid action name 7; it would void the list"),
            ("restricted keys not strings", {RULES: [("    read_actions:\n", "    7: x\n    other: x\n    read_actions:\n")]}, "unknown key 7, other"),
            ("restricted entry not excluded", {RULES: [("    read_actions:\n", "    read_actions:\n      - account.protected.read\n")]}, "not only in excluded_actions"),
            ("restricted entry stale", {RULES: [("    read_actions:\n", "    read_actions:\n      - legal.gone.read\n")]}, "restricted.read_actions, but no endpoint"),
            ("restricted entry invalid", {RULES: [("    read_actions:\n", "    read_actions:\n      - legal.Gone.read\n")]}, "it would void the list"),
            ("restricted write list", {RULES: [("    read_actions:\n", "    write_actions:\n      - legal.reply.withdraw\n    read_actions:\n")]}, "unknown key write_actions"),
            ("restricted list missing", {RULES: [("    read_actions:\n", "    other:\n")]}, "restricted.read_actions is not a filled list"),
            ("policy pattern changed", {REST: ("a-zA-Z0-9-]*(", "a-z0-9-]*(")}, "differs from the pattern"),
        ]
        if use_opa:
            cases += [
                ("granted by policy only", {**resource('@Authorize(action = "legal.case.added")', '@RolesAllowed("ROLE_API")\n'),
                    ext: ('	"legal.case.create": legal_case_write_roles,\n',
                          '	"legal.case.create": legal_case_write_roles,\n	"legal.case.added": legal_case_write_roles,\n')},
                 "legal.case.added: not classified as read, write or excluded (policy allows"),
                ("granted by policy, no endpoint", {ext: ('	"legal.case.create": legal_case_write_roles,\n',
                    '	"legal.case.create": legal_case_write_roles,\n	"legal.case.gone": legal_case_write_roles,\n')},
                 "notice: legal.case.gone: the policy grants it"),
                ("machine route opened to people", {ext: ('	not admin_elevation_verifier\n', '	not admin_elevation_verifier\n	false\n'),
                    "append": (ext, '\nallowed_reasons contains "opened" if input.action == "legal.admin-elevation.use.record"\n')},
                 "MACHINE_ONLY, but the policy allows"),
            ]
        bad, entries = 0, dict(NO_POLICY)
        for name, edits, expected in cases:
            undo = {}
            for rel, change in edits.items():
                if rel == "exempt":
                    NO_POLICY[(mcp, "read")] = change
                    continue
                if rel in ("new", "lib"):
                    rel, text = str(Path(case if rel == "new" else contract).with_name("AddedResource.kt")), change
                elif rel == "append":
                    rel, text = change[0], (base / change[0]).read_text() + change[1]
                else:
                    text = (base / rel).read_text()
                    steps = change if isinstance(change, list) else [change]
                    missing = False
                    for old, new in steps:
                        missing |= old not in text
                        text = text.replace(old, new, 1)
                    if missing:
                        print(f"FAIL {name}: the text to change is not in {rel}")
                        bad += 1
                        continue
                undo.setdefault(rel, (base / rel).read_text() if (base / rel).exists() else None)
                (base / rel).write_text(text)
            notices: list[str] = []
            findings, _ = check(base, use_opa, notices)
            findings += [f"notice: {n}" for n in notices]
            ok = not findings if expected is None else any(expected in f for f in findings)
            bad += not ok
            print(f"{'ok  ' if ok else 'FAIL'} {name}" + ("" if ok else f": expected {expected!r}, got {findings[:3]}"))
            NO_POLICY.update(entries)
            for rel, text in undo.items():
                (base / rel).unlink() if text is None else (base / rel).write_text(text)
    print(f"{len(cases)} cases, {bad} failed" + ("" if use_opa else "; opa is not installed, the policy cases did not run"))
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=".")
    ap.add_argument("--require-opa", action="store_true", help="also ask the real policy; fails without opa")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    root = Path(a.root).resolve()
    if a.require_opa and shutil.which("opa") is None:
        print("::error::--require-opa: opa is not on PATH")
        return 1
    if a.self_test:
        return self_test(root)
    notices: list[str] = []
    findings, count = check(root, a.require_opa, notices)
    gatelib.subjects(count, "endpoints in services that accept admin elevations")
    for n in notices:
        print(f"::notice::{n}")
    for f in findings:
        print(f"::error::{f}")
    if findings:
        print("Decide each action in rules.yaml: admin_elevation (read_actions, write_actions or excluded_actions).")
        return 1
    print(f"{count} endpoints read, every action an elevatable role may call is classified"
          + (" (policy asked too)" if a.require_opa else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
