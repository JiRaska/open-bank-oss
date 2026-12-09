// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.integration

import com.openbank.fraud.it.PostgresRedisTestResource
import com.openbank.libs.testing.mtls.ListenerAuthParityConformance
import com.openbank.libs.testing.mtls.ProductionListenerProfile
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile

/** The private-CA listener authenticates transport, never the API without an OIDC bearer. */
@QuarkusTest
@TestProfile(FraudListenerAuthParityIT.Profile::class)
@QuarkusTestResource(PostgresRedisTestResource::class)
class FraudListenerAuthParityIT : ListenerAuthParityConformance() {
    override val path = "/api/v1/fraud/mcp-proposals/shadow-summary?windowHours=1"

    class Profile : ProductionListenerProfile()
}
