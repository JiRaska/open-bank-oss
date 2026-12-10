// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Client-safe half of lib/security/keys/algorithms.ts. That module reads the baked inventory with
// node:fs, so a 'use client' component must import runtime VALUES from here, never from it — the
// client bundle cannot resolve node:fs (UnhandledSchemeError in `next build`).

export type Family = 'EC' | 'RSA' | 'EdDSA' | 'ML-DSA' | 'HMAC' | 'unpinned' | 'other'

/** Families that stand without a declared exception; anything else needs one (the CI gate's rule). */
export const COMPLIANT_FAMILIES: ReadonlySet<Family> = new Set<Family>(['EC', 'HMAC'])
