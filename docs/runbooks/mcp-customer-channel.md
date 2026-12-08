# Customer MCP channel alerts (ADR-0384 D6)

Rules: `openbank-infra/gitops/components/observability/prometheus-rules-mcp-customer.yaml`.
Tests: `openbank-infra/tests/promtool/mcp_customer_alerts_test.yaml`.
Series: `openbank_mcp_customer_rejected_total{layer,reason,client,synthetic}` and
`openbank_mcp_tool_calls_total{...,channel,client,synthetic}` from `McpMetricsAdapter`.
No series carries a party, grant, key or subject; per-party history is the warehouse's (ADR-0384 D3).

## McpCustomerReplayStoreUnavailable

Critical. Customer admission refuses requests with `reason="replay_store_unavailable"`: the DPoP
replay store cannot be reached and the channel fails closed (every customer request answers 503).
The store has no readiness check on purpose, so staff and agent traffic keep working and this alert
is the only signal of the outage.

1. Check the replay store pods and their recent restarts.
2. Check mcp-service logs for store connection errors.
3. Do not disable replay protection to restore service: failing closed is the control.

## McpDownstreamBreakerOpen

Warning. A circuit breaker on one of mcp-service's downstream read clients has opened at least
three times in 10 minutes, sustained for 5 minutes (`ft_circuitbreaker_opened_total{method}`,
#18024); a single open that recovers does not fire. Breakers are per client method and shared by
all callers, so while one is open that tool answers "unavailable" for every customer and agent. Only
5xx and transport failures count; a 4xx (customer input) never does.

1. The `method` label names the client and therefore the downstream service: check that service's
   health, error rate and recent deploys.
2. mcp-service itself is the messenger: restarting it resets the breaker and re-exposes the downstream
   to full load, so do not.
3. The breaker half-opens after its delay and closes after two successes once the downstream recovers.

## McpCustomerGrantProjectionStale

The delegation service reports its projection schedule, but none of its replicas has produced
a fresh grant count for 15 minutes. The operator console withholds both totals until a worker
successfully counts grants again.

1. Check the delegation service scrape targets, pod restarts and the `mcp-grant-projection` heartbeat.
2. Check the scheduler and database connection errors since the last successful count.
3. Verify that both totals reappear after a successful refresh. Zero is a valid measured count.

## McpCustomerDpopRejectSpike

Warning. Over 20% of one client's real requests fail DPoP for 10m (nonce handshakes excluded).

1. Split by `reason`: `stale_iat` suggests clock skew, `htu_mismatch` / `bad_sig` a client release,
   `replay` / `jkt_mismatch` a replayed or stolen proof.
2. A replay or key-mismatch pattern on one client is a candidate for the single-actor client
   suspension (ADR-0384 D4). That action does not exist yet, and there is no in-service block for
   one client. Escalate to the platform on-call and the MCP channel owner, and record the client
   and the reason mix.

## McpRefreshFamilyRevocationSpike

Warning. In one hour, three or more refresh-token families of one MCP client were revoked because
a rotated refresh token was replayed (#16608). Keycloak's `openbank-mcp-family-revocation` listener
writes one line per replay: `client_id` plus a keyed `subject_ref`. The line never carries a raw
subject, token material, session id or IP.

1. In Loki, `{namespace="iam"} |= "event=mcp_refresh_family_revoked"`, group by `subject_ref`.
   - The same reference repeating means one customer's client is replaying, either from a retry bug
     or because one stolen token is in use.
   - Many distinct references mean the platform side: a client release that replays, or a breach
     of the platform's token store.
2. `subject_ref=unkeyed` means the listener has no subject key, so customers cannot be told apart.
   Provision `KC_SPI_EVENTS_LISTENER__OPENBANK_MCP_FAMILY_REVOCATION__SUBJECT_KEY` from the secret
   store.
3. A platform-side pattern is a candidate for the single-actor client suspension (ADR-0384 D4).
   Escalate to the platform on-call and the MCP channel owner, as for `McpCustomerDpopRejectSpike`.

### Rollout gates

This signal is dark until all of the following owner-controlled rollout steps are complete:

1. **Rebuild and deploy the Keycloak image** from the Dockerfile containing the extension. The realm
   setting alone cannot load a provider that is absent from the running image.
2. **Reconcile the live customers realm** through runbook 0009 (or an owner-controlled admin update)
   so its event-listener list is exactly `["openbank-mcp-family-revocation"]`. Do not restore
   `jboss-logging`; #18002 deliberately keeps generic realm events out of the log pipeline.
   `--import-realm` on a cold start is not a live-realm reconciliation.
3. **Provision the subject key** as
   `KC_SPI_EVENTS_LISTENER__OPENBANK_MCP_FAMILY_REVOCATION__SUBJECT_KEY` from the secret store.
   Until the owner does this, the listener deliberately emits `subject_ref=unkeyed`; it never falls
   back to the raw subject.

The committed template and Loki ConfigMap do not perform any of these live actions by themselves.

## McpCustomerClientErrorRate

Warning. One client's policy and downstream refusals are over three times the channel's ratio.

1. Compare the client's `reason` mix with the others'. `policy_deny` concentrated on one client is
   a client asking for tools its grants do not allow.
2. `downstream_error` concentrated on one client points at the arguments it sends; check the
   downstream service's error logs for the same window.

## McpCustomerProposalRejectionHigh

Over the last 24 hours, customers rejected more than half of at least 20 decisions
for the same MCP client. The condition must hold for 15 minutes. Compare the client's
draft descriptions, recipients and amounts in the customer's approval journey using
the authorised support tools. Check whether an affected client version changed how
it describes draft instructions. The ratio uses only approvals and rejections with a
confirmed customer origin. Check `openbank_mcp_customer_proposals_unclassified_total`
for activity on grants with no retained selection evidence. Customer and synthetic traffic
are kept distinct. An approval records the customer's decision in the app.
Check the payment service independently for settlement.

## McpCustomerChannelNoTraffic

Warning. The same hour yesterday carried at least 50 real customer-channel requests and the last
hour carried none at all: no completed tool calls and no refusals. Synthetic canary traffic is not
counted, so a running canary does not hide it. Requests are not reaching mcp-service, which also
silences every ratio alert above.

1. Check the customer route and the gateway in front of it: listener status, certificate expiry,
   recent changes to the route.
2. Fetch the protected-resource metadata document from outside the cluster. Clients that cannot
   read it never send a request.
3. Only then check mcp-service itself (`up`, restarts). A pod roll alone does not fire this alert:
   the old pod's samples stay inside the one-hour window.
4. A quiet hour that is genuinely quiet (a public holiday) clears on its own when traffic returns.

## SLO burn alerts (openbank-mcp-customer-availability / -latency)

Pyrra burn-rate alerts from `pyrra-slo-mcp-customer.yaml`. Availability counts SERVER-SIDE failures
(`openbank_mcp_tool_call_failures_total{kind="error"}`: a tool or downstream fault, or a PDP outage)
against completed customer tool calls that policy did not refuse (real traffic only). A client's
invalid params (`kind="invalid_params"`) and a tool that is not wired yet (`kind="unavailable"`) are
not failures here.
Latency is the share of those calls that finish within the 1.073741824 s histogram bucket.

1. Availability burn: split `openbank_mcp_tool_call_failures_total{channel="customer",kind="error"}`
   by `tool`. One tool points at its downstream service; all tools at once points at the PDP or the
   delegation lookup.
2. Latency burn: compare `openbank_mcp_tool_call_duration_seconds` by `tool`; the PDP round trip is
   included in every call.
3. Requests refused before a tool ran (replay store, throttles) are not in this SLI; the
   McpCustomerReplayStoreUnavailable alert covers the store outage.
