#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# A third party reads a synthetic customer's accounts, starts a domestic payment between two of them,
# and reads its status until the payment is settled. The balance must drop by exactly the amount.
#
# SANDBOX AND SYNTHETIC CUSTOMERS ONLY: it moves money between the two accounts it is given.
#
# Needs: both accounts belong to one synthetic customer with an enrolled device, who approves twice
# (the consent, then the payment); payment initiation switched on in the deployment
# (OPENBANK_PSD2_PAYMENT_INITIATION_ENABLED, off by default: the payment step then ends with HTTP 503);
# a client certificate of a registered sandbox TPP; the listener reachable, for example through
#   kubectl -n psd2 port-forward svc/psd2-service 8443:8443
#
#   TPP_CERT=tpp.crt TPP_KEY=tpp.key SERVER_CA=ca.crt \
#   DEBTOR_IBAN=CZ... CREDITOR_IBAN=CZ... AMOUNT=1.00 ./sandbox-xs2a-e2e.sh
#
# Exit 0 only when every step was observed. A missing answer is a failure, never a pass.
set -euo pipefail

: "${TPP_CERT:?}" "${TPP_KEY:?}" "${SERVER_CA:?}" "${DEBTOR_IBAN:?}" "${CREDITOR_IBAN:?}"
AMOUNT="${AMOUNT:-1.00}"
HOST="${PSD2_HOST:-psd2-service.psd2.svc}"
CONNECT="${PSD2_CONNECT:-127.0.0.1:8443}"
WAIT_SECONDS="${WAIT_SECONDS:-300}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

say() { printf '%s\n' "$*"; }
die() { printf 'FAILED: %s\n' "$*" >&2; exit 1; }
uuid() { uuidgen | tr '[:upper:]' '[:lower:]'; }

# request METHOD PATH [curl args...]; the body goes to $WORK/body, the HTTP status to stdout.
request() {
  local method="$1" path="$2"
  shift 2
  curl --silent --show-error --max-time 30 --cacert "$SERVER_CA" --connect-to "$HOST:8443:$CONNECT" \
    --request "$method" --header 'Content-Type: application/json' --header 'Accept: application/json' \
    --output "$WORK/body" --write-out '%{http_code}' "$@" "https://$HOST:8443$path"
}
tpp() { request "$@" --cert "$TPP_CERT" --key "$TPP_KEY"; }
field() { jq --exit-status --raw-output "$1" "$WORK/body" || die "no $1 in the answer"; }
expect() { [ "$1" = "$2" ] || die "$3: HTTP $1 instead of $2: $(head -c 400 "$WORK/body")"; }

# poll PATH JQ_FILTER WANTED FATAL_REGEX
poll() {
  local deadline=$((SECONDS + WAIT_SECONDS)) now=""
  while [ "$SECONDS" -lt "$deadline" ]; do
    expect "$(tpp GET "$1" --header "X-Request-ID: $(uuid)")" 200 "GET $1"
    now="$(field "$2")"
    [ "$now" = "$3" ] && return 0
    [[ "$now" =~ ^($4)$ ]] && die "GET $1 ended as $now"
    sleep 5
  done
  die "GET $1 is still $now after ${WAIT_SECONDS}s"
}

available() {
  expect "$(tpp GET "/v1/accounts/$1/balances" --header "Consent-ID: $CONSENT" \
    --header "X-Request-ID: $(uuid)")" 200 "balances"
  field '.balances[] | select(.balanceType == "interimAvailable") | .balanceAmount.amount'
}

say "1. Without a certificate nothing is read, whatever the headers claim"
code="$(request GET /v1/accounts --header 'X-TPP-ID: PSDCZ-CNB-SANDBOX001' 2>/dev/null || true)"
case "$code" in 401 | 000) ;; *) die "HTTP $code without a certificate" ;; esac

say "2. Consent for both accounts"
accounts="$(jq -n --arg a "$DEBTOR_IBAN" --arg b "$CREDITOR_IBAN" '[{iban: $a}, {iban: $b}]')"
valid="$(jq -nr 'now + 86400 * 30 | strftime("%Y-%m-%d")')"
jq -n --argjson a "$accounts" --arg v "$valid" '{access: {accounts: $a, balances: $a},
  recurringIndicator: true, validUntil: $v, frequencyPerDay: 4, combinedServiceIndicator: false}' > "$WORK/consent"
expect "$(tpp POST /v1/consents --header "X-Request-ID: $(uuid)" --data "@$WORK/consent")" 201 "consent"
CONSENT="$(field .consentId)"
say "   waiting for the customer to approve the consent on their device"
poll "/v1/consents/$CONSENT/status" .consentStatus valid 'rejected|expired|revokedByPsu|terminatedByTpp'

say "3. Accounts and the opening balance"
expect "$(tpp GET /v1/accounts --header "Consent-ID: $CONSENT" --header "X-Request-ID: $(uuid)")" 200 "accounts"
debtor="$(field ".accounts[] | select(.iban == \"$DEBTOR_IBAN\") | .resourceId")"
before="$(available "$debtor")"

say "4. Domestic payment, sent twice with one X-Request-ID"
jq -n --arg d "$DEBTOR_IBAN" --arg c "$CREDITOR_IBAN" --arg amount "$AMOUNT" '{
  debtorAccount: {iban: $d}, creditorAccount: {iban: $c}, creditorName: "Synthetic Payee",
  instructedAmount: {currency: "CZK", amount: $amount}, variableSymbol: "15016"}' > "$WORK/payment"
request_id="$(uuid)"
expect "$(tpp POST /v1/payments/domestic-cz --header "X-Request-ID: $request_id" --data "@$WORK/payment")" 201 "payment"
payment="$(field .paymentId)"
[ "$(field .transactionStatus)" != ACSC ] || die "settled before the customer approved it"
expect "$(tpp POST /v1/payments/domestic-cz --header "X-Request-ID: $request_id" --data "@$WORK/payment")" 201 "repeat"
[ "$(field .paymentId)" = "$payment" ] || die "the repeated request started a second payment"

say "5. Status until settlement"
say "   waiting for the customer to approve the payment on their device"
poll "/v1/payments/domestic-cz/$payment/status" .transactionStatus ACSC 'RJCT|CANC'

say "6. The money moved, once"
after="$(available "$debtor")"
jq -ne --argjson b "$before" --argjson a "$after" --argjson x "$AMOUNT" \
  '(($b - $a - $x) * 100 | round) == 0' > /dev/null || die "balance went from $before to $after for $AMOUNT"

say "PASSED: payment $payment is ACSC and the available balance went from $before to $after CZK"
