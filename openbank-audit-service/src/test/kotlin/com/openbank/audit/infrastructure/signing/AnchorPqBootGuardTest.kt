// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.signing

import com.openbank.audit.application.port.out.AnchorPq
import com.openbank.audit.application.port.out.MlDsaAnchorTrust
import io.quarkus.runtime.LaunchMode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalStateException
import org.junit.jupiter.api.Test

/** ADR-0403 D5 data-derived boot checks (`AnchorPqBootGuard.evaluate`). */
class AnchorPqBootGuardTest {

    private val local = LocalMlDsaAnchorSigner()

    @Test
    fun `no dual anchors stored - nothing to say`() {
        assertThat(AnchorPqBootGuard.evaluate(0, AnchorPq.CLASSICAL, LaunchMode.NORMAL)).isNull()
    }

    @Test
    fun `dual anchors stored with no trusted ML-DSA key refuses a production boot`() {
        assertThatIllegalStateException()
            .isThrownBy { AnchorPqBootGuard.evaluate(3, AnchorPq.CLASSICAL, LaunchMode.NORMAL) }
            .withMessageContaining("no ML-DSA key is trusted")
        // dev/test: the software key is per-boot, so this only warns.
        assertThat(AnchorPqBootGuard.evaluate(3, AnchorPq.CLASSICAL, LaunchMode.TEST)).contains("no ML-DSA key")
    }

    @Test
    fun `dual anchors stored while signing classical-only warns`() {
        val classicalWithTrust = AnchorPq(null, local, emptySet())
        assertThat(AnchorPqBootGuard.evaluate(3, classicalWithTrust, LaunchMode.NORMAL)).contains("format=classical")
    }

    @Test
    fun `dual anchors stored and dual signing active is clean`() {
        assertThat(AnchorPqBootGuard.evaluate(3, AnchorPq(local, local, setOf("k")), LaunchMode.NORMAL)).isNull()
        assertThat(MlDsaAnchorTrust.NONE.trustsAnyKey).isFalse()
    }
}
