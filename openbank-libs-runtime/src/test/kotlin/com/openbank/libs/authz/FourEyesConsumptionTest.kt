// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.enterprise.context.ContextNotActiveException
import jakarta.enterprise.inject.Instance
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Test

/**
 * Binding a consumed four-eyes approval to the request that consumed it (#16455): `EXECUTED`
 * is also what an approval consumed by an EARLIER call looks like, so the status alone cannot
 * defend against a replayed approval id — only the request-scoped record can. [Instance.record]
 * is where the interceptor writes that record, and every branch here is a security-relevant
 * shape: a null or unresolvable instance must be a quiet no-op (four-eyes simply did not run),
 * while a resolvable one outside a request context must fail CLOSED without taking the call
 * down (a silent swallow would look exactly like "four-eyes did not run" in an incident post-mortem).
 */
class FourEyesConsumptionTest {

    @Test
    fun `a null instance records nothing and does not throw`() {
        val nullInstance: Instance<FourEyesConsumption>? = null

        assertThatCode { nullInstance.record("approval-1") }.doesNotThrowAnyException()
    }

    @Test
    fun `an unresolvable instance records nothing without resolving it`() {
        val instance = mockk<Instance<FourEyesConsumption>>()
        every { instance.isResolvable } returns false

        instance.record("approval-1")

        verify(exactly = 0) { instance.get() }
    }

    @Test
    fun `a resolvable instance binds the approval id to the current consumption`() {
        val consumption = FourEyesConsumption()
        val instance = mockk<Instance<FourEyesConsumption>>()
        every { instance.isResolvable } returns true
        every { instance.get() } returns consumption

        instance.record("approval-7")

        assertThat(consumption.consumedApprovalId).isEqualTo("approval-7")
    }

    @Test
    fun `a consumption outside a request context stays unrecorded and is not fatal`() {
        val instance = mockk<Instance<FourEyesConsumption>>()
        every { instance.isResolvable } returns true
        every { instance.get() } throws ContextNotActiveException()

        // Fail closed (the resource binding to the consumption refuses), but the scheduler or
        // batch thread that got here keeps running — an exception escaping this helper would
        // turn a bookkeeping miss into a failed job.
        assertThatCode { instance.record("approval-9") }.doesNotThrowAnyException()
    }
}
