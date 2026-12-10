// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class RestrictionKafkaConfigTest {
    @Test
    fun `only the new restriction channel resets to earliest through the properties override`() {
        val overrides = File("../openbank-infra/gitops/components/accounts/account-service-msg-override.yaml")
            .readLines()
            .map(String::trim)
            .filter { it.startsWith("mp.messaging.incoming.") }

        assertThat(overrides).contains(
            "mp.messaging.incoming.restriction-snapshots-in.auto.offset.reset=earliest",
        )
        assertThat(overrides.filter { it.contains(".auto.offset.reset=") })
            .containsExactly("mp.messaging.incoming.restriction-snapshots-in.auto.offset.reset=earliest")
    }
}
