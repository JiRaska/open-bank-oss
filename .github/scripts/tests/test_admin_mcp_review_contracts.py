# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
"""Offline cross-service contract for the Admin MCP independent vote and maker retry adapters (#20857).

The typed queue literals supply actions, roles and route segments. Never run the
application, a build, the cluster or a code generator to discover the inventory.
"""

import re
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[3]
UI = ROOT / "openbank-admin-ui/src/lib"
APPROVALS = ROOT / "openbank-libs-runtime/src/main/kotlin/com/openbank/libs/approval/web"
COMPONENTS = ROOT / "openbank-infra/gitops/components"
DOMAINS = {
    "lending", "transaction", "domestic-payment", "clearing", "fx", "ledger", "swift",
    "sepa-payment", "sepa-instant", "account", "consent", "balance", "billing",
}
WIRE = {"approve": "boolean", "requestFingerprint": "string", "action": "string", "createdAt": "string"}
DTO = {"$ref": "#/components/schemas/ApprovalResponse"}
# Match each whole record. Unknown expressions, spreads and extra records must fail closed.
QUEUE = re.compile(
    r"\{\s*name: 'admin\.approvals\.(\w+)Disposition', domain: '([\w-]+)', permission: 'operator-approvals:decide',\s*"
    r"key: approvalHosts\['([\w-]+)'\], collection: '([\w-]+)', operations: \[([^\]]+)\],\s*"
    r"checkers: \[([^\]]+)\],\s*\},"
)
INBOX = re.compile(
    r"serverSvcUrl\(approvalHosts\['([\w-]+)'\], '([\w-]+)', (\d+), '(/api/v1/[\w-]+/approvals)'"
)


def read(path):
    return path.read_text(encoding="utf-8")


def literals(text, pattern):
    """Refuse partial allowlists, wildcards, duplicates and unevaluated constants."""
    values = []
    for token in text.removesuffix(",").split(","):
        match = re.fullmatch(pattern, token.strip())
        if not match:
            raise AssertionError(f"Unexpected queue literal {token!r}")
        values.append(match[1])
    if len(set(values)) != len(values):
        raise AssertionError(f"Duplicate queue member in {text}")
    return set(values)


class NativeMakerContractTest(unittest.TestCase):
    def contract(self, service):
        path = ROOT / f"openbank-{service}/src/main/resources/openapi.yaml"
        return yaml.safe_load(read(path))

    def test_status_payloads_use_the_native_rejection_fields(self):
        for rail in ("domestic", "sepa"):
            with self.subTest(rail=rail):
                module = f"{rail}-payment"
                api = self.contract(module)
                patch = api["paths"][f"/api/v1/{rail}-payments/{{paymentId}}/status"]["patch"]
                payload = patch["requestBody"]["content"]["application/json"]["schema"]
                self.assertEqual(payload["$ref"], "#/components/schemas/TransitionStatusRequest")
                schema = api["components"]["schemas"]["TransitionStatusRequest"]
                self.assertEqual(schema["required"], ["targetStatus"])
                fields = schema["properties"]
                self.assertTrue(fields["reason"]["deprecated"])
                self.assertEqual(fields["rejectDetail"]["type"], "string")
                kotlin = ROOT / f"openbank-{module}/src/main/kotlin"
                model = read(next(kotlin.rglob(f"{rail.title()}Payment.kt")))
                reasons = model.split(f"enum class {rail.title()}RejectReason", 1)[1].split("}", 1)[0].split(";", 1)[0]
                codes = re.findall(r"^    ([A-Z_]+),", reasons, re.M)
                self.assertCountEqual(fields["rejectReason"]["enum"], codes)
                if "DECLINED" in codes:
                    self.assertIn("customer-facing projection", fields["rejectReason"]["description"])
                dto = read(next(kotlin.rglob(f"{rail.title()}PaymentDtos.kt")))
                native = dto.split(f"data class Transition{rail.title()}PaymentStatusRequest(", 1)[1].split(")", 1)[0]
                self.assertEqual(re.findall(r"val (\w+):", native), ["targetStatus", "rejectReason", "rejectDetail"])

    def test_consent_revoke_records_the_owner_and_rationale(self):
        api = self.contract("consent-service")
        revoke = api["paths"]["/api/v1/consents/{id}"]["delete"]
        query = {field["name"]: field for field in revoke["parameters"] if field.get("in") == "query"}
        self.assertEqual(query["partyId"]["schema"]["format"], "uuid")
        self.assertTrue(query["partyId"]["x-required-at-runtime"])
        self.assertFalse(query["granteeId"]["required"])
        body = revoke["requestBody"]
        self.assertTrue(body["x-required-at-runtime"])
        self.assertEqual(body["content"]["application/json"]["schema"], {"$ref": "#/components/schemas/RevokeConsentRequest"})
        request = api["components"]["schemas"]["RevokeConsentRequest"]
        self.assertEqual(request["required"], ["reason"])
        self.assertEqual(request["properties"]["reason"]["type"], "string")
        self.assertIn("200", revoke["responses"])
        self.assertIn("204", revoke["responses"])


class NativeReviewContractTest(unittest.TestCase):
    def assert_adapter(self, adapter):
        self.assertIn("export const pendingDecisions = queues.map(boundDecision)", adapter)
        self.assertIn("...pendingDecisions", read(UI / "agent/actions/approvals.ts"))
        self.assertIn("service(queue.key, ctx, grant)", adapter)
        self.assertIn("queue.checkers.some(grant => roles.includes(grant))", adapter)
        self.assertIn("queue.operations as readonly string[]", adapter)
        self.assertIn("const base = '/api/v1/' + queue.collection + '/approvals/'", adapter)
        self.assertEqual(adapter.count("upstream.fetcher(upstream.baseUrl + base + id + '/review'"), 2)
        self.assertEqual(re.findall(r"method: '(\w+)'", adapter), ["PATCH"])
        fields = re.findall(r"body: JSON.stringify\(\{ (.*?) \}\)", adapter)
        self.assertEqual(fields, [", ".join(WIRE)])
        self.assertIn("dispositionOnly: z.literal(true)", adapter)
        self.assertIn("checkerOnly: true, executed: false", adapter)
        self.assertIn("effect: 'decide'", adapter)
        self.assertIn("status: z.enum(['APPROVED', 'REJECTED'])", adapter)
        self.assertIn("executed: false, makerRetryRequired: approve", adapter)
        self.assertNotRegex(adapter, r"\bexecuted:\s*true|'EXECUTED'|X-Approval-Id")

    def assert_runtime(self):
        support = read(APPROVALS / "ApprovalEndpointSupport.kt")
        runtime = read(APPROVALS / "ReviewedApprovals.kt")
        self.assertIn('removePrefix("openbank-").removeSuffix("-service")', support)
        receipt = support.split("data class ApprovalResponse(", 1)[1].split(")", 1)[0]
        self.assertIn("val decidedBy: String?", receipt)
        self.assertIn("val status: String", receipt)
        self.assertIn("val domain: String?", receipt)
        self.assertEqual(runtime.count(".toApprovalResponse()"), 2)
        self.assertIn('"dispositionOnly" to true', runtime)
        self.assertIn("row.action !in actions", runtime)
        self.assertIn("row.requireIndependentStaff(", runtime)
        self.assertIn("row.checkDisposition(request)", runtime)
        self.assertEqual(re.findall(r"store\.(\w+)\(", runtime), ["decideByPerson", "find"])
        self.assertNotRegex(runtime, r"markExecuted|ApprovalStatus\.EXECUTED")
        draft = runtime.split("data class ReviewedDisposition(", 1)[1].split(")", 1)[0]
        types = {"boolean": "Boolean", "string": "String"}
        names = re.findall(r"val (\w+): (\w+)\??,", draft)
        self.assertCountEqual(names, [(key, types[wire]) for key, wire in WIRE.items()])

    def assert_resource(self, source, operations, reviewers):
        self.assertIn("class ApprovalResource(", source)
        allowed = re.findall(r"reviewedApprovals = ReviewedApprovals\(approvalStore, (.*?)\)", source)
        self.assertEqual(len(allowed), 1)
        self.assertEqual(literals(allowed[0], r'"([\w.-]+)"'), operations)
        self.assertEqual(source.count('@Path("/{id}/review")'), 2)
        for verb, name, scope, target, binding in (
            ("GET", "inspectApproval", "read", "", "inspect(id, identity)"),
            ("PATCH", "reviewedDecision", "decide", "#id", "decide(id, request, identity)"),
        ):
            suffix = ", request: ReviewedDisposition?" if verb == "PATCH" else ""
            section = source.split(f'@{verb}\n    @Path("/{{id}}/review")', 1)[1].split("\n\n", 1)[0]
            guards = re.findall(r"@RolesAllowed\(([^)]+)\)", section)
            self.assertEqual(len(guards), 1)
            self.assertEqual(literals(guards[0], r'(?:"ROLE_|Roles\.)([A-Z_]+)"?'), reviewers)
            self.assertNotIn("@PermitAll", section)
            authorities = {op.split(".")[0] for op in operations}
            self.assertEqual(len(authorities), 1)
            authority = next(iter(authorities))
            self.assertIn(f'@Authorize(action = "{authority}.approval.{scope}", resource = "{target}")', section)
            self.assertIn(f'suspend fun {name}(@PathParam("id") id: String{suffix}): Response', section)
            self.assertIn("reviewedApprovals." + binding, section)

    def assert_spec(self, spec, path, operations):
        # The specs also describe hundreds of unrelated operations. Parse only the
        # exact two-method path item, with no mutable registry or external references.
        routes = re.findall(r"^  (/[^\n]*?/approvals/\{id\}/review):$", spec, re.MULTILINE)
        self.assertEqual(routes, [path])
        section = spec.split(f"  {path}:\n", 1)[1]
        pair = yaml.safe_load(re.split(r"^(?=  /|\S)", section, maxsplit=1, flags=re.MULTILINE)[0])
        self.assertEqual(set(pair), {"get", "patch"})
        for verb, operation in (("get", "inspectReviewedApproval"), ("patch", "decideReviewedApproval")):
            endpoint = pair[verb]
            self.assertEqual(endpoint["operationId"], operation)
            self.assertEqual(endpoint["parameters"], [{
                "name": "id", "in": "path", "required": True, "schema": {"type": "string", "format": "uuid"},
            }])
            self.assertTrue({"200", "401", "403", "404", "409"} <= endpoint["responses"].keys())
        self.assertNotIn("requestBody", pair["get"])
        inspection, decision = (pair[v]["responses"]["200"] for v in ("get", "patch"))
        proof = inspection["content"]["application/json"]["schema"]
        self.assertEqual(set(proof["required"]), {"approval", "requestFingerprint", "dispositionOnly"})
        self.assertEqual(proof["properties"]["approval"], DTO)
        self.assertEqual(proof["properties"]["dispositionOnly"], {"type": "boolean", "enum": [True]})
        self.assertEqual(decision["content"]["application/json"]["schema"], DTO)
        self.assertIn("Execution is separate", decision["description"])
        self.assertIn("original maker retains execution responsibility", pair["patch"]["description"])
        request = pair["patch"]["requestBody"]
        self.assertIs(request["required"], True)
        schema = request["content"]["application/json"]["schema"]
        self.assertIs(schema["additionalProperties"], False)
        self.assertEqual(set(schema["required"]), set(WIRE))
        fields = schema["properties"]
        self.assertEqual({name: field["type"] for name, field in fields.items()}, WIRE)
        self.assertCountEqual(fields["action"]["enum"], operations)
        self.assertEqual(spec.count("\n    ApprovalResponse:\n"), 1)

    def test_delegation_review_enabled(self):
        manifest = COMPONENTS / "delegation/delegation-service.yaml"
        setting = "OPENBANK_DELEGATION_LIFECYCLE_APPROVALS_MUTATIONS_ENABLED"
        rows = [entry for obj in yaml.safe_load_all(read(manifest))
                if obj and obj.get("kind") in {"Deployment", "Rollout"}
                for container in obj["spec"]["template"]["spec"]["containers"]
                if container["name"] == "delegation-service"
                for entry in container["env"] if entry["name"] == setting]
        self.assertEqual(rows, [{"name": setting, "value": "true"}])
        config = read(ROOT / "openbank-delegation-service/src/main/resources/application.yaml")
        self.assertIn("mutations-enabled: ${" + setting + ":true}", config)

    def assert_native_retry(self, spec, operations):
        """The maker retains the original endpoint, authentication and payload after the vote."""
        seen = []
        for methods in yaml.safe_load(spec)["paths"].values():
            for method, call in methods.items():
                if not isinstance(call, dict) or "x-four-eyes-action" not in call:
                    continue
                seen.append(call["x-four-eyes-action"])
                self.assertIn(method, {"post", "put", "patch", "delete"})
                headers = [h for h in call["parameters"] if h.get("name") == "X-Approval-Id"]
                self.assertEqual(len(headers), 1)
                self.assertEqual(headers[0]["in"], "header")
                self.assertIs(headers[0]["required"], False)
                self.assertEqual(headers[0]["schema"]["type"], "string")
                parked = call["responses"]["202"]["content"]["application/json"]["schema"]
                self.assertEqual(set(parked["required"]), {"status", "approvalId"})
                self.assertEqual(parked["properties"]["status"]["enum"], ["PENDING_APPROVAL"])
                self.assertEqual(parked["properties"]["approvalId"]["type"], "string")
        self.assertCountEqual(seen, operations)

    def test_native_review_contract(self):
        adapter = read(UI / "agent/actions/pendingDecisions.ts")
        inbox = read(UI / "approvals/pendingUpstream.ts")
        self.assert_adapter(adapter)
        self.assert_runtime()
        raw = adapter.split("const queues = [", 1)[1].split("] as const", 1)[0]
        self.assertFalse(QUEUE.sub("", raw).strip(), "Unparsed or dynamic approval queue")
        queues = QUEUE.findall(raw)
        self.assertCountEqual([q[1] for q in queues], DOMAINS)
        self.assertEqual(len({q[0] for q in queues}), len(DOMAINS))
        policy = read(APPROVALS.parents[1] / "authz/NativeFourEyes.kt")
        covered = policy.split("val actions = setOf(", 1)[1].split(")", 1)[0].strip()
        required = literals(covered, r'"([\w.-]+)"')
        inventory = set()
        native = {}
        for file in ROOT.glob("openbank-*/src/main/kotlin/com/openbank/*/infrastructure/rest/ApprovalResource.kt"):
            source = read(file)
            if "ReviewedApprovals(" in source:
                native[file.relative_to(ROOT).parts[0]] = source
        hosts = self.hosts(inbox)
        self.assertCountEqual(native, ["openbank-" + key for key in hosts.values()])
        for name, domain, key, collection, actions, roles in queues:
            with self.subTest(queue=domain, tool=name):
                self.assertEqual(key, domain)
                service = hosts[key]
                self.assertEqual(service.removesuffix("-service"), domain)
                module = "openbank-" + service
                config = ROOT / module / "src/main/resources"
                self.assertIn(f"name: {module}\n", read(config / "application.yaml"))
                self.assertIn(f'@Path("/api/v1/{collection}/approvals")', native[module])
                self.assert_namespace(inbox, key, service, collection)
                operations = literals(actions, r"'([\w.-]+)'")
                inventory.update(operations)
                self.assertIn("store: redis", read(config / "application.yaml"))
                self.assert_resource(native[module], operations, literals(roles, r"ROLES\.([A-Z_]+)"))
                spec = read(config / "openapi.yaml")
                self.assert_native_retry(spec, operations)
                self.assert_spec(spec, f"/api/v1/{collection}/approvals/{{id}}/review", operations)

        self.assertEqual(inventory, required)

    def hosts(self, inbox):
        hosts = inbox.split("export const approvalHosts = {", 1)[1].split("} as const", 1)[0]
        rows = re.findall(r"'([\w-]+)': '([\w-]+)'", hosts)
        self.assertCountEqual([domain for domain, _ in rows], DOMAINS)
        return dict(rows)

    def assert_namespace(self, inbox, key, service, collection):
        matches = [(ns, port, path) for domain, ns, port, path in INBOX.findall(inbox) if domain == key]
        self.assertEqual(len(matches), 1)
        namespace, port, path = matches[0]
        self.assertEqual(path, f"/api/v1/{collection}/approvals")
        group = "fx-service" if namespace == "fx" else namespace
        manifest = "payments-services" if namespace == "payments" else service
        source = read(COMPONENTS / group / f"{manifest}.yaml")
        workloads = [s for s in source.split("\n---") if re.search(r"^kind: (?:Deployment|Rollout)$", s, re.M) and f"\n  name: {service}\n" in s]
        self.assertEqual(len(workloads), 1)
        deployment = yaml.safe_load(workloads[0])
        containers = deployment["spec"]["template"]["spec"]["containers"]
        primary = next(container for container in containers if container["name"] == service)
        env = {entry["name"]: entry for entry in primary["env"]}
        self.assertEqual(env["AUTHZ_ENFORCE"].get("value"), "true")
        self.assertEqual(env["AUTHZ_FOUR_EYES_NATIVE"].get("value"), "true")
        self.assertIn("QUARKUS_REDIS_HOSTS", env)
        services = [s for s in source.split("\n---") if "\nkind: Service\n" in s and f"\n  name: {service}\n" in s]
        self.assertEqual(len(services), 1)
        self.assertIn(f"\n  namespace: {namespace}\n", services[0])
        self.assertRegex(services[0], rf"\bport: {port}\b")


if __name__ == "__main__":
    unittest.main()
