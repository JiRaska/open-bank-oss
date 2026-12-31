#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every topic a service reads or writes must be covered by its own KafkaUser ACLs.

Why this exists
---------------
`check-kafka-topics-exist.py` (#2598) closed one half of a two-list problem: a service must not
name a topic that does not exist. This closes the other half — a service must not name a topic
its Kafka principal is not allowed to touch.

The two lists live in different trees and were kept in step by hand:

    openbank-<svc>/src/main/resources/application.yaml   mp.messaging.{incoming,outgoing}.*.topic(s)
    openbank-infra/gitops/**/KafkaUser                   spec.authorization.acls

`analytics-sink` is the proof that hand-keeping does not hold. #2629 corrected its SUBSCRIPTION
from the never-existing `openbank.account.events` / `openbank.transaction.events` to the real
`openbank.accounts.account.created` / `openbank.transactions.transaction.initiated` — and left the
ACL list on the dead names. So after the fix the sink was subscribed to the right topics with no
Read on either of them (#2598).

The broker runs `allow.everyone.if.no.acl.found=false`, and a denial here is as quiet as the
missing topic was: the consumer retries, the pod stays ready, the group stays joined, lag reads
zero, and every dashboard agrees the topic simply has no traffic.

WHAT IT CHECKS
--------------
For each `openbank-*/src/main/resources/application.yaml` (+ the image's application.properties and
the gitops `<svc>-msg-override` ConfigMap, which is where the deployed group.id lives), per enabled
channel: every literal incoming topic needs topic `Read` and its consumer group `Read`; every
outgoing topic needs `Write`; a `failure-strategy: dead-letter-queue` channel needs `Write` on its
DLQ topic (explicit, else SmallRye's implicit `dead-letter-topic-<channel>`) AND a KafkaTopic CR for
it. Grants come from the KafkaUser named after the service; `patternType: prefix` is honoured.

A topic chosen IN CODE needs `Write` too: `OutgoingKafkaRecordMetadata.withTopic(..)` overrides the
channel's topic, so application.yaml never names it. account-service routed `AccountStatusChanged`
that way with no grant, and this check was green because it read configuration only. A string literal
or a same-module `const val` is resolved; any other argument is a finding until it is declared in
DECLARED_DYNAMIC_TOPICS, so an unreadable topic is never reported as covered.

`--deployed` reads the service config AT THE SANDBOX IMAGE PIN instead of HEAD. The HEAD scan
cannot see the 2026-12-01 incident class: #13158 removed a consumer and its ACL in one commit, the
ACL removal deployed, and a deploy hold kept the old image — so HEAD was consistent and the cluster
was not (#17778). An unreadable pinned commit is reported UNKNOWN, never clean.

WHAT IT DELIBERATELY DOES NOT CHECK
-----------------------------------
Topics chosen in code by anything other than `withTopic(..)`, code topics of the DEPLOYED image
(`--deployed` reads channel config only), and services with no KafkaUser at all — reported as `no KafkaUser` notices
rather than failures, because "this service does not use the mTLS listener" is a legitimate state
and this check cannot tell it apart from a missing user.

Usage:  check-kafka-acl-coverage.py [--enforce] [--selftest]
Advisory by default (prints ::warning, exits 0) per the repo convention; --enforce fails the build.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import subprocess
import sys

import yaml

import gatelib

REPO = pathlib.Path(__file__).resolve().parents[2]
GITOPS = REPO / "openbank-infra" / "gitops"

# Coverage gaps that exist TODAY and are not fixed by this change, each with the reason it is a
# separate piece of work. The list may only SHRINK: an entry that is no longer a gap is itself
# reported, so a temporary exception cannot quietly become permanent (same idiom as the pact
# gate's KNOWN_UNCOVERED and scheduled_methods' allowlists).
#
# These were found by this check on its first run and are NOT drive-by-fixable: granting a
# principal a new topic permission is a live-broker change whose blast radius wants its own
# review, and several of them may instead mean the service publishes over a different principal.
# Tracked in #2598's follow-up.
KNOWN_GAPS: dict[str, str] = {
    # Dormant channel (enabled: ${DOMESTIC_DELEGATED_SPEND_CONSUMER_ENABLED:false}) with no group.id
    # until its activation PR; its connector-default group needs a group Read ACL before it is enabled.
    "openbank-domestic-payment#group:openbank-domestic-payment#Read":
        "dormant delegated-spend consumer; activation PR must add the group ACL",
}
# Was EMPTY after #3271's follow-up, and that is the point. All twelve original entries were granted in #3271's follow-up.
#
# They were baselined rather than fixed because a grant is a live-broker change and it was not
# settled from the repo alone whether a service publishes under a different principal. Both halves
# have since been answered with evidence: every workload mounts `<service>-kafka-keystore`, whose
# ExternalSecret extracts the KafkaUser of the same name, so the name-based match this check makes
# is exact; and `components/kafka/kafka.yaml:118` sets
# `allow.everyone.if.no.acl.found: "false"`, so a topic with no ACL is denied, not open.
#
# What that baseline cost: domestic-payment's own event topic had no Write grant and 13 outbox
# rows went DEAD before anyone looked (#3271). "Declared debt" and "measured incident" were the
# same fact the whole time — the entry just made it easy not to check.
#
# An entry added here needs a reason, and the check fails on a stale declaration in BOTH
# directions, so a new gap cannot quietly become permanent.


# `withTopic(<expression>)` call sites whose topic is not readable at the call, as
# "<repo path>#<argument>", each with what covers the topics instead. A stale entry fails the check.
DECLARED_DYNAMIC_TOPICS: dict[str, str] = {
    "openbank-audit-service/src/main/kotlin/com/openbank/audit/application/FailureRouting.kt#dlqTopic":
        "every caller passes the DLQ topic of its own channel, and application.yaml declares each of "
        "those as dead-letter-queue.topic, which already requires Write",
}


def _walk(node: object, path: list[str], out: list[tuple[list[str], object]]) -> None:
    if isinstance(node, dict):
        for key, value in node.items():
            _walk(value, path + [str(key)], out)
    elif isinstance(node, list):
        for value in node:
            _walk(value, path, out)
    else:
        out.append((path, node))


def _props(text: str) -> dict[str, str]:
    """`key=value` lines of a msg-override `override.properties` block."""
    out: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if line and not line.startswith(("#", "!")) and "=" in line:
            key, _, value = line.partition("=")
            out[key.strip()] = value.strip()
    return out


def msg_overrides() -> dict[str, dict[str, str]]:
    """{workload: {property: value}} from every `<workload>-msg-override` ConfigMap.

    These ConfigMaps (config_ordinal=500) are where the DEPLOYED group.id / topic / DLQ topic come
    from, because SmallRye's YAML source quotes dotted leaf keys and so ignores `group.id: x` written
    in application.yaml (#2945). Reading only application.yaml would check a value the pod never uses.
    """
    out: dict[str, dict[str, str]] = {}
    for path in gatelib.rglob(GITOPS, "*.yaml"):
        try:
            docs = gatelib.load_yaml_all(path)
        except (yaml.YAMLError, UnicodeDecodeError):
            continue
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") != "ConfigMap":
                continue
            name = str((doc.get("metadata") or {}).get("name") or "")
            text = ((doc.get("data") or {}).get("override.properties")) or ""
            if name.endswith("-msg-override") and text:
                out.setdefault(name.removesuffix("-msg-override"), {}).update(_props(text))
    return out


RETRY_GROUP_PREFIX = "kafka-delayed-retry-topic-"


def _literal(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    value = value.strip().strip("\"'")
    if not value or "$" in value or "{" in value:
        return None
    return value


def requirements(doc: object, overrides: dict[str, str] | None = None) -> set[tuple[str, str, str]]:
    """{(resource-type, name, operation)} one service needs from its KafkaUser.

    Derived per CHANNEL, not per leaf, because three of the four requirements are only visible at
    channel level:

    * every incoming topic needs topic Read and its consumer GROUP needs group Read — the group is
      the msg-override `group.id`, else a nested `group: {id: ..}`, else the connector default,
      `quarkus.application.name` (a dotted `group.id:` YAML key is inert, #2945);
    * every outgoing topic needs Write;
    * an incoming channel with `failure-strategy: dead-letter-queue` needs Write on its DLQ topic —
      the explicit one, else SmallRye's IMPLICIT `dead-letter-topic-<channel>`. The DLQ is
      write-only from this side: the connector parks into it with its own producer (#5751).

    Topic scope is every literal name, not only `openbank.*`: transaction-service's
    `payment.scheme-accepted` consumer sat outside that prefix, which is exactly the consumer that
    went on reading an ACL-less topic for six weeks.
    """
    overrides = overrides or {}
    out: set[tuple[str, str, str]] = set()
    if not isinstance(doc, dict):
        return out
    app = (((doc.get("quarkus") or {}).get("application") or {}).get("name")) if isinstance(doc.get("quarkus"), dict) else None
    messaging = ((doc.get("mp") or {}).get("messaging") or {}) if isinstance(doc.get("mp"), dict) else {}
    if not isinstance(messaging, dict):
        return out
    for direction in ("incoming", "outgoing"):
        channels = messaging.get(direction) or {}
        if not isinstance(channels, dict):
            continue
        for channel, cfg in channels.items():
            if not isinstance(cfg, dict):
                continue
            prefix = f"mp.messaging.{direction}.{channel}."

            def get(key: str, nested: object = None, prefix: str = prefix) -> object:
                return overrides.get(prefix + key, nested)

            # `enabled` is deliberately NOT consulted: a channel that is default-off in YAML
            # (`${X_KAFKA_ENABLED:false}`) is switched on by the Deployment's env, which this file
            # cannot see. Fail closed — an ACL for a dormant channel is harmless, a missing one is
            # the silent-denial incident class.
            raw = get("topic", cfg.get("topic")) or get("topics", cfg.get("topics"))
            pattern = raw is None and get("pattern", cfg.get("pattern")) not in (None, False, "false")
            if raw is None and not pattern:
                raw = channel                         # SmallRye default: topic == channel name
            # A regex subscription or an env-expression topic is not decidable here, but the group,
            # DLQ and retry requirements below do not depend on the topic name, so they still apply.
            topics = [t for t in (_literal(x) for x in str(raw or "").split(",")) if t]
            op = "Read" if direction == "incoming" else "Write"
            out.update(("topic", t, op) for t in topics)
            if direction != "incoming":
                continue
            nested_group = cfg.get("group", {}).get("id") if isinstance(cfg.get("group"), dict) else None
            group = _literal(get("group.id", nested_group)) or _literal(app)
            if group:
                out.add(("group", group, "Read"))
            strategy = str(get("failure-strategy", cfg.get("failure-strategy")))
            dlq_cfg = cfg.get("dead-letter-queue")
            nested_dlq = dlq_cfg.get("topic") if isinstance(dlq_cfg, dict) else None
            explicit_dlq = _literal(get("dead-letter-queue.topic", nested_dlq))
            # An explicit dead-letter-queue.topic is a Write requirement whatever the strategy (it is
            # the terminal sink of delayed-retry too); only the IMPLICIT name needs the strategy.
            if explicit_dlq or strategy == "dead-letter-queue":
                dlq = explicit_dlq or f"dead-letter-topic-{channel}"
                out.add(("topic", dlq, "Write"))
                out.add(("dlq", dlq, "KafkaTopic"))
            if strategy == "delayed-retry-topic":
                # The strategy PRODUCES a failed record to a retry topic and CONSUMES it back after
                # the delay: Read+Write on every listed retry topic. Its consumer runs in its OWN
                # group, `kafka-delayed-retry-topic-<channel group.id>` (SmallRye 4.37), unless
                # `delayed-retry-topic.consumer.group.id` says otherwise; that group needs its own Read.
                retry_cfg = cfg.get("delayed-retry-topic")
                retry_cfg = retry_cfg if isinstance(retry_cfg, dict) else {}
                raw_retry = get("delayed-retry-topic.topics", retry_cfg.get("topics"))
                for t in (_literal(x) for x in str(raw_retry or "").split(",")):
                    if t:
                        out.add(("topic", t, "Read"))
                        out.add(("topic", t, "Write"))
                consumer = retry_cfg.get("consumer")
                nested_rg = (consumer.get("group") or {}).get("id") if isinstance(consumer, dict) and isinstance(
                    consumer.get("group"), dict) else None
                retry_group = _literal(get("delayed-retry-topic.consumer.group.id", nested_rg)) or (
                    RETRY_GROUP_PREFIX + group if group else None)
                if retry_group:
                    out.add(("group", retry_group, "Read"))
    return out


_KT_TOKEN = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\[^\n]+?|[^\'\\\n])\'|//[^\n]*|/\*')
_KT_COMMENT_EDGE = re.compile(r"/\*|\*/")
_CONST = re.compile(r'\bconst\s+val\s+(\w+)\s*(?::\s*String\s*)?=\s*"([^"$\\\n]*)"')
_WITH_TOPIC = re.compile(r"\bwithTopic\s*\(")
_TOPIC_ARG = re.compile(r'\s*(?:"([^"$\\\n]+)"|([\w.]+))\s*,?\s*\)')


def strip_kt_comments(src: str) -> str:
    """Drop `//` and (nesting) `/* */` comments, leaving string and char literals intact."""
    out: list[str] = []
    pos = 0
    while m := _KT_TOKEN.search(src, pos):
        out.append(src[pos:m.start()])
        pos = m.end()
        if m.group()[0] in "\"'":
            out.append(m.group())
        elif m.group() == "/*":
            depth = 1
            while depth and (edge := _KT_COMMENT_EDGE.search(src, pos)):
                depth += 1 if edge.group() == "/*" else -1
                pos = edge.end()
            if depth:
                pos = len(src)
            out.append(" ")
    out.append(src[pos:])
    return "".join(out)


def code_topics(sources: dict[str, str]) -> tuple[set[str], set[str]]:
    """(topics, unresolved "<path>#<argument>") of every `withTopic(..)` in one module's sources."""
    if not any("withTopic" in text for text in sources.values()):
        return set(), set()
    stripped = {path: strip_kt_comments(text) for path, text in sources.items()}
    consts: dict[str, set[str]] = {}
    for text in stripped.values():
        for name, value in _CONST.findall(text):
            consts.setdefault(name, set()).add(value)
    topics: set[str] = set()
    unresolved: set[str] = set()
    for path, text in stripped.items():
        for call in _WITH_TOPIC.finditer(text):
            arg = _TOPIC_ARG.match(text, call.end())
            if arg and arg.group(1):
                topics.add(arg.group(1))
                continue
            # A constant name declared twice with different values is not decidable by name.
            values = consts.get(arg.group(2).rsplit(".", 1)[-1], set()) if arg else set()
            if len(values) == 1:
                topics |= values
            else:
                shown = arg.group(2) if arg else text[call.end():].split("\n", 1)[0].strip()
                unresolved.add(f"{path}#{shown}")
    return topics, unresolved


def _no_principal(module: pathlib.Path) -> bool:
    """True for a library: openbank-libs-runtime carries an application.yaml but never runs itself."""
    return (module.name.startswith("openbank-libs")
            or not (module / "src/main/resources/application.yaml").is_file())


def module_sources(module: pathlib.Path) -> dict[str, str]:
    """{repo path: text} of a module's production Kotlin/Java."""
    main_dir = module / "src" / "main"
    return {str(p.relative_to(REPO)): p.read_text(encoding="utf-8")
            for ext in ("*.kt", "*.java") for p in gatelib.rglob(main_dir, ext)}


def required(app_yaml: pathlib.Path, overrides: dict[str, str] | None = None) -> set[tuple[str, str, str]]:
    try:
        doc = gatelib.load_yaml(app_yaml)
    except yaml.YAMLError:
        return set()
    return requirements(doc, overrides)


def kafka_topics() -> set[str]:
    """Every topic name a KafkaTopic CR declares (spec.topicName, else metadata.name)."""
    names: set[str] = set()
    for path in gatelib.rglob(GITOPS, "*.yaml"):
        try:
            docs = gatelib.load_yaml_all(path)
        except (yaml.YAMLError, UnicodeDecodeError):
            continue
        for doc in docs:
            if isinstance(doc, dict) and doc.get("kind") == "KafkaTopic":
                name = (doc.get("spec") or {}).get("topicName") or (doc.get("metadata") or {}).get("name")
                if name:
                    names.add(str(name))
    return names


def kafka_users() -> dict[str, list[tuple[str, str, set[str]]]]:
    """{user: [("topic:<name>"|"group:<name>", patternType, {operations})]} across every KafkaUser CR."""
    users: dict[str, list[tuple[str, str, set[str]]]] = {}
    for path in gatelib.rglob(GITOPS, "*.yaml"):
        try:
            docs = gatelib.load_yaml_all(path)
        except (yaml.YAMLError, UnicodeDecodeError):
            continue
        for doc in docs:
            if not isinstance(doc, dict) or doc.get("kind") != "KafkaUser":
                continue
            name = (doc.get("metadata") or {}).get("name")
            if not name:
                continue
            acls = ((doc.get("spec") or {}).get("authorization") or {}).get("acls") or []
            for acl in acls:
                if not isinstance(acl, dict):
                    continue
                resource = acl.get("resource") or {}
                if resource.get("type") not in ("topic", "group") or not resource.get("name"):
                    continue
                users.setdefault(name, []).append(
                    (f"{resource['type']}:{resource['name']}", resource.get("patternType", "literal"),
                     set(acl.get("operations") or [])),
                )
    return users


def covers(topic: str, operation: str, rules: list[tuple[str, str, set[str]]]) -> bool:
    for name, pattern, operations in rules:
        matched = topic.startswith(name) if pattern == "prefix" else topic == name
        if matched and operation in operations:
            return True
    return False


PIN = re.compile(r"image:\s*\S*/openbank-([a-z0-9-]+):sandbox-([0-9a-f]{7,40})")


def deployed_pins() -> dict[str, str]:
    """{openbank-<svc>: source sha} from the sandbox image pins under gitops."""
    pins: dict[str, str] = {}
    for path in gatelib.rglob(GITOPS, "*.yaml"):
        try:
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
        for svc, sha in PIN.findall(text):
            pins[f"openbank-{svc}"] = sha
    return pins


def show_at(sha: str, rel: str) -> str | None:
    """`git show <sha>:<rel>`, fetching the one commit if the clone is shallow. None = unknowable."""
    def show() -> subprocess.CompletedProcess:
        return subprocess.run(["git", "-C", str(REPO), "show", f"{sha}:{rel}"],
                              text=True, capture_output=True, check=False)
    got = show()
    if got.returncode != 0:
        full = subprocess.run(["git", "-C", str(REPO), "rev-parse", "--verify", "-q", f"{sha}^{{commit}}"],
                              text=True, capture_output=True, check=False)
        if full.returncode != 0:
            subprocess.run(["git", "-C", str(REPO), "fetch", "-q", "--depth=1", "origin", sha],
                           capture_output=True, check=False)
        got = show()
    return got.stdout if got.returncode == 0 else None


def _user_for(service: str, users: dict) -> list[str]:
    short = service.removeprefix("openbank-")
    return [u for u in users if u in (short, short.removesuffix("-service"))]


def evaluate(wanted: set[tuple[str, str, str]], rules: list[tuple[str, str, set[str]]],
             topics: set[str]) -> list[tuple[str, str, str]]:
    """The subset of `wanted` neither the KafkaUser nor the KafkaTopic inventory satisfies."""
    missing = []
    for kind, name, op in sorted(wanted):
        if kind == "dlq":
            if name not in topics:
                missing.append((kind, name, op))
        elif not covers(f"{kind}:{name}", op, rules):
            missing.append((kind, name, op))
    return missing


def selftest() -> int:
    """Feed the check inputs it MUST flag and inputs it must NOT.

    Once the fleet is clean the flagging branch never executes again, and a gate that has only
    ever passed is unfalsified — so this runs on every CI invocation.
    """
    rules = [
        ("topic:openbank.party.events", "literal", {"Read", "Describe"}),
        ("topic:openbank.payments.swift.", "prefix", {"Write", "Describe"}),
        ("group:openbank-demo", "literal", {"Read"}),
    ]
    cases = [
        ("topic:openbank.party.events", "Read", True),
        ("topic:openbank.party.events", "Write", False),        # right topic, wrong operation
        ("topic:openbank.parties.events", "Read", False),        # the #2598 shape: near-miss name
        ("topic:openbank.payments.swift.event", "Write", True),  # prefix rule
        ("topic:openbank.payments.swift.event", "Read", False),
        ("group:openbank-demo", "Read", True),
        ("group:openbank-demo-cg", "Read", False),
        ("topic:openbank-demo", "Read", False),                  # a group grant is not a topic grant
    ]
    for resource, operation, expected in cases:
        if covers(resource, operation, rules) != expected:
            verb = "missed" if expected else "wrongly flagged"
            print(f"selftest FAIL: {verb} {resource!r} {operation}")
            return 1
    if not kafka_users():
        print("selftest FAIL: no KafkaUser CRs found — the scan itself is broken.")
        return 1

    fixture = yaml.safe_load(
        "quarkus:\n"
        "  application:\n"
        "    name: openbank-demo\n"
        "mp:\n"
        "  messaging:\n"
        "    incoming:\n"
        "      party-events-in:\n"
        "        topic: openbank.party.events\n"
        "        failure-strategy: dead-letter-queue\n"
        "        dead-letter-queue:\n"
        "          topic: openbank.dlq.demo.party-events-in\n"
        "      payment-scheme-accepted:\n"            # the 2026-12 incident shape
        "        topic: payment.scheme-accepted\n"     # outside openbank.* — formerly unchecked
        "        group.id: inert-dotted-key\n"         # inert in YAML (#2945)
        "        failure-strategy: dead-letter-queue\n" # no topic -> implicit DLQ name
        "      off-in:\n"
        "        enabled: ${OFF_IN_ENABLED:false}\n"                  # env-enabled at deploy time
        "        topic: openbank.dormant\n"
        "      plain-dlq-in:\n"
        "        topic: openbank.plain\n"
        "        dead-letter-queue:\n"
        "          topic: openbank.dlq.demo.plain\n"
        "    outgoing:\n"
        "      demo-events-out:\n"
        "        topic: openbank.demo.events\n",
    )
    # Overrides are keyed per channel; a `get` bound to the wrong channel's prefix would move
    # demo-party onto payment-scheme-accepted (or drop it), and the expected set below differs.
    overrides = {"mp.messaging.incoming.party-events-in.group.id": "demo-party"}
    got = requirements(fixture, overrides)
    expected = {
        ("topic", "openbank.party.events", "Read"),
        ("group", "demo-party", "Read"),                         # msg-override wins
        ("topic", "openbank.dlq.demo.party-events-in", "Write"),
        ("dlq", "openbank.dlq.demo.party-events-in", "KafkaTopic"),
        ("topic", "payment.scheme-accepted", "Read"),
        ("group", "openbank-demo", "Read"),                      # connector default
        ("topic", "dead-letter-topic-payment-scheme-accepted", "Write"),
        ("dlq", "dead-letter-topic-payment-scheme-accepted", "KafkaTopic"),
        ("topic", "openbank.demo.events", "Write"),
        ("topic", "openbank.dormant", "Read"),                   # default-off channel still required
        ("topic", "openbank.plain", "Read"),
        ("topic", "openbank.dlq.demo.plain", "Write"),           # explicit DLQ topic, any strategy
        ("dlq", "openbank.dlq.demo.plain", "KafkaTopic"),
    }
    if got != expected:
        print(f"selftest FAIL: derived {sorted(got ^ expected)} differs from expected")
        return 1
    retry_fixture = yaml.safe_load(
        "mp:\n  messaging:\n    incoming:\n      x-in:\n        topic: openbank.x.events\n"
        "        group:\n          id: demo-x\n"
        "        failure-strategy: delayed-retry-topic\n        delayed-retry-topic:\n"
        "          topics: openbank.retry.demo.x-in_retry_1000\n"
        "        dead-letter-queue:\n          topic: openbank.dlq.demo.x-in\n",
    )
    rgot = requirements(retry_fixture)
    for need in [("topic", "openbank.retry.demo.x-in_retry_1000", "Read"),
                 ("topic", "openbank.retry.demo.x-in_retry_1000", "Write"),
                 ("group", "kafka-delayed-retry-topic-demo-x", "Read"),
                 ("topic", "openbank.dlq.demo.x-in", "Write")]:
        if need not in rgot:
            print(f"selftest FAIL: delayed-retry channel does not require {need} (got {sorted(rgot)})")
            return 1
    retry_rules = [("topic:openbank.retry.demo.", "prefix", {"Read", "Write"}), ("group:demo-x", "literal", {"Read"})]
    if covers("group:kafka-delayed-retry-topic-demo-x", "Read", retry_rules):
        print("selftest FAIL: the channel's own group ACL was accepted for the retry consumer's group")
        return 1
    if covers("group:kafka-delayed-retry-topic-demo-x", "Read",
              retry_rules + [("group:kafka-delayed-retry-topic-other", "prefix", {"Read"})]):
        print("selftest FAIL: a retry group ACL for a DIFFERENT group was accepted")
        return 1
    if not covers("group:kafka-delayed-retry-topic-demo-x", "Read",
                  retry_rules + [("group:kafka-delayed-retry-topic-demo", "prefix", {"Read"})]):
        print("selftest FAIL: a covering retry-consumer group prefix ACL was not accepted")
        return 1

    # Negative case end to end: a KafkaUser holding only the outgoing grant must be flagged on
    # every consumer requirement, and the DLQ with no KafkaTopic CR must be flagged too.
    only_write = [("topic:openbank.demo.events", "literal", {"Write"})]
    missing = evaluate(got, only_write, {"openbank.dlq.demo.party-events-in"})
    if len(missing) != len(expected) - 2:
        print(f"selftest FAIL: negative case flagged {len(missing)}, expected {len(expected) - 2}: {missing}")
        return 1
    if evaluate(got, [(f"{k}:{n}", "literal", {o}) for k, n, o in got if k != "dlq"],
                {n for k, n, _ in got if k == "dlq"}):
        print("selftest FAIL: a fully granted service was flagged")
        return 1

    # Topics chosen in code. The first source is the account-service shape this was written for.
    demo = {
        "a/Pub.kt": (
            'if (e.type == "X") { builder.withTopic("openbank.demo.status-changed") }\n'
            'builder.withTopic(\n    Topics.OTHER,\n)\n'
            '// builder.withTopic("openbank.commented.line")\n'
            '/* outer /* nested */ builder.withTopic("openbank.commented.block") */\n'
            'val url = "https://x"; b.withTopic("openbank.demo.after-url")\n'
            # A quote as a char literal must not open a string that hides the call after it.
            "val q = '\"' + \"https://x\"; b.withTopic(\"openbank.demo.after-quote\")\n"),
        "a/Topics.kt": 'object Topics { const val OTHER: String = "openbank.demo.other" }\n',
    }
    want = {"openbank.demo.status-changed", "openbank.demo.other", "openbank.demo.after-url",
            "openbank.demo.after-quote"}
    if code_topics(demo) != (want, set()):
        print(f"selftest FAIL: code topics derived as {code_topics(demo)}, expected {sorted(want)}")
        return 1
    status = {("topic", "openbank.demo.status-changed", "Write")}
    if not evaluate(status, only_write, set()):
        print("selftest FAIL: a topic chosen in code with no Write grant was not flagged")
        return 1
    if evaluate(status, [("topic:openbank.demo.status-changed", "literal", {"Write"})], set()):
        print("selftest FAIL: a granted code topic was flagged")
        return 1
    if not _no_principal(REPO / "openbank-libs-runtime") or _no_principal(REPO / "openbank-account-service"):
        print("selftest FAIL: a library was taken for a service with its own KafkaUser, or the reverse")
        return 1
    dynamic = {"a/P.kt": 'b.withTopic(entry.topic)\nb.withTopic("openbank.$x")\nb.withTopic(if (a) B else C)\nb.withTopic(DUP)\n',
               "a/C1.kt": 'const val DUP = "one"', "a/C2.kt": 'const val DUP = "two"'}
    topics_found, unresolved = code_topics(dynamic)
    if topics_found or len(unresolved) != 4:
        print(f"selftest FAIL: unreadable code topics must be reported, got {topics_found} / {unresolved}")
        return 1

    print(f"selftest OK: {len(cases)} coverage case(s); channel derivation incl. non-openbank topic, "
          f"group fallback, msg-override, implicit DLQ, env-enabled (default-off) channel, strategy-less explicit DLQ; negative case flags "
          f"{len(missing)} of {len(expected) - 2} missing grants.")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--enforce", action="store_true")
    ap.add_argument("--selftest", action="store_true", help="verify the check can fail")
    ap.add_argument("--deployed", action="store_true",
                    help="read each service's application.yaml AT ITS GITOPS IMAGE PIN, not at HEAD")
    args = ap.parse_args()
    if args.selftest:
        return selftest()

    users = kafka_users()
    topics = kafka_topics()
    overrides = msg_overrides()
    pins = deployed_pins() if args.deployed else {}
    findings: list[str] = []
    used_gaps: set[str] = set()
    checked = unknown = services = 0

    # Per module, not per application.yaml: a library module has no principal of its own, so a topic
    # chosen there is reported instead of being skipped with the module.
    in_code: dict[str, set[str]] = {}
    used_dynamic: set[str] = set()
    if not args.deployed:
        for module in gatelib.glob(REPO, "openbank-*"):
            if not (module / "src" / "main").is_dir():
                continue
            named, unresolved = code_topics(module_sources(module))
            if named and _no_principal(module):
                unresolved |= {f"{module.name}#{t}" for t in named}
            in_code[module.name] = named
            for site in sorted(unresolved):
                if site in DECLARED_DYNAMIC_TOPICS:
                    used_dynamic.add(site)
                    continue
                findings.append(
                    f"::error file={site.partition('#')[0]}::withTopic({site.partition('#')[2]}) names a "
                    f"topic this check cannot attribute to a KafkaUser. Use a string literal or a "
                    f"same-module const val in the service, or declare the site in "
                    f"DECLARED_DYNAMIC_TOPICS with what covers it.",
                )

    for app_yaml in gatelib.glob(REPO, "openbank-*/src/main/resources/application.yaml"):
        service = app_yaml.parts[len(REPO.parts)]
        rel = str(app_yaml.relative_to(REPO))
        where = "HEAD"
        if args.deployed:
            sha = pins.get(service)
            if not sha:
                continue                      # not deployed from this tree: nothing runs to deny
            text = show_at(sha, rel)
            if text is None:
                unknown += 1
                print(f"::notice::{service}: deployed source {sha} unreadable — UNKNOWN, not clean.")
                continue
            try:
                doc = yaml.safe_load(text)
            except yaml.YAMLError:
                continue
            where = f"deployed image source {sha}"
        else:
            try:
                doc = gatelib.load_yaml(app_yaml)
            except yaml.YAMLError:
                continue
        # application.properties carries the dotted keys application.yaml cannot (#2945); a
        # msg-override ConfigMap (config_ordinal=500) beats both.
        props_rel = rel.replace("application.yaml", "application.properties")
        if args.deployed:
            props_text = show_at(pins[service], props_rel) or ""
        else:
            props_path = REPO / props_rel
            props_text = props_path.read_text(encoding="utf-8") if props_path.is_file() else ""
        short = service.removeprefix("openbank-")
        ov = {**_props(props_text),
              **(overrides.get(short, {}) or overrides.get(short.removesuffix("-service"), {}))}
        wanted = requirements(doc, ov) | {("topic", t, "Write") for t in in_code.get(service, ())}
        if not wanted:
            continue
        candidates = _user_for(service, users)
        if not candidates:
            print(f"::notice::{service} needs {len(wanted)} Kafka grant(s) but has no KafkaUser — "
                  f"not checkable here (it may not use the mTLS listener).")
            continue
        rules = [rule for user in candidates for rule in users[user]]
        services += 1
        checked += len(wanted)
        for kind, name, op in evaluate(wanted, rules, topics):
            key = f"{service}#{kind}:{name}#{op}"
            if key in KNOWN_GAPS:
                used_gaps.add(key)
                print(f"::notice::known gap {key}: {KNOWN_GAPS[key]}")
                continue
            if kind == "dlq":
                what = f"dead-letter topic {name} has no KafkaTopic CR (topics are not auto-created)"
            else:
                what = (f"needs {op} on {kind} {name} but its KafkaUser ({'/'.join(candidates)}) "
                        f"has no ACL covering it")
            findings.append(
                f"::error file={rel}::{service} ({where}) {what}. The broker runs "
                f"allow.everyone.if.no.acl.found=false, so this is denied at runtime — silently, "
                f"as a retry loop with consumer lag 0 rather than a red pod (#2598).",
            )

    if not args.deployed:
        for key in sorted(set(KNOWN_GAPS) - used_gaps):
            findings.append(
                f"::error::stale KNOWN_GAPS entry {key} — that grant is now covered (or no longer "
                f"needed). Remove it, so the list can only shrink.",
            )

        for site in sorted(set(DECLARED_DYNAMIC_TOPICS) - used_dynamic):
            findings.append(f"::error::stale DECLARED_DYNAMIC_TOPICS entry {site} — no such call site. Remove it.")

    gatelib.subjects(services, "service(s) with Kafka channels checked against their KafkaUser")
    for line in findings:
        print(line if args.enforce else line.replace("::error", "::warning", 1))
    verdict = "clean." if not findings else f"{len(findings)} finding(s) above."
    print(f"check-kafka-acl-coverage{' --deployed' if args.deployed else ''}: {checked} requirement(s) "
          f"checked across {len(users)} KafkaUser(s), {unknown} unknown, {len(KNOWN_GAPS)} known "
          f"gap(s) — {verdict}")
    return 1 if findings and args.enforce else 0


if __name__ == "__main__":
    sys.exit(main())
