// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextRequest, NextResponse } from "next/server"
import { decideToolAccess } from "@/lib/auth/toolGate"

export const dynamic = "force-dynamic"

/**
 * ADR-0234 — identity-aware edge gate for internal tool UIs.
 *
 * nginx calls this as an `auth_request` sub-request (annotation
 * `nginx.ingress.kubernetes.io/auth-url`) BEFORE it proxies a `/tools/<tool>/…`
 * request to the tool. The browser's cookies ride along on the sub-request, so
 * this route sees the same `__Secure-authjs.session-token` the console uses —
 * which is why the tools must live under `admin.open-bank.tech` and not on a
 * hostname of their own (the cookie is host-only; see the ADR).
 *
 * This file is the nginx contract; `./[tool]/[[...uri]]/route.ts` is the Envoy Gateway
 * one (ADR-0324 Phase 2). Both answer the same decision (`@/lib/auth/toolGate`).
 *
 * Contract with nginx — deliberately narrow:
 *   204  → allow, proxy the request
 *   401  → deny; `auth-signin` turns this into a redirect to the console login
 *   403  → authenticated but not entitled to THIS tool
 * Anything else nginx maps to a 500, so this route must never redirect and must
 * never throw. It returns no body on success and proxies nothing: its whole job
 * is to answer "may this session reach this tool".
 *
 * `src/proxy.ts` matches this route but selectively passes it through before
 * console authentication and trailing-slash canonicalization. It has to reach
 * this handler: the proxy's 302-to-login is not a valid nginx auth_request
 * response (nginx turns it into a 500), while this route returns the required
 * 401/403/204 contract after checking the session and role itself.
 */

const STATUS = { allow: 204, unauthenticated: 401, forbidden: 403 } as const

export async function GET(req: NextRequest): Promise<NextResponse> {
  // The allow-list, the deny-list and the session check live in `@/lib/auth/toolGate`,
  // shared with the Envoy contract (`./[tool]/[[...uri]]/route.ts`) so the two edges
  // cannot drift apart while both serve traffic during ADR-0324.
  const originalUri = req.headers.get("x-original-uri") ?? req.headers.get("x-original-url")
  const decision = await decideToolAccess(req.nextUrl.searchParams.get("tool") ?? "", originalUri)
  return new NextResponse(null, { status: STATUS[decision], headers: { "Cache-Control": "no-store" } })
}
