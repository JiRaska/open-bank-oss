# Edge proxy and WAF

The shared Envoy edge (ADR-0324) serves every public host. Coraza with the OWASP Core Rule Set
(CRS) runs inside the proxy as a module, so the WAF needs no pod of its own.

| Policy | Scope | Mode |
|---|---|---|
| `developer-portal/waf-extension.yaml` | developer portal | blocking |
| `pact-broker/waf-extension.yaml` | contract broker | blocking, URL and headers only |
| `envoy-gateway/waf-baseline.yaml` | every other HTTPS listener, less its written exemptions | detection only |

Dashboard: *OpenBank — Customer API Health (Edge)*, row *Web application firewall*.
Before any change: `python3 openbank-infra/tests/edge-waf/run.py`. It loads the policies into the
proxy image the cluster runs; Kubernetes accepts rules that do not compile.

The access log records the IDs of matched rules (`waf_rules`), never the matched text. The module
also logs the matched text itself, which can hold personal data. Alloy drops those lines before Loki;
they stay in the proxy's container log on the node until it rotates, so do not copy them elsewhere. Keep that drop stage in place when you change either side.

## Tune out a false positive

1. On the dashboard, find the route and rule ID that match normal traffic.
2. Read the requests in Loki: `{namespace="envoy-gateway-system"} |= "waf_rules" |= "<rule id>"`.
3. Exclude the narrowest thing that works, placed before the CRS includes, with an ID below 100000:
   `SecRule REQUEST_URI "@beginsWith /path" "id:10101,phase:1,t:none,nolog,pass,ctl:ruleRemoveTargetById=942100;ARGS:name"`.
4. Add the request to `LEGIT` in the test, so the exclusion cannot be lost.

Do not raise the anomaly threshold or remove a whole rule family for one route.

## Promote a host to blocking

Only when, over at least 7 days that include normal use of the host:

- rule `949110` (threshold reached) matched no legitimate request on its route;
- rules `10010` and `10011` (input over a cap) matched no legitimate request either: such requests are
  not inspected, so `949110` says nothing about them, and a blocking policy refuses them;
- every exclusion it needed is in git and in the test.

Then add a route-scoped `EnvoyExtensionPolicy` like the developer portal's, with
`SecRuleEngine On`. It replaces the baseline for that route. Promote one host at a time, static
and low-traffic hosts first and payment routes last. If the policy covers the whole listener, move
the listener from `targetRefs` in `waf-baseline.yaml` to its exemptions, naming the policy. Body inspection costs far more than URL and
header inspection, so turn it on only with the caps the portal policy uses.

## Virtual patch

To block one known exploit while the service fix ships, add a rule for the exact path and
parameter to the policy that covers the host, with `deny,status:403` and an ID from 10900 to
10999. It works only where the engine is `On`; on a detection-only host it records matches. Put
the tracking issue and the removal date in a comment next to the rule. The service fix is the
remedy, and the rule goes away with it.

## Roll back

Revert the commit that changed the policy; ArgoCD applies it within minutes. Setting
`SecRuleEngine DetectionOnly` stops all blocking and keeps the signal; change `blocking policy` to
`detection policy` in the listener's exemption as well, or the coverage gate fails.

## Streaming routes

The module holds request headers until the first body byte arrives. Before exposing a gRPC or other
bidirectional stream whose client waits for the server first, exempt its listener or test it.

## Upgrade the module

The `Edge WAF smoke` workflow opens an issue when a newer release exists.

1. Check that the release supports the proxy's Envoy version.
2. Change the tag and digest in `gateway.yaml` and run the test.
3. Merge. The proxies roll one at a time under their disruption budget.
4. After the proxies rolled, wait 15 minutes, then check that `EdgeConfigRejected` and `EdgeWafNotLoaded` stay quiet and that rule matches on the
   dashboard look as before.

When the Envoy Gateway chart moves, the test fails until its `CHART` and `ENVOY` lines name the new
default proxy image.

## Alerts

### EdgeConfigRejected

Envoy refused an update and still serves the old configuration, so every later edge change is
ignored too. Search the proxy log for `Failed to load configuration`; a duplicate or misspelled WAF
rule is the usual cause. Revert it. The alert clears by itself after a while, and that does not mean
the config was applied; the fix is done when a new update no longer adds to the counter.

### EdgeBackendNoHealthyEndpoint

The label names the route: `httproute/<namespace>/<route>/rule/<n>`. Look at the pods and the
Service endpoints in that namespace. The edge itself is fine.

### EdgeRouteFailing

The service behind the named route fails or cannot be reached. Check its pods first, then its logs.

### EdgeServerErrors

Group the access log by `route_name` and `response_code_details`. `via_upstream` means the service
answered 5xx. Anything else was produced by the proxy, most often because no backend was reachable.

### EdgeProxyCpuSaturated

Compare request rate with WAF time per request on the dashboard. If one client drives it, add or
lower the route's rate limit, which runs before the WAF. If inspection itself is expensive, lower
the caps in the policy.

### EdgeMetricsAbsent

Check that the proxy pods run and that the `PodMonitor` in `podmonitors.yaml` still selects them.
After an Envoy upgrade, check whether a metric was renamed.

### EdgeWafNotLoaded

The alert names each affected proxy pod. Check that the WAF policies are `Accepted`, that the module image volume is
mounted, and that `EnvoyProxy.spec.dynamicModules` still lists `composer`.
