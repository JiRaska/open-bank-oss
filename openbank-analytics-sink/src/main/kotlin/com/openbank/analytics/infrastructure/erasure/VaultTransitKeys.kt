// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.erasure

import com.openbank.libs.analytics.AggregateKey

/**
 * The ONE derivation of a per-subject Vault Transit key name. Shared by [VaultCryptoErasure] (which
 * destroys keys) and the MCP channel's party-ref deriver (which creates and uses them), so the key
 * erasure destroys is by construction the key ingest created — two copies of this function drifting
 * apart would make every erasure a silent no-op against a key that still exists.
 */
internal object VaultTransitKeys {
    /**
     * Deterministic, collision-safe Vault key name for an aggregate. Lower-cased and restricted to the
     * Vault-safe charset `[a-z0-9._-]`; the two id parts are joined so distinct aggregates never map to
     * the same key.
     */
    fun keyName(prefix: String, key: AggregateKey): String {
        fun sanitize(s: String) = s.lowercase().map {
            if (it.isLetterOrDigit() ||
                it in ".-_"
            ) {
                it
            } else {
                '-'
            }
        }.joinToString("")
        return "${sanitize(prefix)}-${sanitize(key.aggregateType)}-${sanitize(key.aggregateId)}"
    }
}
