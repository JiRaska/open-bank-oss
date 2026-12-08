#!/usr/bin/env python3
"""Derive the Gradle modules whose TESTS read OTHER modules' source trees.

services-ci.yml builds a module on a PR only when a file under `^<module>/` changes.
A test that walks the fleet (`File("..").listFiles { it.name.startsWith("openbank-") }`)
or pins one sibling (`File("../openbank-x/...")`) has inputs OUTSIDE its own directory,
so the path filter cannot see them: #10010 added a dead-letter gauge to referral-service,
libs-runtime's OutboxDeadLetterAlertNamingTest never ran, and main went red (#11513).

The edges are DERIVED from the test sources, never hand-listed:

  (default)  print the modules owning a FLEET-SCANNING test (reads the repo root and
             filters on the `openbank-` prefix). These must build on any module change.
  --edges    print `<reader> <target>` pairs for tests that pin ONE sibling module by
             path. The reader must build when the target changes.
  --expand "<modules>"  print the modules to ADD to that build set (one per line), with a
             `Decision:` line per addition on stderr. Used by services-ci.yml.
  --input-paths-stdin  with --expand, read the filtered changed paths from stdin. A
             library's own src/test is removed by filter-lib-test-only-paths.py:
             with no remaining Gradle-module input, its test cannot change a
             sibling's source tree. Omit this flag to preserve conservative
             expansion for other callers.
  --self-test  known-positive + known-negative fixtures.

An empty fleet-scanner set on the real repo exits 1: today libs-runtime is one, so
empty means the probe broke, not that the fleet is clean.
"""
from __future__ import annotations

import hashlib
import re
import subprocess
import sys
import tempfile
from pathlib import Path

from runtime_resource_inputs import path_matches, resource_patterns

ROOT_READ = re.compile(r'(?:File|Path\.of|Paths\.get)\(\s*"\.\."\s*\)')
PREFIX_FILTER = re.compile(r'startsWith\(\s*"openbank-"\s*\)')
PINNED = re.compile(r'(?:File\(\s*"\.\./|Path\.of\(\s*"\.\.",\s*"|Paths\.get\(\s*"\.\.",\s*")(openbank-[a-z0-9-]+)')
DIRECT_FILE = re.compile(r'File\(\s*"\.\./(openbank-[^"]+)"\s*\)')
# Any string literal that names a repository path OUTSIDE the test's own module, however the
# test joins it: `File("../openbank-infra/gitops/components/pension/pension-service.yaml")`,
# `File(repoRoot(), "docs/adr/0039-ledger-as-golden-source-balance-as-projection.md")` after a
# parentFile walk, `Path.of("..", "openbank-contracts", ...)` — all carry the path as a literal.
# A bare top-level NON-module directory ("openbank-infra", "pacts", "docs") is a whole-tree read.
# A bare MODULE name is a service identifier, not a path, and is ignored; module trees are
# covered by PINNED edges and by the `^<module>/` fan-out. Measured 2026-11-04: without this,
# every change under openbank-infra/, docs/ or .github/ fell to the full-fleet fallback — about
# 20 PR branches with 86 queued builds each — while the tests that read those trees number 2-5.
REPO_PATH_LITERAL = re.compile(r'"((?:\.\./)*[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.*-]+)*)"')
# `Path.of("..", "openbank-infra", "gitops", "x.yaml")` carries the path as SEGMENTS: joined
# here, so the read is attributed to x.yaml and not to the whole openbank-infra tree.
SEGMENTED_PATH = re.compile(r'(?:Path\.of|Paths\.get|File)\(\s*((?:"[^"]*"\s*,\s*)+"[^"]*")\s*\)')
# `File(dir, "openbank-infra").isDirectory` probes for the repo root; it reads nothing.
EXISTENCE_PROBE = re.compile(r'"[A-Za-z0-9_.-]+"\s*\)\s*\.(?:isDirectory|isFile|exists\(\))')
# The NIO form of the same probe: `Files.isDirectory(Path.of("openbank-admin-ui"))` locates the
# repo root and reads nothing. Before this it was a whole-tree read of openbank-admin-ui, so every
# admin-ui PR built engagement-service, whose real input is the lion-quest JSON (TEMPLATE_PREFIX).
NIO_EXISTENCE_PROBE = re.compile(
    r'Files\.(?:isDirectory|exists|isRegularFile|notExists)\(\s*(?:Path\.of|Paths\.get|File)\(\s*"[A-Za-z0-9_.-]+"\s*\)\s*\)')
# A string TEMPLATE names its directory as a literal prefix: `"openbank-admin-ui/public/lion-quest/$theme.json"`
# reads every file under that directory. REPO_PATH_LITERAL cannot match across the `$`, so without
# this the read was visible only through the whole-tree probe above; narrowing one needs the other.
TEMPLATE_PREFIX = re.compile(r'"((?:\.\./)*[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*)/\$')
# `@TempDir root: Path` binds a JUnit temporary directory; `root.resolve("docs")` there builds a
# fixture and reads nothing in the repository. Only a name bound EXCLUSIVELY by @TempDir in the file
# qualifies (TEMPDIR_NAME minus OTHER_BINDING), so a shadowing `val root = repoRoot()` keeps the read.
TEMPDIR_NAME = re.compile(r'@TempDir\s+(?:(?:lateinit\s+)?(?:val|var)\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*:')
# A bare top-level DIRECTORY name is a whole-tree read only as the argument of a filesystem
# call: `File(root, "openbank-infra").walkTopDown()`. Elsewhere it is an identifier —
# `consumer = "openbank-admin-ui"` names a Pact party, and treating it as a path made every
# admin-ui PR build 22 JVM modules. A bare ROOT FILE name ("README.md") stays a read anywhere.
TREE_READ = re.compile(r'(?:File|Path\.of|Paths\.get|resolve)\(\s*(?:[^",()]+,\s*)?"([A-Za-z0-9_.-]+)"\s*\)')
MAIN_TREE_WALK = re.compile(r'File\(\s*module\s*,\s*"src/main/kotlin"\s*\)\.walkTopDown\(\)')
AUDITED_WALKER = "openbank-libs-runtime/src/test/kotlin/com/openbank/libs/observability/OutboxDeadLetterAlertNamingTest.kt"
AUDITED_WALKER_SHA256 = "939288f0fd99b9d85cb5d4c5f17f5f4af20a91f117408c62ccad47b7f2faf559"
KOTLIN_TREE = re.compile(r"^openbank-[^/]+(?:$|/src(?:$|/main(?:$|/kotlin(?:$|/))))")
TEST_SOURCE = re.compile(r"^openbank-[^/]+/src/test/")


def is_module(root: Path, name: str, cache: dict[str, bool] | None = None) -> bool:
    if cache is not None:
        if name not in cache:
            cache[name] = is_module(root, name)
        return cache[name]
    return (root / name / "build.gradle.kts").is_file() or (root / name / "build.gradle").is_file()


def external_tops(root: Path) -> tuple[set[str], set[str]]:
    """Top-level directories that are NOT Gradle modules, and root-level files."""
    dirs = {p.name for p in root.iterdir() if p.is_dir() and p.name != ".git" and not is_module(root, p.name)}
    files = {p.name for p in root.iterdir() if p.is_file()}
    return dirs, files


def tempdir_only_names(text: str) -> set[str]:
    """Identifiers bound ONLY as a JUnit @TempDir in this file (never by val/var/another param)."""
    names = set(TEMPDIR_NAME.findall(text))
    return {n for n in names
            if len(re.findall(r'(?:\b(?:val|var)\s+|[(,]\s*(?:@\w+\s+)*)' + re.escape(n) + r'\b\s*[:=]', text))
            == len(re.findall(r'@TempDir\s+(?:(?:lateinit\s+)?(?:val|var)\s+)?' + re.escape(n) + r'\s*:', text))}


def external_paths(text: str, module: str, tops: set[str], root_files: set[str], root: Path,
                   module_cache: dict[str, bool] | None = None, root_literal: re.Pattern[str] | None = None) -> set[str]:
    """Repository paths a source file references by literal, excluding its own module."""
    # Only reject ASCII text without a possible literal root or any path constructor.
    # Constructors retain the complete parser, including unusual/empty path segments.
    if (root_literal is not None and text.isascii() and not root_literal.search(text.lower())
            and not any(call in text for call in ("File(", "Path.of(", "Paths.get("))):
        return set()
    found: set[str] = set()
    literals: list[str] = []
    for m in SEGMENTED_PATH.finditer(text):
        literals.append("/".join(seg.strip().strip('"') for seg in m.group(1).split(",")))
    rest = SEGMENTED_PATH.sub(" ", text)
    rest = EXISTENCE_PROBE.sub(" ", rest)
    rest = NIO_EXISTENCE_PROBE.sub(" ", rest)
    for name in tempdir_only_names(text):
        rest = re.sub(r'\b' + re.escape(name) + r'\s*\.\s*resolve\(\s*"[^"]*"\s*\)', " ", rest)
    tree_reads = set(TREE_READ.findall(rest))
    literals += REPO_PATH_LITERAL.findall(rest)
    literals += TEMPLATE_PREFIX.findall(rest)
    for lit in literals:
        if "/" not in lit and lit not in root_files and lit not in tops:
            continue
        rel = lit
        while rel.startswith("../"):
            rel = rel[3:]
        rel = rel.rstrip("/")
        top = rel.split("/", 1)[0]
        if top == module:
            continue
        if rel in root_files or (top in tops and ("/" in rel or rel in tree_reads)):
            found.add(rel)
        elif "/" in rel and is_module(root, top, module_cache):
            found.add(rel)          # a file or directory inside another module
    return found


def audited_fleet_input(root: Path, paths: list[str]) -> bool:
    if not paths:
        return False
    if any(KOTLIN_TREE.match(path) for path in paths):
        return True
    # A link in the walked tree may alias a changed path anywhere in the checkout.
    try:
        index = subprocess.check_output(
            ["git", "-C", str(root), "ls-files", "--stage", "-z"], stderr=subprocess.DEVNULL,
        )
    except (OSError, subprocess.CalledProcessError):
        return True
    return any(
        entry.startswith(b"120000 ") and KOTLIN_TREE.match(entry.split(b"\t", 1)[1].decode("utf-8", "surrogateescape"))
        for entry in index.split(b"\0")
    )


def scan(root: Path) -> tuple[set[str], set[tuple[str, str]], set[tuple[str, str]], bool, bool]:
    fleet: set[str] = set()
    edges: set[tuple[str, str]] = set()
    direct: set[tuple[str, str]] = set()
    main_tree_only = True
    audited_walk_only = True
    tops, root_files = external_tops(root)
    # Cache only within this scan, including negative lookups; the next scan re-reads the tree.
    module_cache: dict[str, bool] = {}
    module_dirs = sorted(p for p in root.iterdir() if p.is_dir() and is_module(root, p.name, module_cache))
    modules = {p.name for p in module_dirs}
    # Literal-only reads need a known root or dot segment; constructors bypass this filter.
    # Lowercasing ASCII candidates also preserves aliases on case-insensitive filesystems.
    names = modules | tops | root_files
    root_literal = (re.compile(r'"(?:\.\.?(?=["/])|(?:' +
                              "|".join(re.escape(name.lower()) for name in sorted(names)) +
                              r')(?=["/]))') if all(name.isascii() for name in names) else None)
    for mod in module_dirs:
        # Gradle copies external files into a module's resources (prompts, shared fixtures).
        for build in (mod / "build.gradle.kts", mod / "build.gradle"):
            if build.is_file():
                btext = build.read_text(encoding="utf-8", errors="replace")
                for path in external_paths(btext, mod.name, tops, root_files, root, module_cache, root_literal):
                    direct.add((mod.name, path))
                for pattern in resource_patterns(btext):
                    direct.add((mod.name, pattern))
        test_dir = mod / "src" / "test"
        if not test_dir.is_dir():
            continue
        for f in test_dir.rglob("*"):
            if f.suffix not in (".kt", ".java") or not f.is_file():
                continue
            text = f.read_text(encoding="utf-8", errors="replace")
            if ROOT_READ.search(text) and PREFIX_FILTER.search(text):
                fleet.add(mod.name)
                audited_walk_only &= (
                    f.relative_to(root).as_posix() == AUDITED_WALKER
                    and hashlib.sha256(f.read_bytes()).hexdigest() == AUDITED_WALKER_SHA256
                )
                # Unknown traversal shape stays conservative on test-only changes.
                main_tree_only &= bool(MAIN_TREE_WALK.search(text)) and len(ROOT_READ.findall(text)) == 1
            for target in PINNED.findall(text):
                target = target.rstrip("-")
                if target != mod.name and is_module(root, target, module_cache):
                    edges.add((mod.name, target))
            for path in DIRECT_FILE.findall(text):
                direct.add((mod.name, path))
            for path in external_paths(text, mod.name, tops, root_files, root, module_cache, root_literal):
                direct.add((mod.name, path))
    return fleet, edges, direct, main_tree_only, audited_walk_only


def has_module_input(root: Path, paths: list[str], main_tree_only: bool = False) -> bool:
    """Whether a filtered path belongs to a real Gradle module, not docs or GitOps."""
    return any("/" in path and is_module(root, path.split("/", 1)[0])
               and not (main_tree_only and TEST_SOURCE.match(path)) for path in paths)


def direct_readers(direct: set[tuple[str, str]], paths: list[str]) -> set[str]:
    return {
        reader for reader, watched in direct
        if any(path_matches(path, watched.rstrip("/")) for path in paths)
    }


def self_test() -> int:
    with tempfile.TemporaryDirectory() as d:
        r = Path(d)

        def write(mod: str, rel: str, body: str) -> None:
            (r / mod).mkdir(parents=True, exist_ok=True)
            (r / mod / "build.gradle.kts").write_text("")
            p = r / mod / "src/test/kotlin" / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(body)

        write("openbank-scanner", "a/ScanTest.kt",
              'val m = File("..").listFiles { f -> f.name.startsWith("openbank-") }; '
              'File(module, "src/main/kotlin").walkTopDown()')
        write("openbank-pinner", "b/PinTest.kt",
              'val y = File("../openbank-target/src/main/resources/application.yaml")')
        write("openbank-target", "c/OwnTest.kt",
              'val z = File("src/main/kotlin/X.kt"); val s = "openbank-x".startsWith("openbank-")')
        write("openbank-infra-reader", "d/InfraTest.kt",
              'val i = File("../openbank-infra/gitops/x.yaml")')  # openbank-infra is not a module here
        (r / "openbank-infra" / "gitops").mkdir(parents=True)
        (r / "docs" / "adr").mkdir(parents=True)
        (r / "README.md").write_text("")
        write("openbank-walker", "e/WalkTest.kt",
              'val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }; '
              'val adr = File(root, "docs/adr/0001-x.md"); val readme = File(root, "README.md"); '
              'val name = "openbank-target"')  # a bare module NAME is not a path
        write("openbank-treewalker", "f/TreeTest.kt",
              'val tree = File(root, "openbank-infra").walkTopDown()')  # bare non-module dir = whole tree
        write("openbank-namer", "h/NameTest.kt",
              'val consumer = "openbank-infra"; val pact = "pacts/openbank-infra-openbank-namer.json"')  # identifiers, not reads
        write("openbank-segmenter", "g/SegTest.kt",
              'val y = Path.of("..", "openbank-infra", "gitops", "seg.yaml"); '
              'val marker = generateSequence(File("")) { it.parentFile }.first { File(it, "openbank-infra").isDirectory }')
        # NIO root probe + string template: the probe reads nothing, the template reads its directory.
        (r / "openbank-admin-ui" / "public" / "quest").mkdir(parents=True)
        (r / "toolbox").mkdir()
        write("openbank-nio-prober", "i/QuestTest.kt",
              'val root = if (Files.isDirectory(Path.of("openbank-admin-ui"))) Path.of("") else Path.of(".."); '
              'fun load(t: String) = Files.readString(root.resolve("openbank-admin-ui/public/quest/$t.json"))')
        write("openbank-nio-treereader", "j/TreeTest.kt",
              'val all = Files.walk(Path.of("openbank-admin-ui")).count()')  # a real whole-tree read
        # @TempDir fixtures write a fake checkout; a name that is ALSO bound otherwise keeps the read.
        write("openbank-tempdir-fixture", "k/FixtureTest.kt",
              'fun scan(@TempDir tempDir: Path) { tempDir.resolve("toolbox").createDirectories() }')
        write("openbank-tempdir-shadow", "l/ShadowTest.kt",
              'fun a(@TempDir root: Path) { root.resolve("toolbox") }; '
              'fun b() { val root = repoRoot(); root.resolve("toolbox").toFile().walkTopDown() }')
        (r / "openbank-copier").mkdir()
        (r / "openbank-copier" / "build.gradle.kts").write_text('from(rootProject.file("docs/prompts/x")) {}')
        (r / "openbank-resource-copier").mkdir()
        (r / "openbank-resource-copier" / "build.gradle.kts").write_text(
            'tasks.named<Copy>("processResources") { '
            'from(rootProject.file(".")) { include("openbank-*/governance.yaml") } }')
        fleet, edges, direct, main_tree_only, audited_walk_only = scan(r)
        ok = True
        if fleet != {"openbank-scanner"}:
            print(f"FAIL: fleet set {sorted(fleet)} != ['openbank-scanner']")
            ok = False
        if not main_tree_only:
            print("FAIL: known production-tree scanner was not recognized")
            ok = False
        if edges != {("openbank-pinner", "openbank-target")}:
            print(f"FAIL: edges {sorted(edges)} != [('openbank-pinner', 'openbank-target')]")
            ok = False
        if ("openbank-infra-reader", "openbank-infra/gitops/x.yaml") not in direct:
            print("FAIL: direct GitOps input was not discovered")
            ok = False
        if direct_readers(direct, ["openbank-infra/gitops/x.yaml"]) != {"openbank-infra-reader", "openbank-treewalker"}:
            print("FAIL: GitOps-only change must select its direct reader and the whole-tree reader, nothing else")
            ok = False
        if direct_readers(direct, ["openbank-infra/gitops/unrelated.yaml"]) != {"openbank-treewalker"}:
            print("FAIL: unrelated GitOps change must select only the whole-tree reader")
            ok = False
        if direct_readers(direct, ["docs/adr/0001-x.md"]) != {"openbank-walker"}:
            print(f"FAIL: parentFile-walk reader of docs/adr was not discovered: {sorted(direct_readers(direct, ['docs/adr/0001-x.md']))}")
            ok = False
        if direct_readers(direct, ["openbank-infra/gitops/seg.yaml"]) != {"openbank-segmenter", "openbank-treewalker"}:
            print(f"FAIL: segmented Path.of read was not attributed to its file: {sorted(direct_readers(direct, ['openbank-infra/gitops/seg.yaml']))}")
            ok = False
        if "openbank-segmenter" in direct_readers(direct, ["openbank-infra/aws/main.tf"]):
            print("FAIL: a repo-root existence probe was read as a whole-tree read")
            ok = False
        if "openbank-namer" in direct_readers(direct, ["openbank-infra/aws/main.tf"]):
            print("FAIL: a bare directory name used as an identifier was read as a whole-tree read")
            ok = False
        quest = direct_readers(direct, ["openbank-admin-ui/public/quest/bridge.json"])
        if "openbank-nio-prober" not in quest:
            print("FAIL: a string-template read of a directory was dropped (must select its reader)")
            ok = False
        if direct_readers(direct, ["openbank-admin-ui/package.json"]) & {"openbank-nio-prober"}:
            print("FAIL: Files.isDirectory(Path.of(..)) root probe was read as a whole-tree read")
            ok = False
        if "openbank-nio-treereader" not in direct_readers(direct, ["openbank-admin-ui/package.json"]):
            print("FAIL: a real Files.walk(Path.of(..)) whole-tree read was dropped")
            ok = False
        infra = direct_readers(direct, ["toolbox/run.sh"])
        if "openbank-tempdir-fixture" in infra:
            print("FAIL: a @TempDir fixture resolve was read as a repository read")
            ok = False
        if "openbank-tempdir-shadow" not in infra:
            print("FAIL: a name bound both as @TempDir and as a real root lost its repository read")
            ok = False
        if direct_readers(direct, ["README.md"]) != {"openbank-walker"}:
            print("FAIL: root-file reader was not discovered")
            ok = False
        if direct_readers(direct, ["docs/prompts/x/a.md"]) != {"openbank-copier"}:
            print("FAIL: build.gradle.kts resource copy was not discovered as a reader")
            ok = False
        if "openbank-resource-copier" not in direct_readers(direct, ["openbank-target/governance.yaml"]):
            print("FAIL: declared processResources glob did not select its image consumer")
            ok = False
        if "openbank-resource-copier" in direct_readers(direct, ["openbank-target/src/test/Unrelated.kt"]):
            print("FAIL: packaged-resource declaration selected an unrelated test input")
            ok = False
        if direct_readers(direct, [".github/scripts/check-x.py", "SECURITY.md", "docs/runbook.md"]):
            print("FAIL: a path no test names selected a reader")
            ok = False
        if any(t == "openbank-target" for _, t in edges if _ == "openbank-walker") or ("openbank-walker", "openbank-target") in direct:
            print("FAIL: a bare module name literal was read as a path")
            ok = False
        cases = [
            ([], False),
            (["docs/runbook.md", "openbank-infra/gitops/x.yaml"], False),
            (["openbank-target/src/main/kotlin/X.kt"], True),
            (["openbank-target/src/test/kotlin/XTest.kt"], True),
        ]
        for paths, want in cases:
            if has_module_input(r, paths) != want:
                print(f"FAIL: module input for {paths} != {want}")
                ok = False
        if has_module_input(r, ["openbank-target/src/test/kotlin/XTest.kt"], main_tree_only):
            print("FAIL: test-only change selected a production-tree scanner")
            ok = False
        if not has_module_input(r, ["openbank-target/src/test/kotlin/XTest.kt"], False):
            print("FAIL: unknown scanner shape did not fail closed")
            ok = False
        # A scan-local cache must observe a module being introduced, then removed.
        (r / "openbank-late").mkdir()
        write("openbank-pinner", "b/Late.kt", 'val x = File("../openbank-late/src/main/X.kt")')
        edge = ("openbank-pinner", "openbank-late")
        before = edge in scan(r)[1]
        (r / "openbank-late" / "build.gradle").write_text("")
        introduced = edge in scan(r)[1]
        (r / "openbank-late" / "build.gradle").unlink()
        removed = edge in scan(r)[1]
        if (before, introduced, removed) != (False, True, False):
            print("FAIL: module existence leaked between scans")
            ok = False
        # Root prefixes are escaped, while dot segments and filesystem case semantics survive.
        (r / "odd+[root]").mkdir()
        (r / "build.gradle.kts").write_text("")
        write("openbank-pinner", "b/Paths.kt",
              'val x = Path.of("odd+[root]", "guard.txt"); val y = File("./build.gradle.kts"); '
              'val z = File(root, "OPENBANK-TARGET/src/main/X.kt")')
        # Separate files: another recognized path must not mask a broken constructor bypass.
        for name, expression in [("Absolute", 'Path.of("/tmp", "guard.txt")'),
                                 ("Empty", 'Path.of("", "guard.txt")'),
                                 ("Comma", 'Path.of("docs,foo", "guard.txt")')]:
            write("openbank-pinner", f"b/{name}.kt", f"val x = {expression}")
        paths = scan(r)[2]
        expected = {("openbank-pinner", "odd+[root]/guard.txt"),
                    ("openbank-pinner", "./build.gradle.kts"),
                    ("openbank-pinner", "/tmp/guard.txt"), ("openbank-pinner", "/guard.txt"),
                    ("openbank-pinner", "docs/foo/guard.txt")}
        alias = ("openbank-pinner", "OPENBANK-TARGET/src/main/X.kt")
        if not expected <= paths or (alias in paths) != is_module(r, "OPENBANK-TARGET"):
            print("FAIL: root-prefix filter changed relative, escaped or case-alias paths")
            ok = False
    print("self-test:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return self_test()
    root = Path(__file__).resolve().parents[2]
    fleet, edges, direct, main_tree_only, audited_walk_only = scan(root)
    if "--expand" in argv:
        if not fleet:
            print("ERROR: empty fleet-scanner set; the probe is broken.", file=sys.stderr)
            return 1
        paths = [line.strip() for line in sys.stdin if line.strip()] if "--input-paths-stdin" in argv else []
        raw_paths = paths
        if "--filter-lib-test-only" in argv:
            filtered = subprocess.check_output(
                [sys.executable, str(root / ".github/scripts/filter-lib-test-only-paths.py")],
                input="".join(path + "\n" for path in raw_paths),
                text=True,
            )
            paths = filtered.splitlines()
        module_input = has_module_input(root, paths, main_tree_only) if "--input-paths-stdin" in argv else True
        changed = set(argv[argv.index("--expand") + 1].split())
        added: list[str] = []
        fleet_input = (
            audited_fleet_input(root, raw_paths)
            if "--input-paths-stdin" in argv and audited_walk_only
            else module_input
        )
        if fleet_input:
            for m in sorted(fleet):
                if m not in changed:
                    reason = "changed scanner input" if audited_walk_only else "module change"
                    print(f"Decision: {reason} -> add fleet-scanning test module {m} (#11513).", file=sys.stderr)
                    added.append(m)
        if module_input:
            for reader, target in sorted(edges):
                if target in changed and reader not in changed and reader not in added:
                    print(f"Decision: {target} changed -> add {reader} (its tests read {target}'s tree).", file=sys.stderr)
                    added.append(reader)
        for reader in sorted(direct_readers(direct, paths)):
            if reader not in changed and reader not in added:
                print(f"Decision: changed direct test input -> add {reader}.", file=sys.stderr)
                added.append(reader)
        if module_input and not fleet_input:
            print("Decision: no changed input for the audited fleet scanner.", file=sys.stderr)
        if not module_input and not added:
            print("Decision: no changed module or direct test input after filtering; "
                  "skip cross-module readers.", file=sys.stderr)
        for m in added:
            print(m)
        return 0
    if "--edges" in argv:
        for reader, target in sorted(edges):
            print(reader, target)
        return 0
    if not fleet:
        print("ERROR: no fleet-scanning test found; the probe is broken "
              "(openbank-libs-runtime's OutboxDeadLetterAlertNamingTest must match).", file=sys.stderr)
        return 1
    for m in sorted(fleet):
        print(m)
    print(f"SUBJECTS={len(fleet)}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
