#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The Argo CD root Application is created once by a script and never managed by OpenTofu.

`gitops/bootstrap/root-app.yaml` declares automated sync with prune and selfHeal, and root's
finalizer cascades to every Application. An OpenTofu resource for it can write that sync
policy back over a paused root, or delete root on a replacement; lifecycle settings such as
ignore_changes do not prevent either. So this check requires:

1. No OpenTofu code names the manifest or its directory, declares `argocd_root_app`, or
   declares an Application called root inline. Naming the file is enough to fail, which
   covers a second resource that reads it through a local, and any count or lifecycle.
2. sandbox-platform keeps `removed { from = kubectl_manifest.argocd_root_app }` with
   `destroy = false`. Without it, a state that still holds the resource would destroy root.
3. The bootstrap script only creates, and no script or document says to apply the manifest.
"""
import argparse
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
PLATFORM = "openbank-infra/aws/envs/sandbox-platform/"
SCRIPT = "openbank-infra/scripts/bootstrap-argocd-root.sh"
ADDRESS = "kubectl_manifest.argocd_root_app"
TOKEN = re.compile(r'"(?:\\.|[^"\\\n])*"|#[^\n]*|//[^\n]*|/\*.*?\*/', re.S)
FORBIDDEN = {
    "names root-app.yaml": re.compile(r"root-app\.ya?ml"),
    "reads gitops/bootstrap": re.compile(r"gitops/bootstrap"),
    "declares argocd_root_app": re.compile(r'(?m)^\s*(?:resource|data)\s+"[^"]+"\s+"argocd_root_app"'),
    "declares an Application named root": re.compile(
        r'kind"?\s*[=:]\s*"?Application\b(?:(?!\n(?:resource|---)).){0,400}?\bname"?\s*[=:]\s*"?root"?\s*(?:\n|,|})', re.S),
}
REMOVED = re.compile(
    r"(?m)^\s*removed\s*\{\s*from\s*=\s*" + re.escape(ADDRESS)
    + r"\s+lifecycle\s*\{\s*destroy\s*=\s*false\s*\}\s*\}")
CREATE = 'kubectl --context "$context" create --validate=false -f "$manifest"'
WRITES = re.compile(r"\bkubectl\b[^\n]*\s(?:apply|replace|patch|edit|delete)\b[^\n]*root-app\.ya?ml")


def strip_comments(text):
    return TOKEN.sub(lambda m: m[0] if m[0].startswith('"') else " ", text)


def check(files, script, docs):
    """files: OpenTofu text by path; script: bootstrap script or None; docs: other text by path."""
    found = []
    for path, text in files.items():
        code = strip_comments(text)
        found += [f"{path}: {what}" for what, pattern in FORBIDDEN.items() if pattern.search(code)]
    platform = "\n".join(strip_comments(t) for p, t in files.items() if p.startswith(PLATFORM))
    if not REMOVED.search(platform):
        found.append(f"{PLATFORM}: needs removed {{ from = {ADDRESS} }} with lifecycle {{ destroy = false }}")
    if script is None:
        found.append(f"{SCRIPT}: missing")
    else:
        # Compare the whole command: parsing flags to find the verb misses forms like --context=x.
        code = re.sub(r"(?m)^\s*#.*$", "", script)
        if code.count("kubectl") != 1 or CREATE not in code:
            found.append(f"{SCRIPT}: must contain exactly one kubectl call: {CREATE}")
    found += [f"{path}: tells the reader to change root from root-app.yaml; use {SCRIPT}"
              for path, text in docs.items() if WRITES.search(text.replace("\\\n", " "))]
    return found


def self_test():
    good = f"removed {{\n  from = {ADDRESS}\n\n  lifecycle {{\n    destroy = false\n  }}\n}}\n"
    script = CREATE + "\n"
    path = '"${path.module}/../../../gitops/bootstrap/root-app.yaml"'
    resource = 'resource "kubectl_manifest" "%s" {\n  yaml_body = %s\n%s}\n'
    inline = ('resource "kubernetes_manifest" "seed" {\n  manifest = {\n    kind = "Application"\n'
              '    metadata = {\n      name = "%s"\n    }\n  }\n}\n')
    cases = [
        ("new design", good, script, "", 0),
        ("no removed block", "", script, "", 1),
        ("removed block destroys", good.replace("false", "true"), script, "", 1),
        ("removed block without lifecycle", f"removed {{\n  from = {ADDRESS}\n}}\n", script, "", 1),
        ("removed block commented out", re.sub("(?m)^", "# ", good), script, "", 1),
        ("resource is back", good + resource % ("argocd_root_app", f"file({path})", ""), script, "", 1),
        ("ignore_changes = all", good + resource % (
            "seed", f"file({path})", "  lifecycle {\n    ignore_changes = all\n  }\n"), script, "", 1),
        ("count = 0", good + resource % ("argocd_root_app", "local.x", "  count = 0\n"), script, "", 1),
        ("replace_triggered_by", good + resource % (
            "argocd_root_app", "local.x",
            "  lifecycle {\n    replace_triggered_by = [terraform_data.x]\n  }\n"), script, "", 1),
        ("second resource through a local", good + f"locals {{\n  seed = file({path})\n}}\n"
         + resource % ("other", "local.seed", ""), script, "", 1),
        ("path split over two locals", good + 'locals {\n  dir = "../gitops/bootstrap"\n}\n', script, "", 1),
        ("inline Application root", good + inline % "root", script, "", 1),
        ("inline Application, other name", good + inline % "demo", script, "", 0),
        ("manifest only in a comment", good + "# root-app.yaml\n", script, "", 0),
        ("script applies", good, script.replace("create", "apply"), "", 1),
        ("script also patches", good, script + "kubectl patch app root\n", "", 1),
        ("script applies with --context=", good, 'kubectl --context="$context" apply -f "$manifest"\n', "", 1),
        ("apply in the error branch", good,
         f"if ! {CREATE}; then\n  kubectl --context=x apply -f y\nfi\n", "", 1),
        ("kubectl through a variable", good, script + 'k=kubectl\n"$k" apply -f y\n', "", 1),
        ("script missing", good, None, "", 1),
        ("document says apply", good, script, "kubectl apply -f x/root-app.yaml", 1),
        ("document says create", good, script, "never kubectl-apply root-app.yaml", 0),
    ]
    failed = []
    for name, code, body, doc, bad in cases:
        if bool(check({PLATFORM + "main.tf": code}, body, {"README.md": doc})) != bool(bad):
            failed.append(name)
            print(f"self-test FAIL: {name}")
    print(f"self-test: {len(cases) - len(failed)}/{len(cases)} cases passed")
    return 1 if failed else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    if parser.parse_args().self_test:
        return self_test()
    tracked = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, capture_output=True, text=True,
                             check=True).stdout.split("\0")
    read = lambda p: (ROOT / p).read_text(encoding="utf-8", errors="replace")
    files = {p: read(p) for p in tracked if re.search(r"\.(tf|tofu)(\.json)?$", p) and (ROOT / p).is_file()}
    docs = {p: read(p) for p in tracked if re.search(r"\.(md|sh|ya?ml)$", p) and (ROOT / p).is_file()}
    script = read(SCRIPT) if (ROOT / SCRIPT).is_file() else None
    found = check(files, script, docs)
    print(f"SUBJECTS={len(files)}  # OpenTofu files")
    for item in found:
        print(f"::error::{item}")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
