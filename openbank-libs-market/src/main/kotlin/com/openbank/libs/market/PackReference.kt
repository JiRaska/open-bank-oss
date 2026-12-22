// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

/**
 * Immutable typed reference to one exact governed pack artefact. [envelopeHash] is the referenced
 * artefact's ADR-0394 D7 `envelopeHash` (governed-envelope-v1), never a free-form digest of its bytes;
 * activation resolves it against the signed artefact it names.
 */
data class PackReference(val packId: String, val version: String, val envelopeHash: String) {
    init {
        require(packId.isNotBlank() && version.isNotBlank()) { "packId and version are required" }
        require(envelopeHash.matches(Regex("[a-f0-9]{64}"))) { "pack envelopeHash must be lowercase SHA-256 hex" }
    }
}
