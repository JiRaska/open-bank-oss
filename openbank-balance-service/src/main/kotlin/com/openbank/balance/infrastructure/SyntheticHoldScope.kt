// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/** Two explicitly pinned sources at most, one for each direction of the same pilot fixture. */
@Startup
@ApplicationScoped
class SyntheticHoldScope(
    @ConfigProperty(name = "openbank.balance.synthetic-holds.enabled", defaultValue = "false")
    val enabled: Boolean,
    @ConfigProperty(name = "openbank.balance.synthetic-holds.source-account-id")
    sourceAccount: Optional<UUID>,
    @ConfigProperty(name = "openbank.balance.synthetic-holds.return-account-id")
    returnAccount: Optional<UUID>,
) {
    val accountIds: Set<UUID> = setOfNotNull(sourceAccount.orElse(null), returnAccount.orElse(null)).also { accounts ->
        require(returnAccount.isEmpty || (sourceAccount.isPresent && sourceAccount != returnAccount)) {
            "The synthetic return account requires a distinct outbound source account"
        }
        require(UUID(0, 0) !in accounts) { "Synthetic hold fixture accounts must use non-nil UUIDs" }
    }
}
