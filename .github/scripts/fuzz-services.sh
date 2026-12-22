#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Runs schemathesis against each service in $SERVICES, two passes per service (auth ON, auth
# OFF), and reports what each pass actually exercised. Extracted from .github/workflows/api-fuzz.yml
# (issue #5884): the inline `run:` script had grown to 19973 chars, past GitHub's undocumented
# per-step limit (measured ~20 KiB, see check-workflow-run-step-size.py). GitHub does not report
# that as a size error — it makes the WHOLE workflow file unparseable, every run showing zero jobs
# with no error message, until the offending commit is reverted. Prose belongs here, in the
# script's own header, not scattered as workflow comments that count against that limit.
#
# Env vars expected (all set by the calling job's `env:` block):
#   SERVICES          space-separated list of service module paths to fuzz
#   POSTGRES_PASSWORD throwaway password for the job-local postgres container
#   MAX_EXAMPLES       hypothesis examples per endpoint
#
# ── Derivation, not a hand-kept table ──────────────────────────────────────────────────────────
# Port, DB name and datasource username are all derived from each service's own application.yaml
# rather than listed here, because a hand-kept table is exactly the thing this lane has repeatedly
# found rotted: the username is often a Quarkus config EXPRESSION
# (`${POSTGRES_USER:openbank}` / `"${QUARKUS_DATASOURCE_USERNAME:openbank_settlement}"`), and taken
# verbatim it was handed to `docker run -e POSTGRES_USER=` and then `pg_isready -U`, which can
# never succeed — both services died on "postgres never became ready" and had NEVER been fuzzed,
# silently, while the job list showed them as covered (#5714). Resolve the expression to its
# default here, which is exactly what the %dev profile resolves it to (none of these vars are set
# in this job).
#
# Redis is likewise DERIVED from whether the service's config references it (31 of ~50 do — the
# idempotency store and rate-limit counters) rather than listed here. The auth-ON pass never
# needed it: a 403 fires before the handler touches any dependency, so that pass has been
# accidentally immune to missing infrastructure for its whole life. The auth-OFF pass is NOT
# immune, and that is the single thing that decides whether it can be trusted. Measured while
# prototyping it: with Redis absent, `PATCH /api/v1/consents/approvals/{id}` answers 500
# (`AnnotatedConnectException: Connection refused: localhost/127.0.0.1:6379`), indistinguishable
# from a real finding at the schemathesis layer; with Redis up the same request answers 404,
# correctly. A missing dependency must never be able to masquerade as a server-error finding on
# the control that exists to surface real ones.
#
# The Temporal worker flag is likewise DERIVED from each registrar's own @ConfigProperty
# (`grep ...worker.enabled`) rather than listed here: six services register a Temporal worker at
# StartupEvent, there is no Temporal in this job, and the gRPC channel to temporal-frontend:7233 is
# refused — transaction-service failed outright while lending, sepa-payment and domestic-payment
# retried past the boot deadline. Four money-path services were once reported as fuzz failures for
# an absent dependency, which is not a finding about their HTTP surface, and it drowned the one
# real finding in the same run (consent-service, #5711). Every registrar already has the switch
# (because @QuarkusTest needs it too). Since the `temporal-worker-switch-naming` gate the names
# also follow one convention — `openbank.<service>.worker.enabled` — so this derivation is now
# uniform rather than a per-service list: openbank.transaction.worker.enabled,
# openbank.domestic.worker.enabled, openbank.sepa.worker.enabled,
# openbank.campaign.worker.enabled, openbank.settlement.worker.enabled,
# openbank.lending.worker.enabled (lending renamed from `lending.origination.worker.enabled`,
# the one pre-convention name).
#
# ── Two passes, both must pass ─────────────────────────────────────────────────────────────────
# Pass 1 (auth ON) is what this lane has always done: every endpoint behind @RolesAllowed must
# answer 401/403, so an endpoint that LOSES its annotation starts answering 2xx to anonymous
# traffic and shows up here.
#
# Pass 2 (auth OFF) exists because pass 1 barely tests anything. Measured across the full fleet on
# run 32348238171 — 26/26 green — by counting each job's own `Selected: N/M` against its
# `Authentication failed: N operations`: 306 operations selected, 302 auth-blocked, 4 ACTUALLY
# exercised (1.3%), 24 of 26 services with zero unauthenticated surface. Both real 5xx this lane
# has ever found came from the 3 non-blocked operations on consent-service — its entire yield to
# date came from 1.3% of the surface it reports on. A green was being read as "fuzzed" when it
# meant "authenticated" (#5769).
#
# `quarkus.security.auth.enabled-in-dev-mode` is a built-in dev-mode switch: no dependency, no
# service edit, no realm import. The alternative tried — basic auth with embedded users — is worse
# than useless: the config is accepted while no IdentityProvider is on the classpath, so EVERY
# request answers 500 (`BasicAuthenticationMechanism requires one or more IdentityProviders`).
# Making that work needs an elytron extension on ~26 money-path classpaths, a security-surface
# change rather than a harness one.
#
# `authz.enforce` goes off alongside authentication, because the two are one decision, not two:
# AuthorizeInterceptor fails CLOSED when the PDP is unreachable (ADR-0034), and no OPA sidecar runs
# in this job, so pass 2 without this override produced 66 of 83 "server errors" that were nothing
# of the kind (`[503] POLICY_DECISION_POINT_UNAVAILABLE: policy decision point unavailable: OPA
# call failed: null`) — correct behaviour, wrongly counted. Pass 1 never saw it because a 401/403
# fires before the interceptor is reached, the same accidental immunity that hid the Redis
# dependency, shown by a full-fleet run (32360573944). `%test` already makes exactly this override
# for exactly this reason ("OPA is not present in a test JVM"); %dev keeps the deployed default of
# AUTHZ_ENFORCE:true, so the fuzz JVM needs it explicitly.
#
# That "pass 1 never reaches the interceptor" immunity ended the day psd2-service entered the
# fleet scope (#9257): its anonymous-grant endpoints (the eIDAS/mTLS model — gate
# `psd2-anonymous-grant-stays-behind-eidas-mtls`) pass authN UNAUTHENTICATED by design and DO
# reach AuthorizeInterceptor, which then fails closed with the same 503 when no sidecar answers.
# Measured on psd2's first fleet run, 34268765822: 28/29 jobs green, psd2 failed with exactly 12
# schemathesis failures, every one
# `[503] POLICY_DECISION_POINT_UNAVAILABLE: policy decision point unavailable: OPA call failed:
# null` — a harness gap, not an HTTP-surface finding. The harness therefore stubs OPA itself with
# an allow decision (see the OPA stub comment in the body); pass 1's authN property is unchanged
# because authenticated endpoints still 401 before the interceptor, and only endpoints whose
# authn passes reach the now-allowing PDP.
#
# So pass 2 tests neither authentication nor authorization, by design — both are pass 1's job. What
# is left is the only thing pass 2 claims: does a handler answer 5xx to input it should reject with
# a 4xx.
#
# What pass 2 does NOT test is authorization by design; that property is pass 1's job, which is why
# both run and both must pass rather than one replacing the other.
#
# ── Dev services OFF ──────────────────────────────────────────────────────────────────────────
# Quarkus dev mode starts a container for anything it believes unconfigured, and on a cold hosted
# runner the PULL is what blows the readiness window. That is the whole of #6492: every scheduled
# run from 2026-08-04 to 2026-08-20 failed, 5-11 jobs each, in a different combination every time
# — and not one of those jobs had failed. They had not finished. Run 32336553304's sca-service was
# mid-`Extracting 583.8MB/638.7MB` of docker.io/grafana/otel-lgtm at the second the 180s loop gave
# up, having pulled testcontainers/ryuk and apache/kafka-native first. None of the three is
# reachable from the fuzzed HTTP surface. The shifting failure set was never a signal about any
# service; it was which jobs happened to lose the race to Docker Hub that morning.
#
# Everything this lane needs is provisioned explicitly above (postgres, redis) and already
# suppresses its own dev service by config — the boot log says so per component ("Not starting Dev
# Services for default datasource as it has explicit configuration"). What was left was an
# observability stack and a Kafka broker, pulled on every one of ~26 jobs, for nothing.
#
# The identical fix landed on the AUTHENTICATED lane on 2026-08-14 (#4703, api-fuzz-authenticated.yml)
# and was never carried across to this one; the two lanes had drifted for eighteen days with the
# unauthenticated one — the surface reachable without a credential — reporting nothing at all.
#
# ── The exception census ───────────────────────────────────────────────────────────────────────
# schemathesis reports "Server error: N" with a generic INTERNAL_ERROR body, so the count alone
# cannot distinguish a defect from a dependency this job does not run — three different
# dependencies have now masqueraded as findings here (Redis, OPA, an OIDC client fetching a token
# from an absent Keycloak). Two of those were first reported as defects and had to be withdrawn;
# the fix was reading the exception classes out of the boot log, done here so the next reader sees
# it in the failure output instead of downloading artifacts and correlating by hand.
#
# Deliberately NOT filtered or suppressed: an OidcClientException here does not prove the finding
# beside it is environmental (run 32364265056: balance-service logged 2 of those AND 4 genuine
# DataExceptions; ledger-service 2 alongside a real NullPointerException). The census informs
# triage; it does not perform it, and must never become an exclusion rule that quietly drops a real
# finding sharing a service with an absent dependency.
#
# The grep matches every ERROR-logged exception class, not only the literal string "Unhandled
# exception" printed by GenericExceptionMapper — the first version matched that phrase and went
# blind the moment an exception GAINED a mapper (run 32501086843: dispute/interest/sdd showed an
# empty census while 78 exceptions had in fact been thrown, mapped and ERROR-logged by new
# persistence mappers, #6240). ANSI colour is stripped BEFORE filtering on level, because the
# runner's log has escape codes interleaved and ` ERROR ` does not match literally before that. The
# trailing `:` in the exception pattern is what separates a real `FQCN: message` from a LOGGER NAME
# (`[co.op.li.ap.er.GenericExceptionMapper]` otherwise matches as `GenericException`).
#
# The census is built into a variable, then tested — not `if <pipeline>; then <same pipeline>`.
# That earlier shape failed SILENTLY under `set -uo pipefail`: the boot log is tens of megabytes,
# `grep -q` exits on its first match, closing the pipe; `sed` takes SIGPIPE and dies 141; pipefail
# makes 141 the pipeline's status; the `if` then read "no errors" for a log full of them (run
# 32503175988 printed `Selected: 19/19` for dispute-service and no census at all, while its
# artifact held 53 ERROR lines).
set -uo pipefail

# ── Boot-failure classification (see "Dev services OFF" above) ─────────────────────────────────
# Extracted so it can be exercised directly: `fuzz-services.sh --self-test` feeds it one log that
# MUST be called a crash and one that MUST NOT be, and checks what it prints. A diagnostic nobody
# has run against a known-positive is decoration.
# What Gradle prints when an upstream repository refuses or drops a download. Deliberately NOT the
# bare "Could not resolve": a coordinate that does not exist prints that too, and it is a real
# defect in the change, not weather.
# Gradle prints a timeout or a reset on the line AFTER `Could not GET`, so that line alone counts.
# The status line alone does not count: an application can log the same words about its own feed.
DEP_FETCH_FAILURE="Could not (GET|HEAD) '"
DEP_FETCH_CAUSE="${DEP_FETCH_FAILURE}|Received status code [0-9]+ from server"

classify_boot_failure () {
  local svc="$1" label="$2" BOOTLOG="$3" waited="$4"
  # A dependency the build could not download also prints BUILD FAILED, but the application never
  # started, so it says nothing about the service. Measured on run 50277635464: lending-service was
  # reported as "a finding about the service" for an HTTP 429 from Maven Central.
  # A start failure always wins: once the application ran, the download is not the story.
  if ! grep -aqE 'Failed to start (application|quarkus)|FATAL: ' "${BOOTLOG}" 2>/dev/null \
    && grep -aqE "${DEP_FETCH_FAILURE}" "${BOOTLOG}" 2>/dev/null; then
    echo "::error::[${svc}] DEPENDENCY DOWNLOAD FAILED before boot (${label}) — HARNESS ERROR, the application was never started; nothing here is a finding about the service"
    grep -aE "${DEP_FETCH_CAUSE}" "${BOOTLOG}" 2>/dev/null | head -3 || true
    return
  fi
  local CRASH
  CRASH="$(grep -aE 'Failed to start (application|quarkus)|FATAL: |BUILD FAILED' "${BOOTLOG}" 2>/dev/null | head -3 || true)"
  if [ -n "${CRASH}" ]; then
    echo "::error::[${svc}] CRASHED during boot (${label}) — the application failed to start; this is a finding about the service, not the harness"
    printf '%s\n' "${CRASH}"
    # The cause chain, not the last 50 lines: a boot log's tail is whatever it happened to be
    # doing, which for years was docker-pull progress.
    grep -aE 'Caused by:' "${BOOTLOG}" 2>/dev/null | head -5 || true
  else
    echo "::error::[${svc}] DID NOT FINISH booting within ${waited}s (${label}) — no terminal failure in the log: this is a TIMEOUT, not a crash, and nothing here is a finding about the service"
    # Name the environmental cause when the log shows one. An unfinished image pull is the
    # documented shape (#6492: docker.io/grafana/otel-lgtm, 638 MB, still extracting at the
    # second the loop gave up) and dev services are now off, so seeing this again means the
    # switch stopped working rather than that a service is slow.
    local PULLING
    PULLING="$(grep -a 'Pulling docker image' "${BOOTLOG}" 2>/dev/null | tail -3 || true)"
    if [ -n "${PULLING}" ]; then
      echo "::warning::[${svc}] the boot was pulling container images — dev services should be OFF in this job:"
      printf '%s\n' "${PULLING}"
    fi
    echo "      last lines of the boot log, image-pull progress stripped:"
    grep -av 'http-outgoing\|PullImageResultCallback\|ProgressDetail' "${BOOTLOG}" 2>/dev/null \
      | tail -15 | sed 's/^/      /' || true
  fi
}


# Every quarkus.oidc-client issuer in an application.yaml, as system-property names: the default
# client and each NAMED one (`oidc-client: m2m: auth-server-url:`). Overriding only the default left
# the named clients on the absent Keycloak, so delegation and card-processing answered 5xx for a
# token the harness failed to provide (run 50277635464, #16341).
oidc_client_issuer_properties () {
  awk '
    /^  oidc-client:/            { inblock = 1; print "quarkus.oidc-client.auth-server-url"; next }
    inblock && /^ ? ?[^ #]/      { inblock = 0 }
    inblock && /^    [^ #][^:]*:/ { name = $1; sub(/:$/, "", name); gsub(/"/, "", name) }
    inblock && /^      auth-server-url:/ { print "quarkus.oidc-client." name ".auth-server-url" }
  ' "$1"
}

# Content-negotiation probe for issue #17597; each request must produce an HTTP response.
cneg_probe () {
  local base="$1" rc=0 code bad target method path
  for bad in ';' '@@@' ','; do
    # Two of these must live under the REST root (/api/v1): the framework's own 404/405 answers are
    # produced INSIDE Quarkus REST, a path the JAX-RS-only filter of #17658 never reached, and a
    # probe that only asks outside /api/v1 (/q/health, a root 404) is answered by other handlers
    # and stays green while every real route 500s (#17597).
    for target in 'GET /q/health' 'GET /__cneg_probe_404__' 'GET /api/v1/__cneg_probe_404__' 'POST /api/v1/info'; do
      method="${target%% *}"; path="${target#* }"
      if ! code="$(curl --silent --connect-timeout 2 --max-time 5 -o /dev/null -w '%{http_code}' \
        -X "${method}" -H "Accept: ${bad}" "${base}${path}")"; then
        echo "::error::content-negotiation: request failed on ${method} ${path} (#17597)"
        rc=1
      elif [[ ! "${code}" =~ ^[2-4][0-9][0-9]$ ]]; then
        echo "::error::content-negotiation: expected a non-5xx HTTP response on ${method} ${path}, got ${code:-none} (#17597)"
        rc=1
      fi
    done
  done
  return "${rc}"
}

# ── Falsifiability harness ────────────────────────────────────────────────────────────────────
# Two negative controls, because the fix is a CLASSIFICATION and a green run cannot show that a
# classification is right. Control 1 is a real crash (settlement-service's Flyway
# password-authentication chain, run 32289597634) and MUST be called a crash with its cause named.
# Control 2 is a real timeout (sca-service mid-pull of grafana/otel-lgtm, run 32336553304) and
# MUST NOT be called a crash — that misattribution is what #6492 was. Control 3 asserts the
# quarkusDev command line still carries the dev-services switch, since the classifier being
# correct about a pull is worth nothing if the pull is still happening.
FUZZ_SERVICES_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
FUZZ_RUNNER_OS="$(uname -s)"

start_isolated_process () {
  local marker="$1"; shift
  if [ "$FUZZ_RUNNER_OS" = "Linux" ]; then
    # The child subreaper adopts owned descendants even if Gradle forks a new session.
    exec python3 "$FUZZ_SERVICES_DIR/fuzz-process-supervisor.py" "$marker" "$@"
  fi
  # The non-Linux local self-test exercises the existing process-group fallback.
  exec python3 -c 'import os, sys; os.setsid(); os.execvp(sys.argv[1], sys.argv[1:])' "$@"
}

stop_isolated_process () {
  local pid="$1" marker="$2" rc=0
  if [ "$FUZZ_RUNNER_OS" = "Linux" ]; then
    # A private per-pass marker avoids signalling even a supervisor PID that may by now be gone.
    : > "$marker" || return 1
    wait "$pid" || rc=$?
    [ "$rc" -eq 0 ] || [ "$rc" -eq 1 ]
    return
  fi
  kill -TERM -- "-$pid" 2>/dev/null || true
  for _ in $(seq 1 40); do
    if ! kill -0 -- "-$pid" 2>/dev/null; then break; fi
    sleep 0.25
  done
  kill -KILL -- "-$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
}

http_listener_responds () {
  local code
  code="$(curl --noproxy '*' -s --max-time 1 -o /dev/null -w '%{http_code}' "$1/q/health" || true)"
  [[ "$code" =~ ^[1-5][0-9][0-9]$ ]]
}

if [ "${1:-}" = "--self-test" ]; then
  ST_TMP="$(mktemp -d)"; ST_RC=0
  cat > "${ST_TMP}/crash.log" <<'EOF'
05:51:56 ERROR [io.qu.ru.Application] Failed to start application: java.lang.RuntimeException: Failed to start quarkus
Caused by: org.flywaydb.core.internal.exception.sqlExceptions.FlywaySqlUnableToConnectToDbException: Unable to obtain connection from database: FATAL: password authentication failed for user "openbank_settlement"
Caused by: org.postgresql.util.PSQLException: FATAL: password authentication failed for user "openbank_settlement"
EOF
  cat > "${ST_TMP}/timeout.log" <<'EOF'
05:49:09 INFO  [tc.do.io.24.0] Pulling docker image: docker.io/grafana/otel-lgtm:0.24.0. Please be patient; this may take some time but only needs to be done once.
05:49:26 DEBUG [co.gi.do.ap.co.PullImageResultCallback] ResponseItem(stream=null, status=Extracting, progressDetail=ResponseItem.ProgressDetail(current=583794688,total=638658233))
EOF
  out1="$(classify_boot_failure svc-crash "authz ON" "${ST_TMP}/crash.log" 180 2>&1)"
  case "${out1}" in
    *"CRASHED during boot"*) ;;
    *) echo "SELF-TEST FAIL 1: a real crash was not classified as a crash"; ST_RC=1 ;;
  esac
  case "${out1}" in
    *"password authentication failed"*) ;;
    *) echo "SELF-TEST FAIL 1b: the crash cause was not printed"; ST_RC=1 ;;
  esac
  out2="$(classify_boot_failure svc-timeout "authz OFF" "${ST_TMP}/timeout.log" 180 2>&1)"
  case "${out2}" in
    *"CRASHED"*) echo "SELF-TEST FAIL 2: an unfinished image pull was reported as a crash"; ST_RC=1 ;;
  esac
  case "${out2}" in
    *"DID NOT FINISH"*"TIMEOUT, not a crash"*) ;;
    *) echo "SELF-TEST FAIL 2b: a timeout was not named as one"; ST_RC=1 ;;
  esac
  case "${out2}" in
    *"dev services should be OFF"*) ;;
    *) echo "SELF-TEST FAIL 2c: the image pull was not named as the environmental cause"; ST_RC=1 ;;
  esac
  # Controls 2d-2f: a refused download is the harness's problem; a coordinate that does not exist is
  # a defect in the change and must still be reported as one.
  cat > "${ST_TMP}/fetch.log" <<'EOF'
Could not determine the dependencies of task ':svc:quarkusGenerateDevAppModel'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/mvnpm/marked/maven-metadata.xml'.
            > Received status code 429 from server: Too Many Requests
BUILD FAILED in 27s
EOF
  cat > "${ST_TMP}/missing.log" <<'EOF'
   > Could not find com.example:no-such-artifact:1.0.0.
BUILD FAILED in 9s
EOF
  case "$(classify_boot_failure svc-fetch "authz ON" "${ST_TMP}/fetch.log" 180 2>&1)" in
    *"finding about the service, not"*) echo "SELF-TEST FAIL 2d: an upstream 429 was blamed on the service"; ST_RC=1 ;;
    *"DEPENDENCY DOWNLOAD FAILED"*"status code 429"*) ;;
    *) echo "SELF-TEST FAIL 2e: an upstream 429 was not named as the cause"; ST_RC=1 ;;
  esac
  case "$(classify_boot_failure svc-missing "authz ON" "${ST_TMP}/missing.log" 180 2>&1)" in
    *"CRASHED during boot"*) ;;
    *) echo "SELF-TEST FAIL 2f: a non-existent dependency was excused as a download failure"; ST_RC=1 ;;
  esac
  # Controls 2h-2i: the cause on its own line, and an application crash next to an unrelated 503.
  cat > "${ST_TMP}/fetch-timeout.log" <<'EOF'
   > Could not GET 'https://repo.maven.apache.org/maven2/a/b/1/b-1.pom'.
      > Read timed out
BUILD FAILED in 40s
EOF
  cat > "${ST_TMP}/crash-503.log" <<'EOF'
ERROR [com.openbank.Feed] Received status code 503 from server
ERROR [io.quarkus.runtime.Application] Failed to start application: SRCFG00014
EOF
  case "$(classify_boot_failure svc-slow "authz ON" "${ST_TMP}/fetch-timeout.log" 180 2>&1)" in
    *"DEPENDENCY DOWNLOAD FAILED"*) ;;
    *) echo "SELF-TEST FAIL 2h: a timed-out download was blamed on the service"; ST_RC=1 ;;
  esac
  case "$(classify_boot_failure svc-crash "authz ON" "${ST_TMP}/crash-503.log" 180 2>&1)" in
    *"CRASHED during boot"*) ;;
    *) echo "SELF-TEST FAIL 2i: an application crash was excused as a download failure"; ST_RC=1 ;;
  esac
  # Control 2j: a database refusal next to an unrelated 503. 2k: the 503 with no crash line at all.
  cat > "${ST_TMP}/fatal-503.log" <<'EOF'
FATAL: password authentication failed for user "x"
   > Could not GET 'https://repo.maven.apache.org/maven2/a/b/1/b-1.pom'.
ERROR [com.openbank.Feed] Received status code 503 from server
BUILD FAILED in 40s
EOF
  printf '%s\n' 'ERROR [com.openbank.Feed] Received status code 503 from server' 'BUILD FAILED in 40s' \
    > "${ST_TMP}/feed-503.log"
  case "$(classify_boot_failure svc-fatal "authz ON" "${ST_TMP}/fatal-503.log" 180 2>&1)" in
    *"CRASHED during boot"*) ;;
    *) echo "SELF-TEST FAIL 2j: a FATAL database refusal was excused as a download failure"; ST_RC=1 ;;
  esac
  case "$(classify_boot_failure svc-feed "authz ON" "${ST_TMP}/feed-503.log" 180 2>&1)" in
    *"CRASHED during boot"*) ;;
    *) echo "SELF-TEST FAIL 2k: the application's own 503 was taken for a download failure"; ST_RC=1 ;;
  esac
  # Control 2g: named OIDC clients are found, and a key outside the block is not.
  cat > "${ST_TMP}/app.yaml" <<'EOF'
quarkus:
  oidc:
    auth-server-url: http://localhost:8080/realms/openbank
  oidc-client:
    auth-server-url: http://localhost:8080/realms/openbank
    # a comment
    grant:
      type: client
    m2m:
      client-id: x
      auth-server-url: http://localhost:8080/realms/openbank
  other:
    nested:
      auth-server-url: http://localhost:8080/realms/openbank
EOF
  if [ "$(oidc_client_issuer_properties "${ST_TMP}/app.yaml" | tr '\n' ' ')" != \
       "quarkus.oidc-client.auth-server-url quarkus.oidc-client.m2m.auth-server-url " ]; then
    echo "SELF-TEST FAIL 2g: named oidc-client issuers were not derived from application.yaml"; ST_RC=1
  fi
  # Anchored to the CONTINUED command-line form, not the bare string: the string also occurs in
  # this file's header and in this very check, so an unanchored grep matches itself and the
  # control can never fail. (It could not, until it was falsified — measured, not assumed.)
  if ! grep -qE '^[[:space:]]+-Dquarkus\.devservices\.enabled=false \\$' "$0"; then
    echo "SELF-TEST FAIL 3: quarkusDev no longer disables dev services"; ST_RC=1
  fi
  # Control 4: the OPA allow stub must still be wired — a green fleet run cannot show it
  # regressed, because only services with anonymous-grant endpoints (today: psd2) ever call
  # the PDP in pass 1, and their failure mode is the 503 this stub exists to prevent (run
  # 34268765822). Anchored to the Python handler's exact branch, not the prose: the header and
  # comments mention the shape too, so an unanchored grep would match its own documentation.
  if ! grep -qF 'self.server.server_address[1] == OPA_PORT and self.path.startswith("/v1/data/")' "$0"; then
    echo "SELF-TEST FAIL 4: the OPA allow stub (8181, /v1/data/ -> {\"result\": true}) is gone"; ST_RC=1
  fi
  # Control 5: EXERCISE the stub over a keep-alive connection — control 4's grep cannot see
  # the regression class that failed run 34274283230, where the handler answered the first
  # POST and then 501'd every reused connection because the unread request body was parsed
  # as the next request line. Run the real heredoc on a throwaway port and POST TWICE on one
  # connection (curl reuses it for consecutive URLs): both must answer 200 with the exact
  # bare-boolean allow body OpaSidecarPolicyDecisionPoint.parseResponse accepts.
  # Anchored to the heredoc OPENER as a line-END pattern — the bare string also occurs in this
  # very control and its comments, and an unanchored match extracts the control, not the stub
  # (measured twice: the first two runs of this control extracted themselves and the stub
  # never started — the self-matching trap the control-3 comment above already documents).
  sed -n "/STUBEOF' &\$/,/^STUBEOF/p" "$0" | sed '1d;$d' > "${ST_TMP}/stub.py"
  wait_for_stub () {
    python3 - "$1" "$2" "$3" <<'PY'
import http.client
import os
from pathlib import Path
import sys
import time

port, pid, log = int(sys.argv[1]), int(sys.argv[2]), Path(sys.argv[3])
deadline = time.monotonic() + 5.0
while (remaining := deadline - time.monotonic()) > 0:
    try:
        os.kill(pid, 0)
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=min(0.25, remaining))
        try:
            connection.request("GET", "/__fuzz_stub_ready")
            response = connection.getresponse()
            if response.status == 204 and response.getheader("X-Fuzz-Stub-Pid") == str(pid):
                sys.exit(0)
        finally:
            connection.close()
    except (OSError, http.client.HTTPException):
        pass
    time.sleep(min(0.05, max(0, deadline - time.monotonic())))
print(f"SELF-TEST: stub on local port {port} did not start with child PID {pid}; final diagnostic:")
print("\n".join(log.read_text(errors="replace").splitlines()[-4:]) if log.exists() else "no stderr")
sys.exit(1)
PY
  }
  FUZZ_STUB_SELF_TEST=1 FUZZ_OPA_STUB_PORT=18181 python3 "${ST_TMP}/stub.py" 18181 >"${ST_TMP}/opa-stub.log" 2>&1 &
  ST_STUB_PID=$!
  if ! wait_for_stub 18181 "$ST_STUB_PID" "${ST_TMP}/opa-stub.log"; then ST_RC=1; fi
  ST_POST="$(curl -s -w '|%{http_code}' -X POST http://127.0.0.1:18181/v1/data/openbank/rest/allow \
              -H 'Content-Type: application/json' -d '{"input":{"principal":{"id":"anonymous"}}}' \
              http://127.0.0.1:18181/v1/data/openbank/rest/allow 2>/dev/null || true)"
  kill "${ST_STUB_PID}" 2>/dev/null; wait "${ST_STUB_PID}" 2>/dev/null || true
  # curl prints -w per URL, so two responses on one reused connection read
  # `{"result": true}|200{"result": true}|200` — any 501 from an undrained body shows up here.
  case "${ST_POST}" in
    '{"result": true}|200{"result": true}|200') ;;
    *) echo "SELF-TEST FAIL 5: OPA stub did not answer two keep-alive POSTs with the allow body (got: ${ST_POST})"; ST_RC=1 ;;
  esac
  # The PSD2 cross-service fixture is a denial, never an authorization. Its response must
  # match the requested TPP ID or the real guard rejects it as an upstream failure.
  FUZZ_STUB_SELF_TEST=1 FUZZ_TPP_DENIAL_PORT=18182 python3 "${ST_TMP}/stub.py" 18182 18183 >"${ST_TMP}/tpp-stub.log" 2>&1 &
  ST_TPP_PID=$!
  if ! wait_for_stub 18182 "$ST_TPP_PID" "${ST_TMP}/tpp-stub.log"; then ST_RC=1; fi
  ST_TPP_RESULT="$(curl -s -w '|%{http_code}' \
    'http://127.0.0.1:18182/api/v1/tpp-registry/check?tppId=CZ-CNB-PACT-UNREGISTERED&role=AISP' || true)"
  ST_TPP_OTHER="$(curl -s -o /dev/null -w '%{http_code}' \
    'http://127.0.0.1:18183/api/v1/tpp-registry/check?tppId=CZ-CNB-PACT-UNREGISTERED&role=AISP' || true)"
  ST_TPP_BAD="$(curl -s -o /dev/null -w '%{http_code}' \
    'http://127.0.0.1:18182/api/v1/tpp-registry/check?tppId=&role=AISP' || true)"
  ST_TPP_OTHER_PATH="$(curl -s -o /dev/null -w '%{http_code}' \
    'http://127.0.0.1:18182/api/v1/tpp-registry/other?tppId=CZ-CNB-PACT-UNREGISTERED&role=AISP' || true)"
  ST_TPP_WRONG_METHOD="$(curl -s -o /dev/null -w '%{http_code}' -X POST \
    'http://127.0.0.1:18182/api/v1/tpp-registry/check?tppId=CZ-CNB-PACT-UNREGISTERED&role=AISP' || true)"
  ST_TPP_DUPLICATE="$(curl -s -o /dev/null -w '%{http_code}' \
    'http://127.0.0.1:18182/api/v1/tpp-registry/check?tppId=one&tppId=two&role=AISP' || true)"
  kill "${ST_TPP_PID}" 2>/dev/null; wait "${ST_TPP_PID}" 2>/dev/null || true
  if ! python3 - "${ST_TPP_RESULT}" "${ST_TPP_OTHER}" "${ST_TPP_BAD}" \
      "${ST_TPP_OTHER_PATH}" "${ST_TPP_WRONG_METHOD}" "${ST_TPP_DUPLICATE}" <<'PY'
import json
import sys

try:
    body, status = sys.argv[1].rsplit("|", 1)
    response = json.loads(body)
    assert status == "403"
    assert response == {
        "tppId": "CZ-CNB-PACT-UNREGISTERED",
        "authorized": False,
        "roles": [],
        "reason": "TPP not found in registry",
    }
    assert sys.argv[2:] == ["404"] * 5
except (AssertionError, ValueError):
    sys.exit(1)
PY
  then
    echo "SELF-TEST FAIL 6: PSD2 registry stub must deny a matching TPP and leave other/malformed requests absent"
    ST_RC=1
  fi
  # Control 7 exercises the evidence fixture at the handler boundary. Execute the actual
  # heredoc class with a fake request/response so this control needs no second listener.
  if ! python3 - "$0" <<'PY'
import io
import json
import sys
from types import SimpleNamespace

source = open(sys.argv[1], encoding="utf-8").read()
python = source.split("<<'STUBEOF' &\n", 1)[1].split("\nSTUBEOF\n", 1)[0]
definitions = python.split("\nfor port in sys.argv[1:]:", 1)[0]
namespace = {}
exec(compile(definitions, sys.argv[1], "exec"), namespace)
Handler = namespace["Absent"]

def dispatch(path, method="GET", port=8113):
    handler = object.__new__(Handler)
    handler.server = SimpleNamespace(server_address=("127.0.0.1", port))
    handler.command, handler.path = method, path
    handler.headers, handler.rfile, handler.wfile = {}, io.BytesIO(), io.BytesIO()
    handler._headers_buffer = []
    handler.send_response = lambda code: setattr(handler, "status", code)
    handler.send_header = lambda *_args: None
    handler.end_headers = lambda: None
    handler._absent()
    return handler.status, handler.wfile.getvalue()

status, body = dispatch("/api/v1/audit/evidence/synthetic-aggregate")
assert status == 200
response = json.loads(body)
assert response["attestation"] == "audit-chain"
assert response["truncated"] is False and response["tampered"] is False
assert response["entryCount"] == 0 and response["entries"] == []
assert dispatch("/api/v1/audit/evidence/synthetic-aggregate", port=8114)[0] == 404
assert dispatch("/api/v1/audit/evidence/synthetic-aggregate/extra")[0] == 404
assert dispatch("/api/v1/audit/evidence/synthetic-aggregate", "POST")[0] == 404
assert dispatch("/unrelated")[0] == 404
assert dispatch("/api/v1/parties/p1/acting-for", port=8081) == (200, b"[]")
assert dispatch("/api/v1/parties/p1/acting-for", port=8100)[0] == 404
assert dispatch("/api/v1/parties/p1/acting-for", "POST", port=8081)[0] == 404
assert dispatch("/api/v1/parties/p1", port=8081)[0] == 404
assert dispatch("/api/v1/parties/p1/mandates", port=8081)[0] == 404
PY
  then
    echo "SELF-TEST FAIL 7: a cross-service stub contract (audit evidence, acting-for) or 404 boundary regressed"
    ST_RC=1
  fi
  rm -rf "${ST_TMP}"
  # Cneg uses curl's transport status and HTTP result independently.
  if ! (curl () { case "${*: -1}" in */q/health) printf 200 ;; *) printf 404 ;; esac; }
        cneg_probe http://127.0.0.1) ||
     (curl () { printf 500; } ; cneg_probe http://127.0.0.1) >/dev/null ||
     (curl () { printf 000; return 7; } ; cneg_probe http://127.0.0.1) >/dev/null ||
     (curl () { printf 101; } ; cneg_probe http://127.0.0.1) >/dev/null ||
     (curl () { printf 000; } ; cneg_probe http://127.0.0.1) >/dev/null ||
     (curl () { case "${*: -1}" in */api/v1/*) printf 500 ;; *) printf 404 ;; esac; } ; cneg_probe http://127.0.0.1) >/dev/null; then
    echo "SELF-TEST FAIL 8: content-negotiation probe did not distinguish HTTP success, 5xx (incl. 5xx ONLY under /api/v1) and transport failure"
    ST_RC=1
  fi
  # A child which creates its own session on Linux escapes the old killpg cleanup.
  # The unrelated process remains outside the supervisor's ownership in both modes.
  ST_TMP="$(mktemp -d)"
  sleep 30 & ST_UNRELATED=$!
  start_isolated_process "${ST_TMP}/stop" python3 -c '
import subprocess, sys
subprocess.run(
    [sys.executable, "-u", "-m", "http.server", "0", "--bind", "127.0.0.1"],
    check=True, start_new_session=(sys.platform == "linux"),
)
' > "${ST_TMP}/listener.log" 2>&1 & ST_OWNED=$!
  ST_PORT=""
  for _ in $(seq 1 40); do
    ST_PORT="$(sed -nE 's/.* port ([0-9]+) .*/\1/p' "${ST_TMP}/listener.log" | head -1)"
    if [ -n "$ST_PORT" ] && http_listener_responds "http://127.0.0.1:$ST_PORT"; then break; fi
    sleep 0.25
  done
  if [ -z "$ST_PORT" ] || ! http_listener_responds "http://127.0.0.1:$ST_PORT"; then
    echo "SELF-TEST FAIL 9a: isolated child did not serve HTTP"
    ST_RC=1
  fi
  if ! stop_isolated_process "$ST_OWNED" "${ST_TMP}/stop"; then
    echo "SELF-TEST FAIL 9b: the supervisor failed cleanup"
    ST_RC=1
  fi
  if [ -n "$ST_PORT" ] && http_listener_responds "http://127.0.0.1:$ST_PORT"; then
    echo "SELF-TEST FAIL 9b: the isolated child was left listening"
    ST_RC=1
  fi
  if ! kill -0 "$ST_UNRELATED" 2>/dev/null; then
    echo "SELF-TEST FAIL 9c: a process outside the session was stopped"
    ST_RC=1
  fi
  kill "$ST_UNRELATED" 2>/dev/null || true
  wait "$ST_UNRELATED" 2>/dev/null || true
  rm -rf "${ST_TMP}"
  [ "${ST_RC}" = 0 ] && echo "self-test OK" || echo "self-test FAILED"
  exit "${ST_RC}"
fi

# Schemathesis exposes one extension-module slot through SCHEMATHESIS_HOOKS. Do not
# silently replace a caller-provided hook; this harness needs the slot for response
# isolation and does not yet support composing multiple modules.
if [ -n "${SCHEMATHESIS_HOOKS:-}" ]; then
  echo "::error::SCHEMATHESIS_HOOKS is already set; fuzz-services cannot safely compose hooks"
  exit 2
fi

mkdir -p fuzz-reports
OVERALL=0
DEV_PID=""
DEV_CONTROL_DIR=""

cleanup_dev_pass () {
  local rc=0
  [ -n "$DEV_PID" ] || return 0
  stop_isolated_process "$DEV_PID" "$DEV_CONTROL_DIR/stop" || rc=$?
  rm -rf "$DEV_CONTROL_DIR"
  DEV_PID=""
  DEV_CONTROL_DIR=""
  return "$rc"
}

trap 'cleanup_dev_pass || true' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for svc in $SERVICES; do
  APP_YAML="${svc}/src/main/resources/application.yaml"
  SPEC="${svc}/src/main/resources/openapi.yaml"
  if [ ! -f "$APP_YAML" ] || [ ! -f "$SPEC" ]; then
    echo "::error::[${svc}] missing application.yaml or openapi.yaml — skip"
    OVERALL=1; continue
  fi

  # Derive the HTTP port and database name from the service's own config — no per-service table
  # to rot.
  PORT="$(grep -m1 -A3 '^  http:' "$APP_YAML" | grep -m1 'port:' | grep -oE '[0-9]+')"
  DB="$(grep -m1 -E 'postgresql://' "$APP_YAML" | sed -E 's|.*/([A-Za-z0-9_]+).*|\1|')"
  DBUSER="$(grep -m1 '^    username:' "$APP_YAML" | awk '{print $2}')"
  DBUSER="$(printf '%s' "$DBUSER" | tr -d "\"'" | sed -E 's/^\$\{[A-Za-z_][A-Za-z0-9_]*:?-?([^}]*)\}$/\1/')"
  if [ -z "$DBUSER" ] || grep -q '[^A-Za-z0-9_]' <<< "$DBUSER"; then
    echo "::error::[${svc}] could not resolve a usable datasource username from ${APP_YAML} (got '${DBUSER}') — skip"
    OVERALL=1; continue
  fi
  echo "==> [${svc}] port=${PORT} db=${DB} user=${DBUSER}"

  # Job-local postgres on the localhost:5432 the %dev profile expects. NB: the batch pool's
  # chart-managed dind has no registry-mirror (unlike the build pool) — this pull hits Docker Hub
  # directly; weekly cadence keeps it under the anon rate limit.
  docker rm -f fuzz-pg >/dev/null 2>&1 || true
  docker run -d --name fuzz-pg -p 5432:5432 \
    -e POSTGRES_USER="${DBUSER}" \
    -e POSTGRES_PASSWORD="${POSTGRES_PASSWORD}" \
    -e POSTGRES_DB="${DB}" \
    postgres:18.6-alpine >/dev/null
  PG_UP=0
  for _ in $(seq 1 30); do
    docker exec fuzz-pg pg_isready -U "${DBUSER}" >/dev/null 2>&1 && { PG_UP=1; break; }
    sleep 2
  done

  # Redis, derived from the service's own config (see header) rather than a list kept here.
  if grep -qi "redis" "$APP_YAML"; then
    echo "==> [${svc}] config references redis — starting one"
    docker rm -f fuzz-redis >/dev/null 2>&1 || true
    docker run -d --name fuzz-redis -p 6379:6379 redis:7-alpine >/dev/null
    for _ in $(seq 1 30); do
      docker exec fuzz-redis redis-cli ping >/dev/null 2>&1 && break
      sleep 1
    done
  fi
  if [ "$PG_UP" != "1" ]; then
    echo "::error::[${svc}] postgres never became ready — skip"
    OVERALL=1
    docker rm -f fuzz-pg >/dev/null 2>&1 || true
    continue
  fi

  # Cross-service REST stubs, derived exactly like Redis above: a `url: ${VAR:http://localhost:PORT}`
  # default names another openbank service that is NOT running in this job, and without a stub its
  # absence masquerades as a server-error finding — measured on run 34017868446, ledger's
  # POST /api/v1/ledger/fx-revaluation answered 500 solely because fx-service (8119) was down;
  # same class as the Redis/OPA/Temporal traps in the header. Missing-service routes default to
  # 404; the OIDC issuer, OPA decision, audit-evidence and PSD2 TPP-registry cases have narrow
  # explicit fixtures: the "absent" answer these cross-service readers are written to expect (the
  # fx adapter maps 404 to null and skips the leg), so schemathesis measures the HTTP surface, not
  # the harness. PSD2's registry is the narrow exception: its absent TPP contract is a 403 denial DTO.
  # Never stub ports this job already provisions (postgres, redis) or shares with other infra
  # defaults (keycloak 8080, otel 4317), and never the service's own port. OPA 8181 is likewise
  # excluded from the 404 stubs — it gets its own ALLOW stub below, not a 404.
  OPA_STUB_PORTS=""
  STUB_PORTS="$(grep -oE 'url: \$\{[A-Za-z0-9_]+:http://localhost:[0-9]+' "$APP_YAML" \
    | grep -oE '[0-9]+$' | sort -un \
    | grep -vxE "${PORT}|5432|6379|8080|4317|8181" || true)"
  TPP_DENIAL_PORT=""
  if [ "$svc" = "openbank-psd2-service" ]; then
    TPP_DENIAL_PORT="$(grep -oE 'url: \$\{TPP_REGISTRY_SERVICE_URL:http://localhost:[0-9]+' "$APP_YAML" \
      | grep -oE '[0-9]+$' | head -1 || true)"
    if [ -z "$TPP_DENIAL_PORT" ] || ! printf '%s\n' "$STUB_PORTS" | grep -Fxq "$TPP_DENIAL_PORT"; then
      echo "::error::[${svc}] TPP registry fixture port is not a derived absent-service stub"
      OVERALL=1
      docker rm -f fuzz-pg fuzz-redis >/dev/null 2>&1 || true
      continue
    fi
  fi
  # The OUTBOUND half of OIDC (quarkus.oidc-client) is NOT covered by "%dev disables OIDC" — the
  # dev profile switches off the inbound resource server only, and the M2M token mint precedes the
  # HTTP call: with no Keycloak in this job the OidcClientRequestReactiveFilter dies on
  # "OIDC Server is not available: Connection refused" and the endpoint answers 500 without ever
  # reaching the 404 stub above. Measured on run 34107337021, ledger's POST
  # /api/v1/ledger/fx-revaluation — the very case #8930's stub was written for — failed exactly
  # this way, because the token fetch to the (excluded) keycloak port happens BEFORE the stubbed
  # fx-service call. Fix it the same derived way: a service declaring `oidc-client:` gets a stub
  # token issuer on 18099 (discovery + a static fake token), pointed there by a system property so
  # it wins over any `${...:default}` spelling; the minted token is only ever presented to
  # harness stubs, never to a real downstream service.
  OIDC_FLAGS=()
  if grep -qE '^  oidc-client:' "$APP_YAML"; then
    echo "==> [${svc}] config declares oidc-client — stubbing the token issuer on 18099 (outbound M2M mint)"
    STUB_PORTS="$(printf '%s\n18099\n' ${STUB_PORTS} | sort -un)"
    while IFS= read -r prop; do
      OIDC_FLAGS+=("-D${prop}=http://127.0.0.1:18099/realms/openbank")
    done < <(oidc_client_issuer_properties "$APP_YAML")
  fi
  # OPA allow-stub on 8181, derived like Redis and oidc-client above: a top-level `opa:` block
  # means the service wires AuthorizeInterceptor against the sidecar default
  # `http://localhost:8181`, and pass 1 (authz ON) calls the PDP for every request that passes
  # authN. For normal services that is never any request (401/403 fires first), so the absent
  # sidecar was invisible for the fleet's whole life; psd2's anonymous-grant eIDAS/mTLS
  # endpoints pass authN unauthenticated by design, reach the interceptor, and fail CLOSED
  # (ADR-0034) — run 34268765822, 12 failures, all
  # `[503] POLICY_DECISION_POINT_UNAVAILABLE: policy decision point unavailable: OPA call
  # failed: null`. The stub answers OPA data queries (`/v1/data/…`) with `{"result": true}`,
  # the bare-boolean allow shape OpaSidecarPolicyDecisionPoint.parseResponse accepts (a 2xx is
  # required — a 404 raises PolicyDecisionException, which is exactly the 503 being fixed), so
  # pass 1 fuzzes those anonymous handlers against an ALLOW decision instead of failing closed.
  # Pass 2 sets authz.enforce=false and never calls the PDP; the stub is simply unused there.
  if grep -qE '^opa:' "$APP_YAML"; then
    echo "==> [${svc}] config declares opa: — stubbing the PDP on 8181 with an allow decision (pass-1 anonymous-grant endpoints)"
    OPA_STUB_PORTS="8181"
  fi
  # ONE stub process serves both behaviours, and the port sets are disjoint by construction:
  # the 404 set above excludes 8181 explicitly, and only the OPA set adds it back — so no
  # double-bind is possible. (The first version of the allow stub folded 8181 INTO the 404
  # list, which worked only because one process serves both, but printed the allow port in
  # the generic absent-service line — inaccurate while triaging run 34274283230.)
  STUB_PID=""
  if [ -n "${STUB_PORTS}" ] || [ -n "${OPA_STUB_PORTS}" ]; then
    [ -n "${STUB_PORTS}" ] && echo "==> [${svc}] stubbing absent cross-service port(s); unspecified routes answer 404: ${STUB_PORTS//$'\n'/ }"
    [ -n "${TPP_DENIAL_PORT}" ] && echo "==> [${svc}] registry check on derived port ${TPP_DENIAL_PORT} returns denied-TPP 403 only"
    # shellcheck disable=SC2086 # The derived newline-separated port set is intentionally split into arguments.
    FUZZ_TPP_DENIAL_PORT="${TPP_DENIAL_PORT:-0}" python3 - ${STUB_PORTS} ${OPA_STUB_PORTS} >/dev/null 2>&1 <<'STUBEOF' &
import http.server
import json
import os
import sys
import threading
import time
from urllib.parse import parse_qs, urlsplit

# The port the OPA allow behaviour binds to; overridable so the self-test can exercise the
# handler on a throwaway port without colliding with anything on 8181.
OPA_PORT = int(os.environ.get("FUZZ_OPA_STUB_PORT", "8181"))
AUDIT_EVIDENCE_STUB_PORT = int(os.environ.get("FUZZ_AUDIT_EVIDENCE_STUB_PORT", "8113"))
TPP_DENIAL_PORT = int(os.environ.get("FUZZ_TPP_DENIAL_PORT", "0"))
PARTY_STUB_PORT = int(os.environ.get("FUZZ_PARTY_STUB_PORT", "8081"))


class Absent(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _answer(self, code, body):
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _drain_body(self):
        # DRAIN the request body before answering. protocol_version "HTTP/1.1" keeps the
        # connection alive, so an unread POST body is still sitting in the socket buffer when
        # the response goes out — and the NEXT parse_request on that keep-alive connection
        # reads the body bytes as a request line, answering
        # `501 Unsupported method ('{"input":...')` for a request that was never made.
        # Measured on run 34274283230: the first psd2 PDP call got its allow, every reused
        # connection then 501'd with exactly that message, and the interceptor mapped it to
        # the same 503 POLICY_DECISION_POINT_UNAVAILABLE the stub exists to prevent.
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)

    def _absent(self):
        self._drain_body()
        if os.environ.get("FUZZ_STUB_SELF_TEST") == "1" and self.path == "/__fuzz_stub_ready":
            self.send_response(204)
            self.send_header("X-Fuzz-Stub-Pid", str(os.getpid()))
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        # The fuzz job runs no TPP registry. Reproduce the provider's pinned unknown-TPP
        # denial contract for PSD2 only; never synthesize an authorized identity.
        if self.server.server_address[1] == TPP_DENIAL_PORT and self.command == "GET":
            target = urlsplit(self.path)
            if target.path == "/api/v1/tpp-registry/check":
                query = parse_qs(target.query, keep_blank_values=True)
                tpp_ids = query.get("tppId", [])
                roles = query.get("role", [])
                if len(tpp_ids) == 1 and tpp_ids[0] and len(roles) == 1 and roles[0] in {"AISP", "PISP"}:
                    body = json.dumps({
                        "tppId": tpp_ids[0],
                        "authorized": False,
                        "roles": [],
                        "reason": "TPP not found in registry",
                    }).encode()
                    self._answer(403, body)
                    return
        # OIDC token-issuer stub: the outbound oidc-client discovers the realm and mints a token
        # BEFORE the cross-service call; without these two answers the mint throws and the caller
        # answers 500 without the 404 stub ever being asked (see the caller-side comment).
        if self.path.endswith("/.well-known/openid-configuration"):
            host = self.headers.get("Host", "127.0.0.1:18099")
            body = ('{"issuer":"http://%s/realms/openbank",'
                    '"token_endpoint":"http://%s/realms/openbank/protocol/openid-connect/token"}'
                    % (host, host)).encode()
            self._answer(200, body)
            return
        if self.path.endswith("/protocol/openid-connect/token"):
            self._answer(200, b'{"access_token":"fuzz-stub-token","token_type":"Bearer","expires_in":3600}')
            return
        # OPA PDP stub (8181 only, started for services declaring a top-level `opa:` block —
        # see the caller-side comment): pass 1's anonymous-grant endpoints (psd2 eIDAS/mTLS)
        # reach AuthorizeInterceptor, and a 404 here raises PolicyDecisionException, which the
        # interceptor maps to the 503 POLICY_DECISION_POINT_UNAVAILABLE that failed run
        # 34268765822. `{"result": true}` is the bare-boolean allow shape
        # OpaSidecarPolicyDecisionPoint.parseResponse accepts. Everything NOT a data query
        # keeps the 404 — the stub answers allow only where a PDP answer is asked for.
        if self.server.server_address[1] == OPA_PORT and self.path.startswith("/v1/data/"):
            self._answer(200, b'{"result": true}')
            return
        # audit-service's evidence route returns a valid empty bundle for an aggregate with
        # no recorded rows. This narrow fixture models that response so lending's fuzz lane
        # measures its HTTP surface instead of mapping an absent audit dependency's 404 to 503.
        # This fixture does not model audit roles/OPA or caller-token forwarding; those
        # downstream authorization and transport failures remain adapter-test responsibilities.
        # All other paths and methods keep the fail-closed absent-service response below.
        evidence_prefix = "/api/v1/audit/evidence/"
        evidence_path = urlsplit(self.path).path
        aggregate_id = evidence_path[len(evidence_prefix):] if evidence_path.startswith(evidence_prefix) else ""
        if (self.server.server_address[1] == AUDIT_EVIDENCE_STUB_PORT
                and self.command == "GET" and aggregate_id and "/" not in aggregate_id):
            body = json.dumps({
                "aggregateId": aggregate_id,
                "attestation": "audit-chain",
                "entryCount": 0,
                "truncated": False,
                "tampered": False,
                "hashStatusCounts": {
                    "VERIFIED": 0,
                    "MISMATCH": 0,
                    "LEGACY_UNVERIFIABLE": 0,
                    "UNCHAINED": 0,
                },
                "fullChainVerification": "/api/v1/audit/integrity",
                "entries": [],
            }).encode()
            self._answer(200, body)
            return
        # party-service answers 200 with an empty list for a person it does not know, never 404, so
        # delegation-service rightly treats a 404 here as "could not be read" and answers 503.
        parts = urlsplit(self.path).path.split("/")
        if (self.server.server_address[1] == PARTY_STUB_PORT and self.command == "GET"
                and len(parts) == 6 and parts[:4] == ["", "api", "v1", "parties"]
                and parts[4] and parts[5] == "acting-for"):
            self._answer(200, b"[]")
            return
        self._answer(404, b'{"status":404,"title":"absent (fuzz cross-service stub)"}')

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = do_OPTIONS = _absent

    def log_message(self, *args):
        pass


for port in sys.argv[1:]:
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", int(port)), Absent)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
while True:
    time.sleep(3600)
STUBEOF
    STUB_PID=$!
  fi

  # Quarkus dev mode: %dev disables OIDC; Flyway migrates at start. Kafka producers are lazy — no
  # broker needed for the HTTP surface (the transactional outbox keeps brokers out of the request
  # path). Temporal worker OFF for the fuzz run (see header for why and how it's derived).
  WORKER_FLAGS=()
  WORKER_PROPS="$(grep -rhoE '"[A-Za-z0-9._-]*worker\.enabled"' "${svc}/src/main" 2>/dev/null | tr -d '"' | sort -u || true)"
  for prop in ${WORKER_PROPS}; do
    WORKER_FLAGS+=("-D${prop}=false")
    echo "==> [${svc}] disabling Temporal worker via ${prop}=false"
  done

  # Fail-closed feature gates keyed off a secret with an EMPTY default, derived like the worker
  # flags: a `${VAR:}` placeholder whose name contains PEPPER or TOKEN_PEPPER (today: party's
  # OPENBANK_IDENTITY_RC_PEPPER, ADR-0072) leaves the feature deliberately OFF — and the endpoint
  # then answers a DESIGNED 503 (DEDUP_UNAVAILABLE), which schemathesis counts as a server error
  # (party leg of run 34017868446). A fixed job-local value flips the gate the same way the
  # deployed secret does; a fuzz run exercises the endpoint, not uniqueness.
  PEPPER_VARS="$(grep -oE '\$\{[A-Za-z0-9_]*PEPPER[A-Za-z0-9_]*:\}' "$APP_YAML" | sed -E 's/^\$\{([A-Za-z0-9_]+):\}$/\1/' | sort -u || true)"
  for var in ${PEPPER_VARS}; do
    export "${var}=fuzz-static-pepper-not-a-secret"
    echo "==> [${svc}] ${var} set to a fixed fuzz value (fail-closed gate would answer 503 by design)"
  done

  # Compile BEFORE the readiness clock starts. The 180s budget below was being spent on the
  # Gradle build, not on the Quarkus boot: measured on run 32288156614, `starting quarkusDev` was
  # echoed at 18:43:10 and quarkusDev's first log line landed at 18:45:38 — 148 of 180 seconds
  # gone to configuration and compilation, leaving the application ~32s before teardown killed it.
  # Doing the compile as its own step makes the wait measure what it claims to measure.
  # The compile status is READ, not discarded. `|| true` here reproduced exactly the
  # misattribution this lane exists to remove: a compile failure leaves no classes to boot, the
  # readiness wait then times out, and the job reports "failed to boot" about a COMPILE error.
  # Fail fast instead, and name the real cause. Its own log file, because the boot log is what
  # the readiness failure tails and appending the build output there would have it truncated away.
  #
  # Arrived on main as #5763's fourth commit while this branch was open; kept here rather than in
  # the workflow because the inline `run:` step is extracted (see the header) and re-inlining it
  # would push the step back past GitHub's ~20 KiB limit.
  echo "==> [${svc}] compiling (outside the readiness budget)"
  BUILD_START=$SECONDS
  BUILD_LOG="fuzz-reports/${svc}-build.log"
  # quarkusGenerateDevAppModel resolves the dev-mode classpath here, where a refused download can be
  # retried. Left to quarkusDev it ran inside the boot, and one 429 ended the service's whole run.
  for attempt in 1 2 3; do
    ./gradlew ":${svc}:quarkusGenerateCode" ":${svc}:classes" ":${svc}:quarkusGenerateDevAppModel" \
      --console=plain --quiet > "${BUILD_LOG}" 2>&1
    BUILD_RC=$?
    [ "$BUILD_RC" = "0" ] && break
    # Only an upstream refusal is retried; a compile error fails at once.
    if [ "$attempt" = "3" ] || ! grep -aqE "${DEP_FETCH_FAILURE}" "${BUILD_LOG}"; then break; fi
    echo "::warning::[${svc}] upstream repository refused a download (attempt ${attempt}/3); retrying"
    sleep $((attempt * 45))
  done
  echo "==> [${svc}] compiled in $((SECONDS - BUILD_START))s (gradle exit ${BUILD_RC})"
  if [ "$BUILD_RC" != "0" ]; then
    if grep -aqE "${DEP_FETCH_FAILURE}" "${BUILD_LOG}"; then
      echo "::error::[${svc}] DEPENDENCY DOWNLOAD FAILED (gradle exit ${BUILD_RC}) — HARNESS ERROR, the service was never built; nothing here is a finding about it"
    else
      echo "::error::[${svc}] COMPILE FAILED (gradle exit ${BUILD_RC}) — this is a build error, NOT a boot failure; see ${svc}-build.log artifact"
    fi
    tail -50 "${BUILD_LOG}" || true
    OVERALL=1
    docker rm -f fuzz-pg >/dev/null 2>&1 || true
    docker rm -f fuzz-redis >/dev/null 2>&1 || true
    [ -n "${STUB_PID}" ] && kill "${STUB_PID}" 2>/dev/null || true
    continue
  fi

  run_pass () {
    local label="$1"; shift
    local logsuffix="$1"; shift

    if http_listener_responds "http://localhost:${PORT}"; then
      echo "::error::[${svc}] ${label}: HARNESS ERROR — the service port is already answering before this pass"
      OVERALL=1
      return
    fi
    echo "==> [${svc}] starting quarkusDev (${label})"
    # FORCE the credentials this job actually created the container with, rather than trusting
    # the service to pick them up from an env var. The fleet convention is
    # `password: ${POSTGRES_PASSWORD:CHANGE_ME_LOCAL_DEV_ONLY}`, and the job env supplies
    # POSTGRES_PASSWORD — but openbank-settlement-service names its expressions
    # QUARKUS_DATASOURCE_USERNAME/PASSWORD instead, so POSTGRES_PASSWORD never reached it and
    # Flyway died on `FATAL: password authentication failed for user "openbank_settlement"` after
    # a 237s compile (run 32289597634). System properties sit above application.yaml in SmallRye's
    # ordinal chain, so they win over any `${...:default}` expression whatever it is spelled.
    if ! DEV_CONTROL_DIR="$(mktemp -d)"; then
      echo "::error::[${svc}] ${label}: HARNESS ERROR — could not create the pass control directory"
      OVERALL=1
      return
    fi
    start_isolated_process "$DEV_CONTROL_DIR/stop" ./gradlew ":${svc}:quarkusDev" --no-daemon \
      -Dquarkus.datasource.jdbc.url="jdbc:postgresql://localhost:5432/${DB}" \
      -Dquarkus.datasource.username="${DBUSER}" \
      -Dquarkus.datasource.password="${POSTGRES_PASSWORD}" \
      "${WORKER_FLAGS[@]}" "${OIDC_FLAGS[@]}" "$@" \
      -Dquarkus.devservices.enabled=false \
      -Dquarkus.console.basic=true \
      --console=plain --quiet \
      > "fuzz-reports/${svc}-boot${logsuffix}.log" 2>&1 &
    DEV_PID=$!

    # Readiness requires the new boot log and an answering socket. An old
    # pass may still serve briefly after TERM; its reply cannot start this pass.
    local UP=0 WAITED=0
    for _ in $(seq 1 90); do
      if grep -Fq 'FUZZ PROCESS SUPERVISOR ERROR:' "fuzz-reports/${svc}-boot${logsuffix}.log"; then break; fi
      if grep -Fq 'Listening on:' "fuzz-reports/${svc}-boot${logsuffix}.log" &&
         http_listener_responds "http://localhost:${PORT}"; then
        UP=1
        break
      fi
      WAITED=$((WAITED + 2))
      sleep 2
    done

    if [ "$UP" != "1" ]; then
      # "failed to boot" is TWO states with opposite fixes, and printing one message for both is
      # how this lane spent eighteen days reporting a broken harness (#6492). A CRASH leaves a
      # terminal failure in the boot log and needs a code or config fix; a TIMEOUT leaves a JVM
      # still working — its log ends mid-progress, its ERROR grep prints nothing, and the fix is
      # time or one less container. Classify from the LOG, never from $DEV_PID (see the wait
      # comment above for why the PID is not a liveness proxy).
      if grep -Fq 'FUZZ PROCESS SUPERVISOR ERROR:' "fuzz-reports/${svc}-boot${logsuffix}.log"; then
        echo "::error::[${svc}] ${label}: HARNESS ERROR — failed to supervise the service process"
      else
        classify_boot_failure "${svc}" "${label}" "fuzz-reports/${svc}-boot${logsuffix}.log" "${WAITED}"
      fi
      OVERALL=1
    else
      echo "==> [${svc}] answered after ${WAITED}s (${label}); fuzzing http://localhost:${PORT}"
      if ! cneg_probe "http://localhost:${PORT}"; then
        echo "::error::[${svc}] ${label}: content-negotiation probe failed (#17597)"
        OVERALL=1
      fi
      # Per-service operation exclusions — the LAST resort, one measured reason and one tracking
      # reference each, because every exclusion is a hole in the coverage this lane exists to
      # prove. An entry with neither is a finding waiting to be hidden.
      EXCLUDE_FLAGS=()
      # v1 refreshSanctionsList downloads and imports a whole external list INSIDE the request (its
      # frozen v1 contract, #14780), so it outlives the 5s request timeout whenever the feed is
      # reachable, and there is no handler answer to judge. Authz-OFF pass only: the authz-ON pass
      # still proves it rejects an anonymous caller. The v2 sibling (202, queued) stays fuzzed. #16341
      if [ "$svc" = "openbank-sanctions-service" ] && [ "$logsuffix" = "-authz-off" ]; then
        EXCLUDE_FLAGS+=(--exclude-operation-id refreshSanctionsList)
      fi
      # refreshAllSanctionsLists used to be excluded here (external-feed fan-out > request
      # window); #9048 made refresh-all answer 202 immediately, so it is fuzzable again.
      # schemathesis 4.x CLI (bumped from 3.39.16 to close 6 Dependabot alerts on transitive
      # starlette/pytest — 3.x hard-caps pytest<9 and starlette<1):
      #   --base-url -> --url; --hypothesis-max-examples -> --max-examples;
      #   --hypothesis-deadline removed (no equivalent); --request-timeout unit ms -> seconds;
      #   --experimental=openapi-3.1 removed (default now); --junit-xml -> --report junit
      #   --report-junit-path
      SCHEMATHESIS_HOOKS="${FUZZ_SERVICES_DIR}/fuzz_response_isolation.py" schemathesis run "$SPEC" \
        --url "http://localhost:${PORT}" \
        --checks not_a_server_error \
        --max-examples "${MAX_EXAMPLES}" \
        --request-timeout 5 \
        "${EXCLUDE_FLAGS[@]}" \
        --report junit --report-junit-path "fuzz-reports/${svc}-junit${logsuffix}.xml" \
        | tee "fuzz-reports/${svc}-fuzz${logsuffix}.log" || OVERALL=1

      # The number that says what the green is WORTH. `Selected` is how many operations
      # schemathesis drove; `Authentication failed` is how many of them only ever answered
      # 401/403 and so tested no handler logic at all.
      local sel blocked
      sel="$(grep -aoE 'Selected: [0-9]+/[0-9]+' "fuzz-reports/${svc}-fuzz${logsuffix}.log" | head -1 || true)"
      blocked="$(grep -aoE 'Authentication failed: [0-9]+ operation' "fuzz-reports/${svc}-fuzz${logsuffix}.log" | grep -oE '[0-9]+' | head -1 || true)"
      echo "==> [${svc}] ${label}: ${sel:-Selected: ?} auth-blocked=${blocked:-0}"

      # Machine-readable exercised-surface record (#5769): the number a pentest
      # attestation's `ops:` field cites. Logs age out with retention; this JSON
      # is the durable artifact check-readiness-attestations.py's R8 refers to.
      # exercised = selected - auth-blocked: operations that only ever answered
      # 401/403 tested NO handler logic and must not inflate the count.
      local sel_n
      sel_n="$(printf '%s' "${sel}" | grep -oE 'Selected: [0-9]+' | grep -oE '[0-9]+' | head -1 || true)"
      cat > "fuzz-reports/${svc}-ops${logsuffix}.json" <<OPSJSON
{
  "service": "${svc}",
  "lane": "${label}",
  "selected": ${sel_n:-0},
  "auth_blocked": ${blocked:-0},
  "exercised": $(( ${sel_n:-0} - ${blocked:-0} )),
  "max_examples": "${MAX_EXAMPLES}",
  "run": "${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-?}/actions/runs/${GITHUB_RUN_ID:-?}",
  "date": "$(date -u +%F)"
}
OPSJSON

      # A pass that drove ZERO operations tested nothing, and its green reads exactly like a
      # finding-free run — the 2026-08-18 run reported 7 failures of 23 where six had never
      # sent a request, and the job list rendered both kinds identically. Fail LOUDLY, worded
      # as a harness error so triage does not read it as an HTTP-surface finding.
      local selected_n
      selected_n="$(printf '%s' "${sel}" | grep -oE 'Selected: [0-9]+' | grep -oE '[0-9]+' | head -1 || true)"
      if [ -z "${selected_n}" ] || [ "${selected_n}" -eq 0 ]; then
        echo "::error::[${svc}] ${label}: HARNESS ERROR — schemathesis drove ${selected_n:-no} operations (Selected: ${sel:-?}). The service likely never booted or its OpenAPI was unreachable; this pass is not evidence about the HTTP surface."
        OVERALL=1
      fi

      # A census of causes, printed next to the count (triage aid, not a verdict — see header).
      local census
      census="$(sed 's/\x1b\[[0-9;]*m//g' "fuzz-reports/${svc}-boot${logsuffix}.log" 2>/dev/null \
        | grep -a " ERROR " \
        | sed 's/\[[a-z][a-z.]*\.[A-Za-z]*\]//g' \
        | grep -oE '[a-zA-Z_]+(\.[a-zA-Z_]+)+\.[A-Za-z]+(Exception|Error):' \
        | sed 's/.*\.//;s/:$//' \
        | sort | uniq -c | sort -rn | sed 's/^/      /' || true)"
      if [ -n "${census}" ]; then
        echo "==> [${svc}] ${label}: exception classes seen (triage aid, NOT a verdict):"
        echo "${census}"
      fi
    fi

    if ! cleanup_dev_pass; then
      echo "::error::[${svc}] ${label}: HARNESS ERROR — failed to stop the owned process tree"
      OVERALL=1
    fi
    if http_listener_responds "http://localhost:${PORT}"; then
      echo "::error::[${svc}] ${label}: HARNESS ERROR — socket still answers after cleanup"
      OVERALL=1
    fi
  }

  run_pass "authz ON" ""
  run_pass "authz OFF" "-authz-off" \
    -Dquarkus.security.auth.enabled-in-dev-mode=false \
    -Dauthz.enforce=false

  # Containers only — run_pass already stopped each pass's JVM.
  docker rm -f fuzz-pg >/dev/null 2>&1 || true
  docker rm -f fuzz-redis >/dev/null 2>&1 || true
  [ -n "${STUB_PID}" ] && kill "${STUB_PID}" 2>/dev/null || true
done

exit "$OVERALL"
