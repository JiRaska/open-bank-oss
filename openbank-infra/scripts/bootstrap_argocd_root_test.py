# SPDX-License-Identifier: Apache-2.0
"""Run bootstrap-argocd-root.sh with the real kubectl against an in-memory API server."""
import contextlib
import copy
import http.server
import json
import os
import pathlib
import subprocess
import tempfile
import threading
import unittest

import yaml

HERE = pathlib.Path(__file__).resolve().parent
SCRIPT = HERE / "bootstrap-argocd-root.sh"
MANIFEST = HERE.parent / "gitops/bootstrap/root-app.yaml"
GROUP = "/apis/argoproj.io/v1alpha1"
ITEM = GROUP + "/namespaces/argocd/applications/root"


def desired():
    return yaml.safe_load(MANIFEST.read_text(encoding="utf-8"))


def merge(old, new):
    if not (isinstance(old, dict) and isinstance(new, dict)):
        return copy.deepcopy(new)
    return {**old, **{key: merge(old.get(key), value) for key, value in new.items()}}


class FakeApi:
    """Serves one Application and records every request that is not a GET."""

    def __init__(self, live=None, broken=None):
        self.live, self.broken, self.writes, self.created = live, broken, [], 0

    def write(self, verb, path, body):
        self.writes.append(verb)
        if self.broken:
            return self.status(500, "InternalError", self.broken)
        if verb == "POST":
            if self.live:
                return self.status(409, "AlreadyExists", 'applications.argoproj.io "root" already exists')
            self.created += 1
            self.live = merge(body, {"metadata": {"uid": f"uid-{self.created}", "resourceVersion": "1"}})
            return 201, self.live
        if verb == "DELETE":
            gone, self.live = self.live, None
            return 200, gone or self.status(404, "NotFound")[1]
        self.live = merge(self.live or {}, body)  # PATCH and PUT
        self.live["metadata"].setdefault("uid", "uid-patched")
        self.live["metadata"]["resourceVersion"] = str(len(self.writes) + 1)
        return 200, self.live

    def read(self, path):
        path = path.split("?")[0]
        if path == "/api":
            return 200, {"kind": "APIVersions", "versions": ["v1"]}
        if path == "/apis":
            version = {"groupVersion": "argoproj.io/v1alpha1", "version": "v1alpha1"}
            return 200, {"kind": "APIGroupList", "apiVersion": "v1", "groups": [
                {"name": "argoproj.io", "versions": [version], "preferredVersion": version}]}
        if path == "/version":
            return 200, {"major": "1", "minor": "36", "gitVersion": "v1.36.5"}
        if path in ("/api/v1", GROUP):
            resources = [] if path == "/api/v1" else [{
                "name": "applications", "singularName": "application", "namespaced": True,
                "kind": "Application", "verbs": ["create", "delete", "get", "patch", "update"]}]
            return 200, {"kind": "APIResourceList", "apiVersion": "v1",
                         "groupVersion": path.split("/", 2)[-1], "resources": resources}
        if path == ITEM and self.live:
            return 200, self.live
        return self.status(404, "NotFound")

    @staticmethod
    def status(code, reason, message=None):
        return code, {"kind": "Status", "apiVersion": "v1", "status": "Failure", "code": code,
                      "reason": reason, "message": message or f"applications \"root\": {reason}"}

    @contextlib.contextmanager
    def serve(self):
        api = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def reply(self):
                body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                if self.command == "GET":
                    code, data = api.read(self.path)
                else:
                    code, data = api.write(self.command, self.path, yaml.safe_load(body) if body else {})
                raw = json.dumps(data).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            do_GET = do_POST = do_PATCH = do_PUT = do_DELETE = reply

            def log_message(self, *_):
                pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            server.server_close()


def paused():
    live = desired()
    live["metadata"].update(uid="uid-live", resourceVersion="7")
    live["spec"]["syncPolicy"] = {"syncOptions": ["RespectIgnoreDifferences=true"]}
    live["spec"]["ignoreDifferences"] = [{"kind": "Application", "name": "agent", "jsonPointers": ["/spec/syncPolicy"]}]
    return live


class BootstrapTest(unittest.TestCase):
    def run_script(self, api):
        with api.serve() as url, tempfile.TemporaryDirectory() as home:
            config = pathlib.Path(home) / "config"
            config.write_text(json.dumps({
                "apiVersion": "v1", "kind": "Config",
                "clusters": [{"name": "fake", "cluster": {"server": url}}],
                "users": [{"name": "fake", "user": {}}],
                "contexts": [{"name": "fake", "context": {"cluster": "fake", "user": "fake"}}]}))
            env = {"PATH": os.environ["PATH"], "HOME": home, "KUBECONFIG": str(config)}
            return subprocess.run(["bash", str(SCRIPT), "fake"], env=env, capture_output=True,
                                  text=True, timeout=60, check=False)

    def test_new_cluster_gets_root_as_declared(self):
        api = FakeApi()
        result = self.run_script(api)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(api.writes, ["POST"])
        self.assertEqual(api.live["spec"], desired()["spec"])

    def test_existing_paused_root_is_not_changed(self):
        api = FakeApi(paused())
        before = json.dumps(api.live)
        result = self.run_script(api)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("nothing was changed", result.stdout)
        self.assertEqual(api.writes, ["POST"])
        self.assertEqual(json.dumps(api.live), before)

    def test_other_errors_fail(self):
        for message in ("storage is down", 'webhook failed: (AlreadyExists) lease "x" already exists'):
            with self.subTest(message=message):
                api = FakeApi(broken=message)
                self.assertNotEqual(self.run_script(api).returncode, 0)
                self.assertIsNone(api.live)


if __name__ == "__main__":
    unittest.main()
