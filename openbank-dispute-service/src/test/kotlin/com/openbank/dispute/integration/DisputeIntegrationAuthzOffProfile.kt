// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.dispute.integration

import io.quarkus.test.junit.QuarkusTestProfile

/** Runs HTTP integration tests without an OPA sidecar while keeping endpoint role checks active. */
class DisputeIntegrationAuthzOffProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf("authz.enforce" to "false")
}
