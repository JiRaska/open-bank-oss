#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Compile providerPactTest when the module has provider verification tests (#19370).
# The source set is its own Kotlin compilation: fixtures compiled by `test` are visible
# only as class output, so an `internal` fixture that `test` accepts fails here.
# Compilation needs no Pact Broker and does not run the verification tests.
# Modules with no *ProviderVerificationTest.kt (clients, libraries, consumer-only
# services) do not register this task and are skipped.
set -euo pipefail
: "${SERVICE:?SERVICE is required}"
case "$SERVICE" in
  */*|""|*..*)
    echo "SERVICE must be a module directory name" >&2
    exit 1
    ;;
esac
if [ ! -d "$SERVICE/src/test" ] || [ -z "$(find "$SERVICE/src/test" -name '*ProviderVerificationTest.kt' -print -quit)" ]; then
  echo "${SERVICE} has no *ProviderVerificationTest.kt; skipping providerPactTest compilation."
  exit 0
fi
./gradlew ":${SERVICE}:compileProviderPactTestKotlin" --build-cache --console=plain --stacktrace
