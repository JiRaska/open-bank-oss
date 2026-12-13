// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.usecase.AccountService
import com.openbank.account.application.usecase.IrOpeningDecider
import com.openbank.account.application.usecase.ProductIrOpeningDecision
import com.openbank.account.infrastructure.shadow.IrVerificationMode
import com.openbank.account.infrastructure.shadow.ProductIrDecisionMode
import com.openbank.account.infrastructure.shadow.ProductIrModeGuard
import com.openbank.account.infrastructure.shadow.ProductShadowWiring
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.arc.Arc
import io.quarkus.arc.ClientProxy
import io.quarkus.runtime.Startup
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test

/**
 * The `decision-mode: ir` boot guard on the real application (ADR-0352 §4, §9).
 *
 * Deliberately NOT a second QuarkusTestProfile booting `ir` + `disabled` (#18722: every isolated profile
 * restarts Quarkus and grows the suite's heap). It shares the default test boot and proves the two halves
 * that together make "refuses to start": the guard is an eager `@Startup` bean the container really
 * created at boot, and that bean's constructor, fed `ir` with verification disabled, throws. Negative case
 * first. It also pins that the default configuration does not flip any decision path.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
class ProductIrModeGuardBootIT {

    @Inject
    lateinit var decision: ProductIrOpeningDecision

    @Inject
    lateinit var meters: MeterRegistry

    @Inject
    lateinit var wiring: ProductShadowWiring

    @Inject
    lateinit var accounts: AccountService

    @Test
    fun `AccountService gets the decision path injected`() {
        val bean = ClientProxy.unwrap(accounts)
        assertThat(bean.irOpening).isSameAs(ProductIrOpeningDecision.LegacyDecides)
    }

    @Test
    fun `ir with verification disabled refuses to start`() {
        assertThatThrownBy {
            ProductIrModeGuard(IrVerificationMode.DISABLED, ProductIrDecisionMode.IR, wiring)
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("${ProductIrDecisionMode.PROPERTY}=ir needs ${IrVerificationMode.PROPERTY}")
    }

    @Test
    fun `the guard runs at boot, not on first use`() {
        assertThat(ProductIrModeGuard::class.java.isAnnotationPresent(Startup::class.java)).isTrue()
        val bean = Arc.container().instance(ProductIrModeGuard::class.java)
        assertThat(bean.isAvailable).isTrue()
    }

    @Test
    fun `the default configuration keeps the legacy path deciding`() {
        val mode = ConfigProvider.getConfig().getValue(ProductIrDecisionMode.PROPERTY, String::class.java)
        assertThat(mode).isEqualTo(ProductIrDecisionMode.SHADOW)
        assertThat(decision).isNotInstanceOf(IrOpeningDecider::class.java)
    }

    @Test
    fun `decision series are registered at zero at boot`() {
        assertThat(meters.find(IrOpeningDecider.DECISIONS).tags("outcome", "REFUSED").counter()?.count()).isZero()
    }
}
