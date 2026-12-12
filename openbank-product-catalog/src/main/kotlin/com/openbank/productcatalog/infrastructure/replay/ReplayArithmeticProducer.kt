// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.replay

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductArithmetic
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces

/**
 * The one place the catalog names a concrete product arithmetic: the production implementation from
 * `openbank-libs-finance`, the same one the interest and billing interpreters evaluate with, so a
 * backtest (ADR-0352 §11.4) replays exactly what production would post. The kernel sees only the
 * industry-neutral [ProductArithmetic] port (rules.yaml `catalog_kernel_neutrality.non_kernel_files`).
 */
@ApplicationScoped
class ReplayArithmeticProducer {
    @Produces
    @ApplicationScoped
    fun productArithmetic(): ProductArithmetic = FinanceProductArithmetic
}
