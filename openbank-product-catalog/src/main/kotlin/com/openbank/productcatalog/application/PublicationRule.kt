// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.SchemaViolation

/**
 * What the services that execute a product need from a revision, asked before it is signed and
 * published. A port, because the answer depends on the industry and the kernel does not (ADR-0257).
 */
fun interface PublicationRule {
    fun violations(
        specification: ProductSpecification,
        offering: ProductOffering,
        draft: ProductRevision,
    ): List<SchemaViolation>
}
