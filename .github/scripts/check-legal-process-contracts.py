#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Validate ADR-0395 design contracts; never confuse them with executed legal controls.

Default mode checks the reviewed requirements and reports DESIGN_CONTRACTS_OK. The
ADR's --require-evidence interface deliberately refuses activation: there is no trusted
execution/approval verifier yet. Adding a file or a status cannot mint readiness.
No code from a pack is executed, no network is accessed and no bank state is changed.
"""
from __future__ import annotations

import argparse
import dataclasses
import datetime as dt
import hashlib
import json
import pathlib
import re
import subprocess
import sys
import typing
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
DIRECTORY = pathlib.Path("openbank-libs/governance/legal-process")
COMMON = {
    "instrument-revisions", "identity-and-issuer", "service-evidence", "disclosure-scope",
    "notice-permission", "independent-release", "allocation-cap", "no-overdraft",
    "capacity-and-representation", "combined-protection-and-capacity", "admission-reachability",
    "outbox-and-recovery", "stale-input", "law-transition",
}
# The explicit initial product scope of ADR-0395, not a claim of worldwide support.
COUNTRIES = {
    "CZ": ("CZK", "Europe/Prague", {
        "protected-account-link", "qualified-income", "protected-transfer-deadline",
        "protected-account-fees", "ordinary-daily-acts", "one-off-unseizable-amount",
        "unseizable-amount-shared-across-proceedings", "blocking-from-delivery",
        "payout-after-legal-force", "priority-by-delivery-day", "later-credits-six-months",
        "protected-account-establishment", "one-protected-account-per-debtor",
        "spouse-community-property-account", "tax-enforcement", "bank-secrecy-requesters",
        "criminal-procedure-requests", "aml-tipping-off-and-retention",
        "isds-delivery-fiction-and-deletion", "exchange-not-statutory-channel",
        # ADR-0405: protected-account renomination, payout timing and credit-facility rule.
        "protected-account-source-renomination", "non-protected-payout-after-opening",
        "protected-account-credit-facilities",
    }),
    "SK": ("EUR", "Europe/Bratislava", {
        "one-account-exemption", "income-notice", "same-day-priority", "stay-variants",
        "nonordinary-property-approval",
    }),
    "DE": ("EUR", "Europe/Berlin", {
        "funded-cohorts", "three-month-carry", "oldest-credit-first", "conversion-timing",
        "retrospective-protection", "credit-only", "moratorium", "certificate-change",
        "court-adjustment", "joint-account-shares", "appointment-without-consent-reservation",
    }),
}
OWNERS = {"legal-process", "party", "account", "balance", "transaction", "admission"}
# Schema 2 (statute-anchored): every requirement cites a legislation source and a concrete
# provision, and carries its own verification state. Packs listed here must use it.
SCHEMA_2 = {"CZ"}
VERIFICATION = {"verified", "derived", "unverified"}
# Deadline rules counted on a business calendar; they, and only they, must name one.
WORKING_DAY_RULES = {"working-days-after", "end-of-working-day"}
PRODUCT_SCOPE = {"natural_person_single_owner": "planned", "joint_accounts": "not_offered"}

# ADR-0396: insolvency packs. Every country is on the shared schema from the start.
INSOLVENCY_COMMON = {"register-monitoring", "administrator-disposition", "set-off-restriction", "claim-filing-deadline"}
INSOLVENCY_COUNTRIES = {
    "CZ": ("CZK", "Europe/Prague", {
        "identity-matching", "publication-time", "commencement-restriction", "preliminary-measures",
        "moratorium", "enforcement-stay-commencement", "enforcement-bar-bankruptcy",
        "performance-redirect", "debtor-orders-lapse", "debt-relief-disposition", "reorganisation",
        "interest-stop", "administrator-disclosure", "retention", "effect-revisions",
    }),
    "SK": ("EUR", "Europe/Bratislava", {
        "performance-redirect", "enforcement-stop", "preliminary-administrator", "restructuring", "debt-relief",
    }),
    "DE": ("EUR", "Europe/Berlin", {
        "enforcement-ban-lookback", "account-contract-termination", "interest-stop", "consumer-discharge",
    }),
}


@dataclasses.dataclass(frozen=True)
class Domain:
    """One family of jurisdiction packs sharing the jurisdiction-pack schema (one directory, one manifest).

    `legacy` lists countries still on the pre-schema envelope. Only legal-process carries any
    (SK, DE); a new domain must put every country on the shared schema, so statutory sources,
    obligation/control mapping and activation refusal apply to all of it.
    """

    name: str
    directory: pathlib.Path
    common: frozenset
    countries: dict
    product_scope: dict
    legacy: frozenset = frozenset()

    @property
    def manifest(self):
        return self.directory / "manifest.json"


DOMAINS = {
    "legal-process": Domain("legal-process", DIRECTORY, frozenset(COMMON), COUNTRIES, PRODUCT_SCOPE,
                            legacy=frozenset(set(COUNTRIES) - SCHEMA_2)),
    "insolvency": Domain("insolvency", pathlib.Path("openbank-libs/governance/insolvency"),
                         frozenset(INSOLVENCY_COMMON), INSOLVENCY_COUNTRIES, PRODUCT_SCOPE),
}
LEGACY_ALLOWED = {"legal-process": frozenset({"SK", "DE"})}


def check_domains(domains):
    for name, domain in domains.items():
        if domain.name != name or not domain.countries:
            raise ContractError(f"domain {name}: malformed registration")
        if not domain.legacy <= LEGACY_ALLOWED.get(name, frozenset()):
            raise ContractError(f"domain {name}: new packs must use the shared schema, not the legacy envelope")
IDENTIFIER = re.compile(r"[a-z][a-z0-9]*(?:-[a-z0-9]+)*\Z")


class ContractError(ValueError):
    """Malformed requirements, not a legal or financial decision."""


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ContractError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def fields(value, expected, where):
    if not isinstance(value, dict) or set(value) != expected:
        raise ContractError(f"{where}: expected fields {', '.join(sorted(expected))}")


def text(value, where, minimum=1):
    if not isinstance(value, str) or len(value.strip()) < minimum or len(value) > 2000 or "\x00" in value:
        raise ContractError(f"{where}: expected nonblank text ({minimum}..2000 characters)")
    return value


def date(value, where):
    if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", value):
        raise ContractError(f"{where}: expected ISO date")
    try:
        return dt.date.fromisoformat(value)
    except ValueError as exc:
        raise ContractError(f"{where}: invalid date") from exc


def unique_entries(value, where):
    if not isinstance(value, list) or not value:
        raise ContractError(f"{where}: expected nonempty list")
    result = {}
    for entry in value:
        if not isinstance(entry, dict):
            raise ContractError(f"{where}: expected object entries")
        key = entry.get("id")
        if not isinstance(key, str) or not IDENTIFIER.fullmatch(key):
            raise ContractError(f"{where}: invalid id")
        if key in result:
            raise ContractError(f"{where}: duplicate id {key}")
        result[key] = entry
    return result


DERIVED = []  # per-run list of `derived` points, reported by --require-evidence
SCHEMA_ID = "urn:openbank:schema:jurisdiction-pack:1"
SCHEMA_PATH = pathlib.Path("openbank-libs/governance/schemas/jurisdiction-pack-v1.schema.json")
MANIFEST = DIRECTORY / "manifest.json"
OBLIGATIONS = pathlib.Path("openbank-libs/governance/regulatory-obligations.yaml")
CONTROLS = pathlib.Path("openbank-libs/governance/compliance-controls.yaml")
CALENDARS = pathlib.Path("openbank-libs-domain/src/main/kotlin/com/openbank/libs/domain/calendar/BusinessCalendar.kt")
V1_FIELDS = {"schema_version", "jurisdiction", "revision", "state", "currency", "timezone",
             "reviewed_on", "effective_from", "product_scope", "sources", "requirements"}


def canonical_sha256(value):
    """ADR-0258 canonical JSON: sorted keys, no insignificant whitespace, UTF-8."""
    try:
        data = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    except UnicodeEncodeError as exc:
        raise ContractError("pack contains text that is not encodable as UTF-8") from exc
    return hashlib.sha256(data).hexdigest()


def read_json(path):
    try:
        return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object,
                          parse_constant=lambda value: (_ for _ in ()).throw(ContractError(f"invalid JSON: {value}")))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise ContractError(f"{path.name}: cannot read valid UTF-8 JSON: {exc}") from exc


class Context:
    """Repository facts a statute-anchored pack is checked against."""

    _cache: typing.ClassVar[dict] = {}

    @classmethod
    def load(cls, root):
        """Reuse a parsed context while the schema, registers and calendar file are byte-identical.

        Keyed on content, not path, so a test fixture copying the same files reuses one parse."""
        key = tuple(
            (root / path).read_bytes() if (root / path).is_file() else None
            for path in (SCHEMA_PATH, OBLIGATIONS, CONTROLS, CALENDARS))
        if key not in cls._cache:
            cls._cache.clear()
            cls._cache[key] = cls(root)
        return cls._cache[key]

    def __init__(self, root):
        schema = read_json(root / SCHEMA_PATH)
        if schema.get("$schema") != "https://json-schema.org/draft/2020-12/schema" or schema.get("$id") != SCHEMA_ID:
            raise ContractError("jurisdiction-pack schema must declare the 2020-12 dialect and its URN $id")
        self.schema = schema
        defs = schema["$defs"]
        self.top = set(schema["required"])
        self.shape = {name: set(defs[name]["required"]) for name in
                      ("source", "parameter", "period", "list", "pendingCalendar", "outOfScope", "deadlineFixed",
                       "deadlineCourtSet", "requirement")}
        self.rules = set(defs["deadlineFixed"]["properties"]["rule"]["enum"])
        self.court_units = set(defs["deadlineCourtSet"]["properties"]["unit"]["enum"])
        self.owners = set(defs["requirement"]["properties"]["owner"]["enum"])
        self.calendar_pattern = re.compile(defs["pendingCalendar"]["properties"]["id"]["pattern"])
        if set(defs["verification"]["enum"]) != VERIFICATION:
            raise ContractError("validator and schema disagree on verification states")
        try:
            obligations = yaml.safe_load((root / OBLIGATIONS).read_text(encoding="utf-8"))
            controls = yaml.safe_load((root / CONTROLS).read_text(encoding="utf-8"))
            calendars = (root / CALENDARS).read_text(encoding="utf-8")
        except (OSError, yaml.YAMLError) as exc:
            raise ContractError(f"cannot read governance registers: {exc}") from exc
        self.obligations = {o["id"] for o in obligations["obligations"]}
        self.controls = {c["id"]: c.get("status") for c in controls["controls"]}
        self.calendars = set(re.findall(r'BusinessCalendar\("([A-Z0-9-]+)"', calendars))


def provision(value, where):
    if not re.search(r"\bs\.\d", text(value, where)):
        raise ContractError(f"{where}: provision must cite a concrete section")


def verification(value, where, unverified):
    if not isinstance(value, str) or value not in VERIFICATION:
        raise ContractError(f"{where}: verification must be verified or unverified")
    if value == "unverified":
        unverified.append(where)
    elif value == "derived":
        DERIVED.append(where)


def check_sources(pack, country, root):
    sources = unique_entries(pack["sources"], f"{country}.sources")
    for key, source in sources.items():
        fields(source, {"id", "ref", "locator", "kind"}, f"{country}.sources.{key}")
        text(source["locator"], f"{country}.sources.{key}.locator")
        if source["kind"] not in ("legislation", "authority-guidance", "channel-specification", "architecture"):
            raise ContractError(f"{country}: unknown source kind")
        if source["kind"] == "architecture":
            ref = pathlib.Path(text(source["ref"], f"{country}.sources.{key}.ref"))
            if ref.is_absolute() or ".." in ref.parts or not (root / ref).is_file():
                raise ContractError(f"{country}: unresolved repository architecture reference")
            if not (root / ref).resolve().is_relative_to(root.resolve()):
                raise ContractError(f"{country}: architecture reference escapes repository")
            continue
        try:
            url = urlsplit(text(source["ref"], f"{country}.sources.{key}.ref"))
        except ValueError as exc:
            raise ContractError(f"{country}: malformed source URL") from exc
        if url.scheme != "https" or not url.hostname or url.username or url.password:
            raise ContractError(f"{country}: source must be an absolute HTTPS URL without credentials")
    return sources


def check_envelope(pack, country, today, top_fields, version_ok, domain):
    fields(pack, top_fields, country)
    if not version_ok:
        raise ContractError(f"{country}: unsupported schema_version")
    if pack["jurisdiction"] != country or country not in domain.countries:
        raise ContractError(f"{country}: jurisdiction does not match filename or supported design scope")
    if type(pack["revision"]) is not int or pack["revision"] < 1:
        raise ContractError(f"{country}: revision must be a positive integer")
    if pack["state"] != "design":
        raise ContractError(f"{country}: only design state is supported; runtime evidence verification is not delivered")
    # Research date is not an approval, nor a legislative effective date.
    if date(pack["reviewed_on"], f"{country}.reviewed_on") > today:
        raise ContractError(f"{country}: reviewed_on is in the future")
    if pack["effective_from"] is not None:
        raise ContractError(f"{country}: design contract cannot assert an activation effective_from")
    currency, timezone, required = domain.countries[country]
    if (pack["currency"], pack["timezone"]) != (currency, timezone):
        raise ContractError(f"{country}: initial currency/calendar contract changed")
    try:
        ZoneInfo(pack["timezone"])
    except (ZoneInfoNotFoundError, TypeError) as exc:
        raise ContractError(f"{country}: timezone unavailable") from exc
    fields(pack["product_scope"], set(domain.product_scope), f"{country}.product_scope")
    if pack["product_scope"] != domain.product_scope:
        raise ContractError(f"{country}: product activation requires runtime evidence verification")
    return required


def check_requirement_common(requirement, key, country, sources, owners):
    if not isinstance(requirement["owner"], str) or requirement["owner"] not in owners:
        raise ContractError(f"{country}.{key}: unknown operational owner")
    applies = "joint-accounts-offered" if key == "joint-account-shares" else "always"
    if requirement["applies_when"] != applies:
        raise ContractError(f"{country}.{key}: mandatory scenario cannot be made conditional")
    text(requirement["expected"], f"{country}.{key}.expected", minimum=30)
    refs = requirement["source_ids"]
    if not isinstance(refs, list) or not refs or any(not isinstance(ref, str) for ref in refs):
        raise ContractError(f"{country}.{key}: source_ids must be nonempty strings")
    if len(refs) != len(set(refs)) or set(refs) - sources.keys():
        raise ContractError(f"{country}.{key}: duplicate or unresolved source references")


def coverage(requirements, country, required, domain):
    expected = set(domain.common) | set(required)
    if set(requirements) != expected:
        raise ContractError(f"{country}: requirement coverage mismatch; missing={sorted(expected - requirements.keys())}, "
                            f"unknown={sorted(requirements.keys() - expected)}")


def validate_v1(pack, country, today, root, domain):
    required = check_envelope(pack, country, today, V1_FIELDS,
                              type(pack.get("schema_version")) is int and pack.get("schema_version") == 1, domain)
    sources = check_sources(pack, country, root)
    requirements = unique_entries(pack["requirements"], f"{country}.requirements")
    coverage(requirements, country, required, domain)
    for key, requirement in requirements.items():
        fields(requirement, {"id", "owner", "source_ids", "expected", "delivery", "applies_when"},
               f"{country}.requirements.{key}")
        check_requirement_common(requirement, key, country, sources, OWNERS)
        if requirement["delivery"] != "unimplemented":
            raise ContractError(f"{country}.{key}: delivery claims require runtime evidence verification")
    return len(requirements)


def ids(value, where):
    if (not isinstance(value, list) or not value
            or any(not isinstance(v, str) or not IDENTIFIER.fullmatch(v) for v in value)
            or len(value) != len(set(value))):
        raise ContractError(f"{where}: expected a nonempty list of distinct lowercase-hyphen identifiers "
                            "(e.g. cz-account-attachment-order)")
    return value


def legislation(sources, source_id, where):
    if not isinstance(source_id, str) or source_id not in sources or sources[source_id]["kind"] != "legislation":
        raise ContractError(f"{where}: must cite a legislation source")


def validate_v2(pack, country, today, root, ctx, unverified, domain):
    """Statute-anchored pack on the shared jurisdiction-pack schema (ADR-0258 profile)."""
    for key in ("parameters", "lists", "pending_calendars", "out_of_scope"):
        if key in pack and not isinstance(pack[key], list):
            raise ContractError(f"{country}.{key}: expected a list")
    if "schema" in pack and pack["schema"] != SCHEMA_ID:
        raise ContractError(f"{country}: schema must be {SCHEMA_ID}")
    required = check_envelope(pack, country, today, ctx.top, True, domain)
    if pack["effective_to"] is not None:
        date(pack["effective_to"], f"{country}.effective_to")
        raise ContractError(f"{country}: design contract cannot assert effective_to")
    if pack["activation"] is not None:
        # ADR-0354 four-eyes + ADR-0253 attestation: no trusted verifier exists, so no claim passes.
        raise ContractError(f"{country}: activation requires verified four-eyes signatures and an attestation; "
                            "no verifier exists yet")
    sources = check_sources(pack, country, root)
    for key, item in unique_entries(pack["out_of_scope"], f"{country}.out_of_scope").items():
        fields(item, ctx.shape["outOfScope"], f"{country}.out_of_scope.{key}")
        text(item["reason"], f"{country}.out_of_scope.{key}.reason", minimum=10)
    pending = {}
    for item in pack["pending_calendars"]:
        fields(item, ctx.shape["pendingCalendar"], f"{country}.pending_calendars")
        text(item["follow_up"], f"{country}.pending_calendars.follow_up", minimum=10)
        if not isinstance(item["id"], str) or not ctx.calendar_pattern.fullmatch(item["id"]):
            raise ContractError(f"{country}: pending calendar id must match the schema pattern")
        if item["id"] in pending:
            raise ContractError(f"{country}: duplicate pending calendar {item['id']}")
        if item["id"] in ctx.calendars:
            raise ContractError(f"{country}: calendar {item['id']} exists; remove it from pending_calendars")
        pending[item["id"]] = item
        unverified.append(f"{country}.calendar.{item['id']}")
    for key, param in unique_entries(pack["parameters"], f"{country}.parameters").items():
        where = f"{country}.parameters.{key}"
        fields(param, ctx.shape["parameter"], where)
        text(param["unit"], f"{where}.unit")
        provision(param["provision"], f"{where}.provision")
        periods = param["periods"]
        if not isinstance(periods, list) or not periods:
            raise ContractError(f"{where}: parameter needs dated periods")
        previous_end = None
        for index, period in enumerate(periods):
            at = f"{where}.periods[{index}]"
            fields(period, ctx.shape["period"], at)
            legislation(sources, period["source_id"], at)
            start = date(period["valid_from"], f"{at}.valid_from")
            end = None if period["valid_to"] is None else date(period["valid_to"], f"{at}.valid_to")
            if end is not None and end < start:
                raise ContractError(f"{at}: valid_to precedes valid_from")
            if index and (previous_end is None or start != previous_end + dt.timedelta(days=1)):
                raise ContractError(f"{at}: periods must be contiguous and non-overlapping")
            if type(period["value"]) is not int or period["value"] <= 0:
                raise ContractError(f"{at}: value must be a positive integer")
            verification(period["verification"], at, unverified)
            previous_end = end
    for key, item in unique_entries(pack["lists"], f"{country}.lists").items():
        where = f"{country}.lists.{key}"
        fields(item, ctx.shape["list"], where)
        legislation(sources, item["source_id"], where)
        provision(item["provision"], f"{where}.provision")
        verification(item["verification"], where, unverified)
        ids(item["entries"], f"{where}.entries")
    requirements = unique_entries(pack["requirements"], f"{country}.requirements")
    coverage(requirements, country, required, domain)
    overlap = {item["id"] for item in pack["out_of_scope"]} & set(requirements)
    if overlap:
        raise ContractError(f"{country}: requirement declared both in and out of scope: {sorted(overlap)}")
    used_calendars = set()
    for key, requirement in requirements.items():
        where = f"{country}.{key}"
        fields(requirement, ctx.shape["requirement"], f"{country}.requirements.{key}")
        check_requirement_common(requirement, key, country, sources, ctx.owners)
        if not any(sources[ref]["kind"] == "legislation" for ref in requirement["source_ids"]):
            raise ContractError(f"{where}: requirement has no statutory (legislation) source")
        provision(requirement["provision"], f"{where}.provision")
        verification(requirement["verification"], where, unverified)
        unknown = set(ids(requirement["obligations"], f"{where}.obligations")) - ctx.obligations
        if unknown:
            raise ContractError(f"{where}: unknown obligation ids {sorted(unknown)} (regulatory-obligations.yaml)")
        unknown = set(ids(requirement["controls"], f"{where}.controls")) - ctx.controls.keys()
        if unknown:
            raise ContractError(f"{where}: unknown control ids {sorted(unknown)} (compliance-controls.yaml)")
        deadline = requirement["deadline"]
        if deadline is not None and isinstance(deadline, dict) and deadline.get("rule") == "court-set":
            # The court fixes the date within statutory bounds (e.g. InsO s.28(1)); the decision supplies it.
            fields(deadline, ctx.shape["deadlineCourtSet"], f"{where}.deadline")
            bounds = (deadline["min"], deadline["max"])
            if any(type(b) is not int or b <= 0 for b in bounds) or bounds[0] > bounds[1]:
                raise ContractError(f"{where}: court-set bounds must be positive integers with min <= max")
            if not isinstance(deadline["unit"], str) or deadline["unit"] not in ctx.court_units:
                raise ContractError(f"{where}: unknown court-set unit")
            if deadline["calendar"] is not None:
                raise ContractError(f"{where}: court-set deadlines take their date from the decision, not a calendar")
            if not isinstance(deadline["anchor"], str) or not IDENTIFIER.fullmatch(deadline["anchor"]):
                raise ContractError(f"{where}: deadline anchor must be an identifier")
            if deadline["zone"] != pack["timezone"]:
                raise ContractError(f"{where}: deadline zone differs from the pack timezone")
            verification(deadline["verification"], f"{where}.deadline", unverified)
        elif deadline is not None:
            fields(deadline, ctx.shape["deadlineFixed"], f"{where}.deadline")
            if not isinstance(deadline["rule"], str) or deadline["rule"] not in ctx.rules:
                raise ContractError(f"{where}: unknown deadline rule")
            if type(deadline["amount"]) is not int or deadline["amount"] <= 0:
                raise ContractError(f"{where}: deadline amount must be a positive integer")
            if not IDENTIFIER.fullmatch(str(deadline["anchor"])):
                raise ContractError(f"{where}: deadline anchor must be an identifier")
            calendar = deadline["calendar"]
            if (deadline["rule"] in WORKING_DAY_RULES) != (calendar is not None):
                raise ContractError(f"{where}: working-day deadlines need a calendar id; calendar-day rules must not name one")
            if calendar is not None and not isinstance(calendar, str):
                raise ContractError(f"{where}: calendar must be an id or null")
            if calendar is not None and calendar not in ctx.calendars and calendar not in pending:
                raise ContractError(f"{where}: unknown calendar {calendar}; declare it in pending_calendars")
            if calendar is not None:
                used_calendars.add(calendar)
            if deadline["zone"] != pack["timezone"]:
                raise ContractError(f"{where}: deadline zone differs from the pack timezone")
            verification(deadline["verification"], f"{where}.deadline", unverified)
    if set(pending) - used_calendars:
        raise ContractError(f"{country}: pending calendar not used by any deadline: {sorted(set(pending) - used_calendars)}")
    return len(requirements)


def validate(pack, country, today, root=ROOT, unverified=None, ctx=None, domain=None):
    unverified = [] if unverified is None else unverified
    domain = domain or DOMAINS["legal-process"]
    if not isinstance(pack, dict):
        raise ContractError(f"{country}: expected a JSON object")
    if country not in domain.legacy:
        return validate_v2(pack, country, today, root, ctx or Context.load(root), unverified, domain)
    return validate_v1(pack, country, today, root, domain)


def manifest_for(root, domain=None):
    domain = domain or DOMAINS["legal-process"]
    entries = {path.name: canonical_sha256(read_json(path))
               for path in sorted((root / domain.directory).glob("*.json")) if path.name != "manifest.json"}
    return {"schema": {"id": SCHEMA_ID, "path": SCHEMA_PATH.as_posix(),
                       "sha256": canonical_sha256(read_json(root / SCHEMA_PATH))},
            "packs": entries}



def domain_paths(root, domain):
    directory = root / domain.directory
    if not directory.is_dir():
        raise ContractError(f"missing design contracts directory: {domain.directory}")
    paths = sorted(path for path in directory.glob("*.json") if path.name != "manifest.json")
    if {path.stem for path in paths} != set(domain.countries):
        raise ContractError(f"{domain.name}: design scope must contain exactly "
                            + ", ".join(f"{c}.json" for c in sorted(domain.countries)))
    for path in paths:
        if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
            raise ContractError("design contract must be a regular repository file")
    return paths


def inspect(root, today, unverified=None, domains=None):
    domains = DOMAINS if domains is None else domains
    check_domains(domains)
    ctx = Context.load(root)
    count = 0
    for domain in domains.values():
        for path in domain_paths(root, domain):
            count += validate(read_json(path), path.stem, today, root, unverified, ctx, domain)
        manifest = root / domain.manifest
        if not manifest.is_file() or read_json(manifest) != manifest_for(root, domain):
            raise ContractError(f"{domain.manifest} does not pin the current canonical sha256 of the schema and packs; "
                                "review the change, then run --write-manifest")
    return count


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=pathlib.Path, default=ROOT)
    parser.add_argument("--require-jurisdictions", help="comma-separated country codes; unknown/empty/duplicate codes fail")
    parser.add_argument("--require-evidence", action="store_true", help="refuse readiness until trusted evidence verification exists")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--write-manifest", action="store_true", help="re-pin canonical sha256 hashes (ADR-0258)")
    args = parser.parse_args(argv)
    if args.self_test:
        return subprocess.call([sys.executable, str(pathlib.Path(__file__).with_name("test_legal_process_contracts.py"))])
    try:
        if args.write_manifest:
            # Validate first (manifest check aside) so a re-pin can never bless a malformed pack.
            check_domains(DOMAINS)
            ctx = Context.load(args.root)
            for domain in DOMAINS.values():
                for path in domain_paths(args.root, domain):
                    validate(read_json(path), path.stem, dt.datetime.now(dt.timezone.utc).date(), args.root,
                             None, ctx, domain)
            for domain in DOMAINS.values():
                (args.root / domain.manifest).write_text(
                    json.dumps(manifest_for(args.root, domain), indent=2, sort_keys=True) + "\n", encoding="utf-8")
        if args.require_jurisdictions is not None:
            codes = args.require_jurisdictions.split(",")
            if not codes or len(codes) != len(set(codes)) or any(code not in DOMAINS["legal-process"].countries for code in codes):
                raise ContractError("required jurisdictions must be distinct supported country codes: CZ,SK,DE")
        unverified = []
        DERIVED.clear()
        count = inspect(args.root, dt.datetime.now(dt.timezone.utc).date(), unverified)
    except (ContractError, OSError) as exc:
        print(f"LEGAL_PROCESS_CONTRACT_ERROR: {exc}", file=sys.stderr)
        print("SUBJECTS=UNRESOLVED")
        return 1
    derived = list(DERIVED)
    if args.require_evidence:
        if derived:
            print(f"LEGAL_PROCESS_DERIVED={len(derived)} (engineering invariants needing legal sign-off): "
                  + ", ".join(derived), file=sys.stderr)
        if unverified:
            print(f"LEGAL_PROCESS_UNVERIFIED={len(unverified)}: " + ", ".join(unverified), file=sys.stderr)
        print("LEGAL_PROCESS_NOT_READY: execution evidence, source transitions, production callers, connector "
              "conformance and legal approval verification are not delivered; country activation is refused",
              file=sys.stderr)
        return 1
    print(f"SUBJECTS={count}")
    print(f"UNVERIFIED={len(unverified)}")
    print("LEGAL_PROCESS_DESIGN_CONTRACTS_OK (CZ,SK,DE; runtime support unimplemented)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
