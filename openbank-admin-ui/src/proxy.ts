// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextResponse } from "next/server"
import { auth } from "@/auth"
import { pathAllowedByRoles, permissionForPath } from "@/lib/auth/roles"
import { serverEffectiveRoles } from "@/lib/legal/elevation-server"
import { isPublicSurface } from "@/lib/auth/publicSurface"
import { scriptSourceDirective } from "@/lib/security/contentSecurityPolicy"

// ADR-0080 P1 (F-AUTH-06): per-request CSP with a nonce + 'strict-dynamic' instead of
// 'unsafe-inline' on script-src. A static next.config header can't carry a fresh nonce, so the
// CSP is built here. The app has no inline <script>/dangerouslySetInnerHTML; only Next's own
// bootstrap scripts run, and they pick up the nonce automatically from this header.
const KC_URL = process.env.NEXT_PUBLIC_KEYCLOAK_URL || "https://kc.open-bank.tech"
// GlitchTip crash/error ingest origin (ADR-0075). The browser SDK POSTs events here,
// so it must be allowed in connect-src or the CSP blocks every error report. Derived
// from the DSN host; only the in-cluster GlitchTip, never sentry.io.
const GLITCHTIP_ORIGIN = (() => {
  try { return new URL(process.env.NEXT_PUBLIC_GLITCHTIP_DSN || "https://glitchtip.open-bank.tech").origin }
  catch { return "https://glitchtip.open-bank.tech" }
})()

function buildCsp(nonce: string): string {
  return [
    "default-src 'self'",
    scriptSourceDirective(nonce, process.env.NODE_ENV === 'development'),
    "style-src 'self' 'unsafe-inline'",
    "font-src 'self'",
    "img-src 'self' data: blob:",
    `connect-src 'self' ${KC_URL} ${GLITCHTIP_ORIGIN}`,
    // Grafana OAuth navigates its frame to our identity provider before returning.
    `frame-src 'self' ${new URL(KC_URL).origin}`,
    "frame-ancestors 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
  ].join("; ")
}

export default auth((req) => {
  const session = req.auth
  const pathname = req.nextUrl.pathname
  const nonce = btoa(crypto.randomUUID())
  const csp = buildCsp(nonce)
  const withCsp = (res: NextResponse): NextResponse => {
    res.headers.set("Content-Security-Policy", csp)
    return res
  }
  // Pass the nonce to the request so Next.js stamps it on its bootstrap scripts.
  const nextWithNonce = (): NextResponse => {
    const requestHeaders = new Headers(req.headers)
    requestHeaders.set("x-nonce", nonce)
    requestHeaders.set("Content-Security-Policy", csp)
    return withCsp(NextResponse.next({ request: { headers: requestHeaders } }))
  }

  // Envoy Gateway calls this path as HTTP ext_authz and appends the original tool URL.
  // Do not canonicalize its trailing slash: a 308 is a denial to Envoy, which relays the
  // Location to the browser and turns `/tools/<tool>/` into a blank direct visit to this API.
  // The gate route performs its own session and role checks; this is only a proxy bypass.
  if (pathname === "/api/gate" || pathname.startsWith("/api/gate/")) {
    return NextResponse.next()
  }

  // `skipTrailingSlashRedirect` is needed for the Envoy gate, so retain Next's former
  // canonical URL behavior for the console and formerly excluded routes explicitly.
  // Next used to normalize these requests before routing, even when matcher excluded them.
  if (pathname !== "/" && pathname.endsWith("/")) {
    const canonicalUrl = new URL(req.url)
    canonicalUrl.pathname = pathname.replace(/\/+$/, "")
    return withCsp(NextResponse.redirect(canonicalUrl, 308))
  }

  // These surfaces remain unauthenticated after trailing-slash handling; their original
  // no-slash requests pass through to their own handler or static asset.
  if (pathname === "/api/auth" || pathname.startsWith("/api/auth/")
    || pathname === "/api/security/kpis/metrics"
    || pathname.startsWith("/brand/") || pathname === "/favicon.ico" || pathname === "/robots.txt") {
    return NextResponse.next()
  }

  // The /auth/* pages (login, error, forbidden), the GDPR privacy notice, and
  // RFC 9116 security.txt are public — apply the nonce CSP but DON'T run the
  // auth gate (it would loop /auth/login → /auth/login, or make the incident
  // contact unreachable without an account). Matched by middleware only so the
  // CSP still reaches them (ADR-0080 P1: CSP must cover pre-auth pages too).
  //
  // Uses the SAME predicate as the provider boundary (#7073) so the two cannot drift.
  // This was startsWith("/auth"), a loose prefix that would serve any future
  // /auth*-named route (e.g. /authorization) with no auth gate, while publicSurface
  // called it protected. No such route exists today — the hole was latent, not live.
  if (isPublicSurface(pathname) || pathname.startsWith("/.well-known/")) {
    return nextWithNonce()
  }

  // API callers must receive an auth failure, not follow a login redirect as a mutation.
  const unauthenticated = () => withCsp(NextResponse.json({ error: "unauthorized" }, { status: 401 }))

  // Not authenticated → send pages to login.
  if (!session?.user) {
    if (pathname.startsWith("/api/")) return unauthenticated()
    const loginUrl = new URL("/auth/login", req.url)
    loginUrl.searchParams.set("callbackUrl", pathname)
    return withCsp(NextResponse.redirect(loginUrl))
  }

  // Token error (e.g. refresh failed) → force re-login.
  if (session.user.error === "RefreshAccessTokenError") {
    if (pathname.startsWith("/api/")) return unauthenticated()
    const loginUrl = new URL("/auth/login", req.url)
    loginUrl.searchParams.set("error", "SessionExpired")
    return withCsp(NextResponse.redirect(loginUrl))
  }

  const roles: string[] = session.user.roles ?? []

  // ADR-0229 D3: one permission projection covers every authenticated console route instead
  // of seven hand-maintained role lists. The route map shares the UI permission matrix, so nav,
  // deep links and the initial response cannot disagree about a destination's visibility.
  const permission = permissionForPath(pathname)
  const deny = () => {
    // Fetch callers get a JSON 403 rather than an HTML redirect they would try to parse.
    if (pathname.startsWith("/api/")) {
      return withCsp(NextResponse.json({ error: "forbidden" }, { status: 403 }))
    }
    const forbidden = new URL("/auth/forbidden", req.url)
    forbidden.searchParams.set("path", pathname)
    return withCsp(NextResponse.redirect(forbidden))
  }
  if (permission && !pathAllowedByRoles(pathname, roles)) {
    // Admin legal elevation: only for a legal-area path an ADMIN's session alone cannot open,
    // re-read the admin's live elevation from legal-process-service (fail closed on any error).
    // Every other path stays synchronous.
    const legalArea = pathname === "/legal-process" || pathname.startsWith("/legal-process/") || pathname.startsWith("/api/legal-")
    if (legalArea && roles.includes("ROLE_ADMIN")) {
      return serverEffectiveRoles(roles, session.user.accessToken)
        .then(widened => (pathAllowedByRoles(pathname, widened) ? nextWithNonce() : deny()))
    }
    return deny()
  }

  return nextWithNonce()
})

// Protect all app routes except auth pages and Next.js internals.
// NOTE: api/agent/mcp is intentionally NOT excluded — it is an authenticated
// operator endpoint (a JSON-RPC relay to agent-service), gated by the session
// middleware exactly like its sibling api/agent/chat. External MCP clients must
// reach agent-service directly under its own OPA policy (ADR-0031/0034), not via
// this browser-origin BFF.
export const config = {
  matcher: [
    // SECURITY (ADR-0080 P0 + post-pentest review): internal/business endpoints must NOT be
    // public. The original exclusion left api/security (full security-scan report), api/test-results
    // (service test inventory), api/catalog/health (service map), api/product-catalog and api/fx /
    // api/sanctions reachable WITHOUT a token — the same unauthenticated-info-disclosure class as
    // F-AUTH-01/02. They are consumed only by gated pages (security, system/tests, product-catalog,
    // fees, devops), so the session cookie still reaches them; nothing pre-auth needs them. The
    // matcher includes these paths; the callback below explicitly passes through Auth.js handlers,
    // the Prometheus scrape, and public static assets while gating the remaining application paths.
    // (k8s probes the pod via tcpSocket, not an /api path, so gating /api can't break liveness.)
    // NOTE: /auth/* is intentionally NOT excluded (ADR-0080 P1): the middleware must run there to
    // emit the nonce CSP on the pre-auth login page. The callback short-circuits /auth so the auth
    // gate doesn't loop. Auth.js handlers are passed through because they own their JSON/session
    // contract. /api/gate is also passed through without the console auth check (ADR-0234): nginx's
    // route and Envoy ext_authz route both perform their own session + role check. This path must
    // reach its route handler with the original slash intact so an upstream 308 is not misread as
    // an auth denial. /api/security/kpis/metrics is passed through so the in-cluster Prometheus
    // ServiceMonitor (servicemonitor-admin-ui.yaml) can scrape it: Prometheus cannot hold a console
    // session, and a 302-to-login would read as a permanently-down target. The series it
    // exposes are aggregate posture gauges (counts and percentages from the weekly CI
    // snapshot), not secrets — the same exposure class as every Quarkus /q/metrics pod
    // scraped cluster-wide. The human-facing JSON sibling /api/security/kpis stays gated.
    "/((?!_next/static|_next/image).*)",
  ],
}
