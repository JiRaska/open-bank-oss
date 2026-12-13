// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application.port.out

import com.openbank.productcatalog.domain.catalog.JurisdictionPack
import com.openbank.productcatalog.domain.catalog.LegalBinding
import com.openbank.productcatalog.domain.catalog.SchemaRef

/** ADR-0405: pack-declared legal bindings and the jurisdiction packs they point at. Read-only. */
interface LegalTermsPort {
    /** The binding a pack declared for [schemaRef], or null when the schema is not legally bound. */
    fun binding(schemaRef: SchemaRef): LegalBinding?

    /** The jurisdiction pack for ISO country [country], or null when none ships with this image. */
    fun pack(country: String): JurisdictionPack?
}
