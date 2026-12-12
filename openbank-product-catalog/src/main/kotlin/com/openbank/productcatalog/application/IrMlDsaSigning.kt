// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.productrevision.MlDsaIrSignerPort

/**
 * The publish path's optional ML-DSA-87 half (ADR-0403 D5). [signer] is null under
 * `openbank.catalog.ir-signing.format=classical` (the default): `publish-ir` then signs the classical
 * half only, exactly as before. Under `dual` it is set, and every IR revision carries both halves.
 */
class IrMlDsaSigning(val signer: MlDsaIrSignerPort?) {
    companion object {
        val CLASSICAL = IrMlDsaSigning(null)
    }
}
