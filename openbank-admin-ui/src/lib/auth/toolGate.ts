// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { auth } from "@/auth"
import { decodeRepeated, stillPercentEncoded, stripUrlDroppedPathChars } from "@/lib/auth/canonicalPath"
import { hasPermission, type Permission } from "@/lib/auth/roles"
import { sameOriginPath } from "@/lib/auth/safeCallbackPath"

/**
 * ADR-0234 — the identity-aware edge gate's DECISION, shared by its two edge contracts:
 *
 *   - `/api/gate?tool=<t>`            nginx `auth_request` (ingress-nginx, until ADR-0324 Phase 5)
 *   - `/api/gate/<t>/<original uri>`  Envoy Gateway `SecurityPolicy.extAuth` (ADR-0324 Phase 2)
 *
 * The edges differ only in how they spell the answer (see the two route files); the session
 * check, the allow-list and the deny-list below are one piece of code so the two edges cannot
 * drift apart while both serve traffic.
 */

/**
 * Tools reachable through the gate, and the permission each one requires.
 *
 * An ALLOW-list keyed by the tool the EDGE names — `?tool=` hard-coded in the Ingress
 * auth-url, or the path segment hard-coded in the SecurityPolicy's `extAuth.http.path` — an
 * unknown tool is denied, so adding an edge route without adding it here fails closed rather
 * than open.
 *
 * The permission is the SAME one the Sidebar uses to decide whether to render
 * the link, deliberately: a gate wider than the nav hides access nobody can
 * find, a gate narrower than the nav renders a link that 403s. Expressing both
 * as `system:view` means widening access is one edit in `roles.ts`, not two
 * edits kept in sync.
 *
 * Grafana's own `role_attribute_path` (kube-prometheus-stack values) then maps
 * ROLE_ADMIN→Admin and ROLE_OPERATOR→Editor. The gate is the coarse "may you
 * reach it at all" layer; the tool's own SSO decides what you can do inside.
 */
export const TOOL_PERMISSIONS: Record<string, Permission> = {
  grafana: "system:view",
  "posture-reports": "posture-reports:view",
  alertmanager: "system:view",
  pyrra: "system:view",
}

/**
 * PER-TOOL deny-list: roles refused for a specific tool, whatever else they carry.
 *
 * `demo@openbank.local` is a PUBLIC account — its credentials are handed out —
 * and in the sandbox realm it holds ROLE_ADMIN, ROLE_OPERATOR, ROLE_COMPLIANCE,
 * ROLE_AUDITOR, ROLE_PAYMENTS and ROLE_VIEWER alongside ROLE_DEMO, so that it can
 * show every console page. Those roles were harmless while the tools had no route;
 * ADR-0234 gave them one, and the permission check alone then admits the public
 * account everywhere.
 *
 * The demo account is DELIBERATELY still admitted to Grafana and Pyrra, because a
 * greyed-out console is a worse outcome than a read-only one — the point of the
 * account is that a visitor sees a working platform. It is held to the least
 * privilege each tool can express instead:
 *
 *   - Grafana: `role_attribute_path` (kube-prometheus-stack) tests ROLE_DEMO FIRST
 *     and maps it to Viewer. Viewer sees dashboards; it does not get Explore, which
 *     is what would otherwise expose the raw Prometheus/Loki/Tempo streams.
 *     Two provisioned boards still publish the security evidence `/api/security`
 *     denies the public account — Security KPIs (`openbank_security_kpi_*`) and
 *     SOC (`openbank_audit_chain_*`, Falco). Those UIDs are refused for ROLE_DEMO
 *     when the edge forwards the original URI. Grafana Viewer can also POST
 *     arbitrary PromQL to `/api/ds/query`, so the same series, any `__name__`
 *     matcher, Tempo traces, and the Grafana 13 dashboard list (which returns
 *     full board JSON) are refused. Label-only Prometheus selectors are refused
 *     because `{job="observability/openbank-services"}` returns audit-chain
 *     values without naming the series. LogQL pipelines that never spell Falco
 *     (`{pod!~"nomatch"} | json`, `{namespace="kyverno"}`) are refused too.
 *     A LogQL selector without an allowlisted namespace is refused, so a
 *     filename or app matcher cannot read those streams either.
 *     Unfiltered `ALERTS` is refused; the NOC board excludes Security, AuditChain,
 *     Falco, and Kyverno alert names. Grafana alerting APIs are refused.
 *     Grafana browse still uses search. Grafana itself stays reachable.
 *     Engineering Pulse may still read snapshot age
 *     (`openbank_security_kpi_generated_timestamp_seconds`).
 *   - Pyrra: the UI stays reachable. Pyrra v0.10 forwards browser PromQL through
 *     `prometheus.v1.PrometheusService`, so ROLE_DEMO query bodies are inspected
 *     with the same series deny as Grafana.
 *   - Alertmanager: DENIED, and it is the exception because it has no role model at
 *     all. Its UI is its API: anything that can load the page can silence or expire
 *     an alert on the whole platform. There is no read-only Alertmanager to offer,
 *     so the choice is "can mute production alerting" or "not admitted", and for a
 *     public account that is not a close call.
 *
 * Keyed by tool rather than global so that adding a tool forces the question
 * "what is the least privilege this one can express?" instead of inheriting an
 * answer. The Sidebar renders a denied tool as a disabled entry with the
 * demo-account tooltip, so it reads as deliberate rather than broken.
 *
 * Forbidden rather than unauthenticated — re-authenticating cannot help, and a
 * login redirect would loop the user through login.
 */
const TOOL_DENIED_ROLES: Record<string, readonly string[]> = {
  alertmanager: ["ROLE_DEMO"],
  // Open findings with evidence. The public account must never read them, even if someone
  // later gives it the client role by mistake.
  "posture-reports": ["ROLE_DEMO"],
}

/**
 * Grafana dashboard UIDs whose panels read the same security evidence the console
 * already denies ROLE_DEMO. Keep Grafana Viewer open for every other board.
 */
export const DEMO_DENIED_GRAFANA_UIDS = [
  "openbank-security-kpis",
  "openbank-soc",
] as const

const GRAFANA_UID_PATH = /(?:^|\/)(?:d|d-solo|dashboard\/db|api\/dashboards\/uid|dashboards)\/([^/?#]+)/
/** Grafana 13 list returns every board's spec, including the denied security boards. Browse uses search. */
const GRAFANA_DASHBOARD_LIST = /\/apis\/dashboard\.grafana\.app\/[^/]+\/namespaces\/[^/]+\/dashboards\/?$/
/** Classic fetch by numeric id skips the UID deny. Grafana 13 loads boards by UID. */
const GRAFANA_DASHBOARD_BY_ID = /(?:^|\/)api\/dashboards\/id\/\d+/
/** Alerting UI and Prometheus/Grafana alert APIs return firing SOC and security-KPI alerts. */
const GRAFANA_DEMO_DENIED_ALERT_PATH =
  /\/(?:alerting|api\/alertmanager|api\/ruler)(?:\/|$)|\/api\/v1\/(?:alerts|rules)(?:\/|$)|\/api\/prometheus\/grafana\/api\/v1\/(?:alerts|rules)|\/provisioning\/alert-rules/
/** Tempo is reachable by numeric datasource id as well as uid. Prometheus uses /api/v1. */
const GRAFANA_TEMPO_PROXY_PATH =
  /\/datasources\/proxy\/(?:uid\/)?[^/]+\/(?:tempo\/)?(?:querier\/)?api\/(?:v2\/)?(?:search|traces|echo|metrics)(?:\/|$)/
/** A snapshot or public dashboard can republish a denied security board's JSON. */
const GRAFANA_DEMO_DENIED_SNAPSHOT_PATH =
  /\/(?:api\/)?(?:dashboard\/)?snapshots(?:\/|$)|\/dashboard\/snapshot(?:\/|$)|\/(?:api\/)?(?:dashboards\/)?public-dashboards(?:\/|$)|\/api\/public\/dashboards(?:\/|$)/
/** NOC may still count platform alerts after security, SOC, Falco, and Kyverno names are excluded. */
const DEMO_NOC_ALERT_EXCLUSION =
  /alertname\s*!~\s*["']Security\.\*\|AuditChain\.\*\|Falco\.\*\|Kyverno\.\*["']/

/** PromQL/LogQL/TraceQL the public demo account must not run through Grafana Viewer. */
const DEMO_DENIED_GRAFANA_QUERY = [
  /openbank_security_(?!kpi_generated_timestamp_seconds\b)/,
  /(?:netpol_coverage_pct|dependency_freshness_score|credentials_overdue|credentials_undeclared|fuzz_coverage_pct|fuzz_tested_operations|fuzz_in_scope_operations|threat_models_stale|dependabot_queue_|dependabot_oldest_open_days)/,
  /openbank_audit_/,
  /openbank:audit_/,
  /kyverno_/,
  /namespace\s*=~?\s*["'][^"']*falco/,
  /team\s*=~?/,
  /__name__\s*=~?/,
  /falco/i,
  /Security(?:FuzzCoverageRegression|CredentialRotationOverdue|ThreatModelStale|DependabotCriticalOpenOld)/,
  /AuditChain(?:Broken|NeverVerified|VerificationStale)/,
  /FalcoCriticalRuntimeDetection/,
  /Kyverno[A-Z]/,
  /SecurityKpi/,
  /(?:^|\/)(?:api\/)?datasources\/(?:proxy\/)?uid\/tempo\b/,
  /"uid"\s*:\s*"tempo"/,
  /"type"\s*:\s*"tempo"/,
  /"queryType"\s*:\s*"(?:traceql|traceqlSearch|serviceMap)"/,
  /resource\.service\.name/,
]

function grafanaOriginalPath(originalUri: string): string | null {
  if (originalUri.startsWith("/")) return sameOriginPath(originalUri)
  try {
    const parsed = new URL(originalUri)
    return sameOriginPath(`${parsed.pathname}${parsed.search}`)
  } catch {
    return sameOriginPath(`/${originalUri}`)
  }
}

function collapseGrafanaDotSegments(pathname: string): string {
  // Decode can reveal `..` after URL normalization already ran. Collapse those
  // segments so `metadataX/%2e%2e/metadata` is inspected as `/metadata`.
  const parts = pathname.split("/")
  const out: string[] = []
  for (const part of parts) {
    if (part === "" || part === ".") continue
    if (part === "..") {
      out.pop()
      continue
    }
    out.push(part)
  }
  return `/${out.join("/")}`
}

function decodeGrafanaPathname(pathname: string): string {
  // Envoy can forward a percent-encoded dashboard UID. Grafana then decodes it
  // and serves the denied board, so the gate must decode before matching.
  // URL parsers also drop a trailing NUL or space, so the UID match must too.
  // Grafana treats `;` as a matrix parameter, so the UID compare must drop it.
  const decoded = collapseGrafanaDotSegments(stripUrlDroppedPathChars(decodeRepeated(pathname)))
  return decoded.split('/').map(part => part.split(';', 1)[0]).join('/')
}

function grafanaDatasourceForwardedPath(pathname: string): string | null {
  // Grafana 13 Prometheus metadataRequest uses plugin resources, not the proxy
  // URL. The experimental /apis datasource group is off by default, but denying
  // only the proxy path would reopen the catalog if that flag flips.
  const proxyAt = pathname.indexOf("/datasources/proxy/")
  if (proxyAt >= 0) return pathname.slice(proxyAt + "/datasources/proxy/".length)

  const uidAt = pathname.indexOf("/datasources/uid/")
  if (uidAt >= 0) {
    const afterUid = pathname.slice(uidAt + "/datasources/uid/".length)
    const slash = afterUid.indexOf("/")
    if (slash >= 0 && afterUid.slice(slash).startsWith("/resources/")) {
      return afterUid.slice(slash + "/resources/".length)
    }
  }

  const dsAt = pathname.indexOf("/datasources/")
  if (dsAt >= 0) {
    const afterDs = pathname.slice(dsAt + "/datasources/".length)
    const slash = afterDs.indexOf("/")
    if (slash > 0 && /^\d+$/.test(afterDs.slice(0, slash)) && afterDs.slice(slash).startsWith("/resources/")) {
      return afterDs.slice(slash + "/resources/".length)
    }
  }

  const apiAt = pathname.indexOf(".datasource.grafana.app/")
  if (apiAt >= 0) {
    const resAt = pathname.indexOf("/resources/", apiAt)
    if (resAt >= 0) return pathname.slice(resAt + "/resources/".length)
  }
  return null
}

function grafanaProxyPathHasApi(pathname: string, apiPath: string): boolean {
  // `.+` between `/datasources/proxy/` and the Prometheus catalog API is polynomial
  // on a URI that repeats that prefix. Scan the decoded path instead.
  const rest = grafanaDatasourceForwardedPath(pathname)
  if (rest == null) return false
  // Plugin resources paths start at `api/v1/...`; proxy paths keep a `/api/v1/...` suffix.
  const forwarded = rest.startsWith("/") ? rest : `/${rest}`
  let from = 0
  while (from <= forwarded.length) {
    const apiAt = forwarded.indexOf(apiPath, from)
    if (apiAt < 0) return false
    const after = forwarded.slice(apiAt + apiPath.length)
    // `/api/v1/metadata` must not match the prefix of `/api/v1/metadataX`.
    if (after === "" || after.startsWith("/")) return true
    from = apiAt + 1
  }
  return false
}

function grafanaTempoForwardedDenied(pathname: string): boolean {
  const rest = grafanaDatasourceForwardedPath(pathname)
  if (rest == null) return false
  const forwarded = rest.startsWith("/") ? rest : `/${rest}`
  return /\/(?:tempo\/)?(?:querier\/)?api\/(?:v2\/)?(?:search|traces|echo|metrics)(?:\/|$)/.test(forwarded)
}

/** True when a Grafana original URI names a dashboard ROLE_DEMO must not open. */
export function grafanaUriDeniedForDemo(originalUri: string | null | undefined): boolean {
  if (!originalUri) return false
  const path = grafanaOriginalPath(originalUri)
  if (!path) return false
  const pathname = decodeGrafanaPathname(path.split("?")[0] ?? path)
  // A leftover `%XX` can still be decoded by Grafana after this gate.
  if (stillPercentEncoded(pathname)) return true
  if (GRAFANA_DASHBOARD_LIST.test(pathname) || GRAFANA_DASHBOARD_BY_ID.test(pathname)) return true
  if (GRAFANA_DEMO_DENIED_ALERT_PATH.test(pathname)) return true
  if (GRAFANA_TEMPO_PROXY_PATH.test(pathname) || grafanaTempoForwardedDenied(pathname) || GRAFANA_DEMO_DENIED_SNAPSHOT_PATH.test(pathname)) return true
  // Metric names and metadata enumerate the same security series the query deny hides.
  // Label values for a named label, such as postgres `cluster`, stay reachable.
  // TSDB status and scrape targets list those same metric names without a PromQL query.
  if (grafanaProxyPathHasApi(pathname, "/api/v1/metadata")) return true
  if (grafanaProxyPathHasApi(pathname, "/api/v1/labels")) return true
  if (grafanaProxyPathHasApi(pathname, "/api/v1/label/__name__/values")) return true
  if (grafanaProxyPathHasApi(pathname, "/api/v1/status/tsdb")) return true
  if (grafanaProxyPathHasApi(pathname, "/api/v1/targets")) return true
  const match = pathname.match(GRAFANA_UID_PATH)
  const uid = match?.[1]
  return !!uid && (DEMO_DENIED_GRAFANA_UIDS as readonly string[]).includes(uid)
}

function decodeGrafanaQueryText(text: string): string {
  // Grafana and a caller can percent-encode a query more than once.
  // A single decode leaves `%7Bnamespace=...%7D`, which hides the selector.
  let current = text
  for (let i = 0; i <= text.length; i++) {
    try {
      const next = decodeURIComponent(current.replace(/\+/g, " "))
      if (next === current) return current
      current = next
    } catch {
      return current
    }
  }
  return current
}

function decodeJsonUnicodeEscapes(text: string): string {
  return text.replace(/\\u([0-9a-fA-F]{4})/g, (_, hex: string) =>
    String.fromCharCode(Number.parseInt(hex, 16)),
  )
}

function collectJsonStrings(value: unknown, into: string[]): void {
  if (typeof value === "string") {
    into.push(value)
    return
  }
  if (Array.isArray(value)) {
    for (const item of value) collectJsonStrings(item, into)
    return
  }
  if (value && typeof value === "object") {
    for (const item of Object.values(value)) collectJsonStrings(item, into)
  }
}

function grafanaQueryHaystacks(text: string): string[] {
  const haystacks = [text, decodeGrafanaQueryText(text), decodeJsonUnicodeEscapes(text)]
  try {
    collectJsonStrings(JSON.parse(text), haystacks)
  } catch {
    // Query text also arrives as a raw PromQL/LogQL URI, not only as JSON.
  }
  return haystacks
}

/** Provisioned demo boards whose LogQL/PromQL namespace regex cannot select falco. */
const DEMO_ALLOWED_NAMESPACE_REGEX = new Set([
  "onboarding|party|kyc|sca",
  "onboarding|party|kyc|sca|accounts",
  "ledger|statements|fx|balances",
  "sanctions|aml|kyc",
])

function decodedQueryHaystack(haystack: string): string {
  // Grafana datasource-proxy GETs percent-encode `{namespace="pension"}`. The
  // encoded form has braces but no `namespace=` matcher, so a LogQL check on
  // the raw URI would false-deny every provisioned Loki/PromQL board query.
  return decodeGrafanaQueryText(haystack.replace(/\\"/g, "\""))
}

function namespaceSelectorDeniedForDemo(haystack: string): boolean {
  const text = decodedQueryHaystack(haystack)
  // Do not compile a caller-supplied regex: CodeQL treats that as ReDoS, and a
  // negative or catch-all matcher can include Falco without spelling the name.
  if (/namespace\s*!(?:=|~)/.test(text)) return true
  if (/(?:pod|container|job|daemonset|app)\s*(?:=~|!~|!=)/.test(text)) return true
  // Prometheus boards select spanmetrics with service=~; only a LogQL stream selector can
  // use the same matcher to read Falco logs without spelling the namespace.
  if (/(?:^|[^a-zA-Z0-9_:])\{[^{}]*\bservice\s*(?:=~|!~|!=)/.test(text)) return true
  if (/namespace\s*=\s*["'`](?:falco|kyverno)["'`]/.test(text)) return true
  const matcher = /namespace\s*=~\s*(?:["']([^"']+)["']|`([^`]+)`)/g
  for (const match of text.matchAll(matcher)) {
    const value = match[1] ?? match[2] ?? ""
    if (!DEMO_ALLOWED_NAMESPACE_REGEX.has(value)) return true
  }
  return false
}

function splitPromMatchers(inner: string): string[] {
  const matchers: string[] = []
  let current = ""
  let quote: string | null = null
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i] ?? ""
    if (quote) {
      current += ch
      if (ch === "\\" && i + 1 < inner.length) {
        current += inner[i + 1] ?? ""
        i += 1
        continue
      }
      if (ch === quote) quote = null
      continue
    }
    if (ch === "\"" || ch === "'" || ch === "`") {
      quote = ch
      current += ch
      continue
    }
    if (ch === ",") {
      matchers.push(current)
      current = ""
      continue
    }
    current += ch
  }
  if (current.trim()) matchers.push(current)
  return matchers
}

function nocAlertsSelector(match: string): boolean {
  // The exclusion text inside another matcher's regex is not a live alertname
  // filter. `alertstate=~'firing|alertname!~"..."'` still returns every firing alert.
  const brace = match.indexOf("{")
  const end = match.lastIndexOf("}")
  if (brace < 0 || end <= brace) return false
  let found = false
  for (const raw of splitPromMatchers(match.slice(brace + 1, end))) {
    const matcher = raw.trim()
    const parsed = matcher.match(/^alertname\s*!~\s*(["'`])([\s\S]*)\1$/)
    if (parsed?.[2] === "Security.*|AuditChain.*|Falco.*|Kyverno.*") {
      found = true
      continue
    }
    if (/alertname\s*!~/.test(matcher) || matcher.includes("Security.*|AuditChain.*|Falco.*|Kyverno.*")) {
      return false
    }
  }
  return found
}

function alertsDeniedForDemo(haystack: string): boolean {
  const text = decodedQueryHaystack(haystack)
  if (!/\bALERTS(?:_FOR_STATE)?\b/.test(text)) return false
  // A union that merely also contains the NOC exclusion still returns the
  // unfiltered firing series. Strip only ALERTS selectors whose live
  // alertname matcher is that exclusion, then deny if any ALERTS token remains.
  const stripped = text.replace(
    /\bALERTS(?:_FOR_STATE)?\s*(?:\{[^}]*\}|\([^)]*\))/g,
    match => nocAlertsSelector(match) ? "" : match,
  )
  return /\bALERTS(?:_FOR_STATE)?\b/.test(stripped)
}

/** Exact LogQL namespaces used by provisioned demo boards. */
const DEMO_ALLOWED_NAMESPACE_EXACT = new Set([
  "pension",
  "pension-fund",
])

function logqlSelectorDeniedForDemo(haystack: string): boolean {
  // A LogQL stream selector is `{labels}` with no metric name in front. Any label
  // other than an allowlisted namespace can select Falco or Kyverno streams.
  const text = stripGrafanaLegendTemplates(decodedQueryHaystack(haystack))
  try {
    const parsed = JSON.parse(text) as unknown
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      const payload = parsed as { queries?: unknown; query?: unknown; expr?: unknown }
      if (payload.queries !== undefined || payload.query !== undefined || payload.expr !== undefined) {
        return false
      }
    }
  } catch {
    // Query text also arrives as a raw PromQL/LogQL URI, not only as JSON.
  }
  const selector = /(?:^|[^a-zA-Z0-9_:])\{([^{}]*)\}/g
  for (const match of text.matchAll(selector)) {
    const inner = (match[1] ?? "").trim()
    if (!inner) return true
    if (!/\bnamespace\s*(?:=|=~)/.test(inner)) return true
    const exact = /namespace\s*=\s*(?:["']([^"']+)["']|`([^`]+)`)/g
    for (const ns of inner.matchAll(exact)) {
      const value = ns[1] ?? ns[2] ?? ""
      if (!DEMO_ALLOWED_NAMESPACE_EXACT.has(value)) return true
    }
  }
  return false
}

function isLokiDatasource(datasource: unknown): boolean {
  if (datasource === "loki") return true
  if (!datasource || typeof datasource !== "object") return false
  const value = datasource as { type?: unknown; uid?: unknown }
  return value.type === "loki" || value.uid === "loki"
}

function stripGrafanaLegendTemplates(text: string): string {
  return text.replace(/\{\{[^{}]+\}\}/g, "")
}

function prometheusLabelOnlySelector(expr: string): boolean {
  // `{job="…"}` has no metric name, so Prometheus returns every matching series,
  // including audit-chain. LogQL uses the same braces and is excluded by caller.
  // Grafana legend templates such as `{{pod}}` are not selectors.
  const text = stripGrafanaLegendTemplates(decodedQueryHaystack(expr))
  // A dummy `|` in a query string or PromQL expression is not a LogQL pipeline.
  return /(?:^|[^a-zA-Z0-9_:])\{[^{}]+\}/.test(text)
}

function grafanaRequestPath(text: string): string | null {
  const decoded = decodedQueryHaystack(text).trimStart()
  // Only a real request URI is a path. JSON bodies and query strings can embed
  // `/tools/grafana/` or `/loki/api/` without being a Loki datasource proxy.
  if (!decoded.startsWith("/")) return null
  return collapseGrafanaDotSegments(decoded.split("?")[0] ?? decoded)
}

function grafanaLokiProxy(text: string): boolean {
  const path = grafanaRequestPath(text)
  if (!path) return false
  const forwarded = grafanaDatasourceForwardedPath(path)
  // Grafana can proxy Loki by uid, numeric id, or plugin resources. Those paths include `/loki/api/`.
  return !!forwarded && /\/loki\/api\//.test(forwarded.startsWith("/") ? forwarded : `/${forwarded}`)
}

function grafanaPrometheusQueryProxy(text: string): boolean {
  const path = grafanaRequestPath(text)
  if (!path || grafanaLokiProxy(text)) return false
  const forwarded = grafanaDatasourceForwardedPath(path)
  if (!forwarded) return false
  const haystack = forwarded.startsWith("/") ? forwarded : `/${forwarded}`
  return /\/api\/v1\/(?:query|query_range|series|query_exemplars)(?:\/|$)/.test(haystack)
}

function grafanaQueryCarriesExpr(originalUri: string | null | undefined, requestBody?: string | null): boolean {
  if (requestBody) return true
  if (!originalUri) return false
  const decoded = decodedQueryHaystack(originalUri)
  return /(?:^|[?&])(?:query|expr)=/.test(decoded)
}

function prometheusExprsDeniedForDemo(text: string): boolean {
  // Loki proxy GETs carry LogQL `{namespace="pension"}` in the query string.
  // That brace form is a stream selector, not a Prometheus label-only read.
  if (grafanaLokiProxy(text)) return false
  try {
    const parsed = JSON.parse(text) as unknown
    const exprs: string[] = []
    const walk = (value: unknown, inheritedDatasource?: unknown): void => {
      if (!value || typeof value !== "object") return
      if (Array.isArray(value)) {
        for (const item of value) walk(item, inheritedDatasource)
        return
      }
      const obj = value as { expr?: unknown; query?: unknown; datasource?: unknown }
      // Grafana can put the datasource on the request, not on each query.
      const datasource = obj.datasource ?? inheritedDatasource
      if (typeof obj.expr === "string" && !isLokiDatasource(datasource)) exprs.push(obj.expr)
      if (typeof obj.query === "string" && !obj.expr && !isLokiDatasource(datasource)) exprs.push(obj.query)
      for (const item of Object.values(obj)) walk(item, datasource)
    }
    walk(parsed)
    return exprs.some(prometheusLabelOnlySelector)
  } catch {
    return prometheusLabelOnlySelector(text)
  }
}

/** True when a Grafana URI or query body names a series ROLE_DEMO must not read. */
export function grafanaQueryDeniedForDemo(...parts: Array<string | null | undefined>): boolean {
  return parts.some(part => {
    if (!part) return false
    const haystacks = grafanaQueryHaystacks(part).map(decodedQueryHaystack)
    if (haystacks.some(stillPercentEncoded)) return true
    if (haystacks.some(alertsDeniedForDemo)) return true
    // The NOC exclusion itself spells Falco; strip it before the Falco substring deny.
    const inspected = haystacks.map(haystack => haystack.replace(DEMO_NOC_ALERT_EXCLUSION, ""))
    if (inspected.some(haystack => DEMO_DENIED_GRAFANA_QUERY.some(pattern => pattern.test(haystack)))) {
      return true
    }
    if (inspected.some(namespaceSelectorDeniedForDemo)) return true
    if (inspected.some(logqlSelectorDeniedForDemo)) return true
    if (parts.some(candidate => !!candidate && grafanaLokiProxy(candidate))) return false
    // Label-only inspection belongs on the request URI or JSON body, not on a
    // LogQL string collected out of that JSON. `{namespace="pension"}` is a
    // valid Loki selector and a Prometheus label-only read depending on context.
    return prometheusExprsDeniedForDemo(part)
  })
}

function pyrraPrometheusQuery(originalUri: string | null | undefined): boolean {
  return !!originalUri && /prometheus\.v1\.PrometheusService/i.test(decodedQueryHaystack(originalUri))
}

export type GateDecision = "allow" | "unauthenticated" | "forbidden"

export async function decideToolAccess(
  tool: string,
  originalUri?: string | null,
  requestBody?: string | null,
): Promise<GateDecision> {
  const required = Object.prototype.hasOwnProperty.call(TOOL_PERMISSIONS, tool) ? TOOL_PERMISSIONS[tool] : undefined

  // Unknown or missing tool: forbidden, not unauthenticated — re-authenticating cannot
  // help, and a login redirect would bounce the operator through a login loop.
  if (!required) return "forbidden"

  // `auth()` is typed as an overloaded helper, so its awaited type is not the
  // Session — read the user off it inside the try rather than annotating it.
  let user: { roles?: string[]; error?: string } | undefined
  try {
    user = (await auth())?.user
  } catch {
    // Fail closed. A thrown session decode is not an allow.
    return "unauthenticated"
  }

  // No session, or a session whose Keycloak refresh has failed (the middleware
  // forces a re-login on the same condition).
  if (!user || user.error === "RefreshAccessTokenError") return "unauthenticated"

  const roles: string[] = user.roles ?? []

  // Deny BEFORE the permission check: the denied roles are carried alongside the
  // ones that would pass it, so checking permission first would admit them.
  const denied = TOOL_DENIED_ROLES[tool] ?? []
  if (roles.some(r => denied.includes(r))) return "forbidden"

  if (!hasPermission(roles, required)) return "forbidden"

  // Path deny after the tool allow: Grafana stays reachable, the security boards do not.
  // A missing URI (nginx rollback without X-Original-URI) cannot name a board, so the
  // tool-level decision stands. Live traffic is Envoy, which appends the original path.
  if (tool === "grafana" && roles.includes("ROLE_DEMO") && (
    grafanaUriDeniedForDemo(originalUri) || grafanaQueryDeniedForDemo(originalUri, requestBody)
  )) {
    return "forbidden"
  }

  // Envoy GET has no body. A Grafana query POST with no forwarded body cannot
  // be inspected, so ROLE_DEMO fails closed on /api/ds/query and on a
  // Prometheus datasource-proxy query whose expression is not in the URI.
  if (
    tool === "grafana" && roles.includes("ROLE_DEMO") && !!originalUri && !requestBody && (
      decodedQueryHaystack(originalUri).includes("/api/ds/query") ||
      (grafanaPrometheusQueryProxy(originalUri) && !grafanaQueryCarriesExpr(originalUri, requestBody))
    )
  ) {
    return "forbidden"
  }

  // Pyrra Query/QueryRange is a Prometheus proxy. A missing body cannot be
  // inspected, so ROLE_DEMO fails closed on that RPC.
  if (tool === "pyrra" && roles.includes("ROLE_DEMO") && pyrraPrometheusQuery(originalUri)) {
    if (!requestBody || grafanaQueryDeniedForDemo(originalUri, requestBody)) return "forbidden"
  }

  return "allow"
}

/**
 * The post-login destination for a denied tool request — the browser's original
 * `/tools/<tool>/…` URI, or nothing. Same-origin only and confined to the tool's own
 * prefix: the URI arrives from the client, so it must not become an open redirect or
 * a way to bounce the operator anywhere else on the console after login.
 */
export function toolCallbackPath(tool: string, originalUri: string): string | null {
  const path = sameOriginPath(originalUri)
  if (!path) return null
  const prefix = `/tools/${tool}`
  return path === prefix || path.startsWith(`${prefix}/`) || path.startsWith(`${prefix}?`) ? path : null
}
