import copy
import importlib.util
import os
import subprocess
import sys
import unittest
from pathlib import Path

import schemathesis

CHECKOUT_ROOT = Path(__file__).resolve().parents[3]
REPO_ROOT = Path(os.environ.get('OPENBANK_REPO_ROOT', CHECKOUT_ROOT))
HOOK_FILE = CHECKOUT_ROOT / '.github/scripts/fuzz_response_isolation.py'
spec = importlib.util.spec_from_file_location('response_isolation_test_hook', HOOK_FILE)
hook_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hook_module)



HTTP_METHODS = {'get', 'put', 'post', 'delete', 'options', 'head', 'patch', 'trace'}


def expected_sca_operations():
    # Count operations straight from the RAW spec instead of hardcoding a number. The
    # self-test exists to catch the hook silently DROPPING an operation; a hardcoded count
    # answers a different question — "has the spec changed?" — and turns every legitimate
    # spec growth into a red run: SCA grew from 12 to 14 operations (statutory approvals,
    # c639a2fa449) and this job failed five consecutive nightly runs (2026-12-10..14,
    # e.g. run 49391554023) even though the hook was fine. Deriving the expectation from
    # the same file still catches a hook that drops an operation, and survives spec growth.
    import yaml
    raw = yaml.safe_load((REPO_ROOT / 'openbank-sca-service/src/main/resources/openapi.yaml').read_text())
    return sum(
        1
        for item in raw['paths'].values()
        if isinstance(item, dict)
        for method in item
        if method.lower() in HTTP_METHODS
    )

def schema_with(responses, component_responses):
    return {
        'openapi': '3.0.3',
        'info': {'title': 'response-ref-test', 'version': '1'},
        'paths': {
            '/one': {'post': {'responses': responses[0]}},
            '/two': {'post': {'responses': responses[1]}},
        },
        'components': {'responses': component_responses},
    }


class ResponseIsolationTests(unittest.TestCase):
    def test_shared_response_alias_gets_distinct_operation_objects(self):
        ref = {'$ref': '#/components/responses/Shared'}
        raw = schema_with([{'202': ref}, {'202': ref}], {'Shared': {'description': 'accepted'}})
        original = copy.deepcopy(raw['components']['responses']['Shared'])
        hook_module.before_load_schema(None, raw)
        one = raw['paths']['/one']['post']['responses']['202']
        two = raw['paths']['/two']['post']['responses']['202']
        self.assertIsNot(one, two)
        one['links'] = {'OnlyOne': {'operationId': 'one'}}
        self.assertNotIn('links', two)
        self.assertEqual(raw['components']['responses']['Shared'], original)

    def test_shared_parent_responses_mapping_is_split_first(self):
        responses = {'202': {'$ref': '#/components/responses/Shared'}}
        raw = schema_with([responses, responses], {'Shared': {'description': 'accepted'}})
        hook_module.before_load_schema(None, raw)
        one = raw['paths']['/one']['post']['responses']
        two = raw['paths']['/two']['post']['responses']
        self.assertIsNot(one, two)
        self.assertIsNot(one['202'], two['202'])
        one['202']['links'] = {'OnlyOne': {'operationId': 'one'}}
        self.assertNotIn('links', two['202'])

    def test_percent_encoded_fragment_and_escaped_token_resolve(self):
        ref = {'$ref': '#/components%2Fresponses%2FShared%7E1Response'}
        raw = schema_with([{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}], {'Shared/Response': {'description': 'accepted'}})
        hook_module.before_load_schema(None, raw)
        one = raw['paths']['/one']['post']['responses']['202']
        two = raw['paths']['/two']['post']['responses']['202']
        self.assertEqual(one, {'description': 'accepted'})
        self.assertEqual(two, {'description': 'accepted'})
        self.assertIsNot(one, two)

    def test_equivalent_canonical_and_percent_refs_are_grouped(self):
        canonical = {'$ref': '#/components/responses/Shared~1Response'}
        encoded = {'$ref': '#/components%2Fresponses%2FShared%7E1Response'}
        raw = schema_with([{'202': canonical}, {'202': encoded}], {'Shared/Response': {'description': 'accepted'}})
        hook_module.before_load_schema(None, raw)
        one = raw['paths']['/one']['post']['responses']['202']
        two = raw['paths']['/two']['post']['responses']['202']
        self.assertEqual(one, {'description': 'accepted'})
        self.assertEqual(two, {'description': 'accepted'})
        self.assertIsNot(one, two)

    def test_malformed_escape_is_left_for_validator(self):
        ref = {'$ref': '#/components/responses/Bad~2Escape'}
        raw = schema_with([{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}], {'Bad~2Escape': {'description': 'untouched'}})
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_invalid_percent_escape_is_left_for_validator(self):
        ref = {'$ref': '#/components%2Gresponses/Shared'}
        raw = schema_with([{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}], {'Shared': {'description': 'untouched'}})
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_external_reference_is_left_for_validator(self):
        ref = {'$ref': 'responses.yaml#/Shared'}
        raw = schema_with([{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}], {})
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_chained_component_reference_is_left_for_validator(self):
        ref = {'$ref': '#/components/responses/Alias'}
        raw = schema_with(
            [{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}],
            {'Alias': {'$ref': '#/components/responses/Target'}, 'Target': {'description': 'untouched'}},
        )
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_reference_siblings_are_left_for_validator(self):
        ref = {'$ref': '#/components/responses/Shared', 'description': 'override'}
        raw = schema_with([{'202': copy.deepcopy(ref)}, {'202': copy.deepcopy(ref)}], {'Shared': {'description': 'accepted'}})
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_aliased_operation_objects_get_distinct_response_sites(self):
        operation = {'responses': {'202': {'$ref': '#/components/responses/Shared'}}}
        raw = schema_with([{}, {}], {'Shared': {'description': 'accepted'}})
        raw['paths']['/one']['post'] = operation
        raw['paths']['/two']['post'] = operation
        hook_module.before_load_schema(None, raw)
        one = raw['paths']['/one']['post']['responses']['202']
        two = raw['paths']['/two']['post']['responses']['202']
        self.assertIsNot(raw['paths']['/one']['post'], raw['paths']['/two']['post'])
        self.assertIsNot(one, two)
        one['links'] = {'OnlyOne': {'operationId': 'one'}}
        self.assertNotIn('links', two)

    def test_aliased_path_items_get_distinct_response_sites(self):
        path_item = {'post': {'responses': {'202': {'$ref': '#/components/responses/Shared'}}}}
        raw = {
            'openapi': '3.0.3', 'info': {'title': 'response-ref-test', 'version': '1'},
            'paths': {'/one': path_item, '/two': path_item},
            'components': {'responses': {'Shared': {'description': 'accepted'}}},
        }
        hook_module.before_load_schema(None, raw)
        one_path = raw['paths']['/one']
        two_path = raw['paths']['/two']
        one = one_path['post']['responses']['202']
        two = two_path['post']['responses']['202']
        self.assertIsNot(one_path, two_path)
        self.assertIsNot(one, two)
        one['links'] = {'OnlyOne': {'operationId': 'one'}}
        self.assertNotIn('links', two)

    def test_non_mapping_paths_are_left_untouched(self):
        raw = {'openapi': '3.0.3', 'paths': []}
        original = copy.deepcopy(raw)
        hook_module.before_load_schema(None, raw)
        self.assertEqual(raw, original)

    def test_sca_operation_set_and_state_machine(self):
        from schemathesis.config import SchemathesisConfig
        path = REPO_ROOT / 'openbank-sca-service/src/main/resources/openapi.yaml'
        config = SchemathesisConfig.discover()
        schema = schemathesis.openapi.from_path(path, config=config)
        operations = [(op.method.lower(), op.path) for op in (item.ok() for item in schema.get_all_operations())]
        expected = expected_sca_operations()
        self.assertEqual(len(operations), expected)
        self.assertEqual(len(set(operations)), expected)
        schema._build_state_machine(error_feedback=None, link_calibration=None, extra_data_source=None)
        by_identity = {(op.method.lower(), op.path): op for item in schema.get_all_operations() if (op := item.ok())}
        enroll = by_identity[('post', '/api/v1/sca/parties/{partyId}/devices')]
        consume = by_identity[('post', '/api/v1/sca/challenges/{id}/consume')]
        # The inferred link NAME is Schemathesis's, not ours (4.30 calls it
        # DeleteEnrolledDeviceResponse; an older run named it DeleteDevice), and the 202
        # PendingApproval body carries no device id, so the link now lands on 201. Assert the
        # property instead of the name: enroll links to the revoke operation, and that link
        # never leaks onto consume through the shared PendingApproval response object.
        def device_links(responses):
            return {name for code, resp in responses.items()
                    for name in resp.definition.get('links', {})
                    if 'Device' in name}
        self.assertTrue(device_links(enroll.responses), 'enroll inferred no link to its device')
        self.assertEqual(device_links(consume.responses), set())
        for op in by_identity.values():
            pending = op.responses.get('202')
            if pending is not None:
                self.assertEqual(device_links({'202': pending}), set(),
                                 f'{op.method} {op.path}: device link leaked onto shared 202')
        self.assertNotIn('links', schema.raw_schema['components']['responses']['PendingApproval'])

    def test_extension_env_loads_hook_before_schema_load(self):
        code = r'''
import os
from pathlib import Path
import schemathesis
import yaml
from schemathesis.config import SchemathesisConfig

root = Path(os.environ["OPENBANK_REPO_ROOT"])
METHODS = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}
EXPECTED = sum(
    1
    for item in yaml.safe_load(
        (root / "openbank-sca-service/src/main/resources/openapi.yaml").read_text()
    )["paths"].values()
    if isinstance(item, dict)
    for method in item
    if method.lower() in METHODS
)
config = SchemathesisConfig.discover()
schema = schemathesis.openapi.from_path(
    root / "openbank-sca-service/src/main/resources/openapi.yaml", config=config
)
operations = [result.ok() for result in schema.get_all_operations()]
assert len(operations) == EXPECTED
schema._build_state_machine(error_feedback=None, link_calibration=None, extra_data_source=None)
print("SCHEMATHESIS_HOOK_STATE_MACHINE_OK", len(operations), EXPECTED)
'''
        env = os.environ.copy()
        env['OPENBANK_REPO_ROOT'] = str(REPO_ROOT)
        env['SCHEMATHESIS_HOOKS'] = str(HOOK_FILE.resolve())
        result = subprocess.run(
            [sys.executable, '-c', code], env=env, text=True, capture_output=True, check=False
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn('SCHEMATHESIS_HOOK_STATE_MACHINE_OK', result.stdout)


if __name__ == '__main__':
    unittest.main()
