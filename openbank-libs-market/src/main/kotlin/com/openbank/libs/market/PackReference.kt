// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

/** Immutable typed reference to one exact pack artifact. */
data class PackReference(val packId: String, val version: String, val digest: String) {
    init {
        require(packId.isNotBlank() && version.isNotBlank()) { "packId and version are required" }
        require(digest.matches(Regex("[a-f0-9]{64}"))) { "pack digest must be lowercase SHA-256" }
    }
}
