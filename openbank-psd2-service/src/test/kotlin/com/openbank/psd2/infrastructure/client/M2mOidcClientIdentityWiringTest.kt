// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.libs.testing.oidc.M2mOidcClientIdentityWiringConformance

/**
 * AIS reads accounts and transactions as psd2's OWN principal, `service-account-openbank-psd2`
 * (ROLE_API only, #10486). A client on the shared identity, or a missing named oidc-client, would
 * fail only at the first call, so the wiring is pinned here.
 */
class M2mOidcClientIdentityWiringTest : M2mOidcClientIdentityWiringConformance() {

    override val clientId = "openbank-psd2"

    override val namedClients: List<Class<*>> = listOf(
        AccountServiceRestClient::class.java,
        TransactionServiceRestClient::class.java,
    )
}
