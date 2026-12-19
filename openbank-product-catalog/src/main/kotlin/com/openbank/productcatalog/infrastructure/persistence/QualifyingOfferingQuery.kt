// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny

/**
 * Offerings sold in [country] with a PUBLISHED or SUPERSEDED revision that declares [capability].
 * Selected in the database, so an unrelated offering the domain cannot map never fails the read.
 */
internal fun Mutiny.Session.offeringsDeclaring(capability: String, country: String): Uni<List<CatalogOfferingEntity>> =
    createNativeQuery(OFFERINGS_DECLARING, CatalogOfferingEntity::class.java)
        .setParameter("country", country)
        .setParameter("capability", capability)
        .resultList

private val OFFERINGS_DECLARING = """
    SELECT o.* FROM catalog_offerings o
    WHERE o.market -> 'countries' @> to_jsonb(CAST(:country AS text))
      AND EXISTS (
        SELECT 1 FROM catalog_revisions r
        WHERE r.offering_id = o.id
          AND r.state IN ('PUBLISHED', 'SUPERSEDED')
          AND r.content -> 'attributes' ->> 'capability' = :capability
      )
    ORDER BY o.code, o.id
""".trimIndent()
