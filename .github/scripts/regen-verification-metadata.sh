#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Regenerate gradle/verification-metadata.xml for a Dependabot bump WITHOUT compiling.
#
# Two phases, each its own Gradle invocation so the JVM heap is released in between and
# every phase stays inside 8g on a 16 GB runner (a single invocation of both thrashes
# the heap and never finishes):
#
#   1. OpenBankResolveAllArtifacts over the whole fleet: every external artifact of every
#      resolvable configuration and buildscript classpath; fails on anything unresolvable.
#   2. quarkusDependenciesBuild + cyclonedxBom in batches of modules: they resolve the
#      POMs / Gradle module files that phase 1 does not (Quarkus platform BOM resolution,
#      the CycloneDX effective model). -x keeps the compilers out of the graph.
#
# Usage: regen-verification-metadata.sh   (from the repository root)
set -euo pipefail

BATCH="${BATCH:-8}"
INIT=.github/scripts/resolve-all-artifacts.init.gradle
COMMON=(--write-verification-metadata sha256 --continue --no-daemon --max-workers=2
        -q -Dorg.gradle.jvmargs=-Xmx8g)
EXCLUDE=(-x compileKotlin -x compileJava -x openApiGenerate -x jar)
export GRADLE_OPTS="${GRADLE_OPTS:--Xmx1g}"

echo "::group::phase 1: resolve every external artifact"
./gradlew -I "$INIT" OpenBankResolveAllArtifacts "${COMMON[@]}"
echo "::endgroup::"

# One ":module:task" per line, using the same plugin detection as the completeness gate.
targets="$(python3 - <<'PY'
import importlib.util, pathlib
spec = importlib.util.spec_from_file_location(
    "c", ".github/scripts/check-verification-metadata-complete.py")
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
for d in sorted(p for p in pathlib.Path(".").glob("openbank-*") if (p / "build.gradle.kts").is_file()):
    for task in mod.tasks_for(d.name):
        if task != "testClasses":
            print(f":{d.name}:{task}")
PY
)"
[ -n "$targets" ] || { echo "::error::no quarkus/sbom targets found"; exit 1; }

modules="$(printf '%s\n' "$targets" | cut -d: -f2 | sort -u)"
batch=()
n=0
run_batch() {
  [ "${#batch[@]}" -gt 0 ] || return 0
  tasks=()
  for m in "${batch[@]}"; do
    while IFS= read -r t; do tasks+=("$t"); done < <(printf '%s\n' "$targets" | grep "^:$m:")
  done
  echo "::group::phase 2: ${batch[*]}"
  ./gradlew "${tasks[@]}" "${EXCLUDE[@]}" "${COMMON[@]}"
  echo "::endgroup::"
  batch=(); n=0
}
while IFS= read -r m; do
  batch+=("$m"); n=$((n + 1))
  [ "$n" -lt "$BATCH" ] || run_batch
done <<< "$modules"
run_batch
