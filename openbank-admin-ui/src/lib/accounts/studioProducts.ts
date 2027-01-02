// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import type { Offering, Specification } from '@/lib/generated/product-catalog-v2'
import { catalogV2Operation } from '@/lib/product-catalog-v2'
import { svcUrl } from '@/lib/services/bff'
import { parseAccountOpeningProducts, type AccountOpeningProduct } from '@/lib/accounts/openingContract'

const DEPOSIT_SCHEMA = 'org.openbank.banking.deposit'
const DOMESTIC_MARKET = 'CZ'

export interface StudioAccountProducts {
  products: AccountOpeningProduct[]
  /** At least one Product Studio product could not be read, so the list may lack some. */
  incomplete: boolean
}

/**
 * Deposits that account-service may open on the domestic route. It knows such a product by its
 * specification id and refuses an offering whose declared markets leave out the Czech Republic.
 */
export function studioDepositCandidates(specifications: Specification[], offerings: Offering[]): string[] {
  return specifications
    .filter(spec => spec.schemaRef.id === DEPOSIT_SCHEMA)
    .filter(spec => offerings.some(offering => {
      const countries = offering.market.countries ?? []
      return offering.specificationId === spec.id && offering.code === spec.code
        && (countries.length === 0 || countries.includes(DOMESTIC_MARKET))
    }))
    .map(spec => spec.id)
}

/**
 * Products published in Product Studio are missing from the v1 product list on purpose. Those that
 * account-service can open resolve through the v1 read by id, which it uses itself. A 404 there
 * means "not published, or not openable as an account", so it is not a failure. That includes a
 * deposit whose specification was created by hand: the catalogue resolves only file-defined ones.
 */
export async function loadStudioAccountProducts(signal: AbortSignal): Promise<StudioAccountProducts> {
  const [specifications, offerings] = await Promise.all([
    catalogV2Operation('listSpecificationsV2', { signal }),
    catalogV2Operation('listOfferingsV2', { signal }),
  ])
  const reads = await Promise.allSettled(studioDepositCandidates(specifications, offerings).map(async id => {
    const response = await fetch(svcUrl('product-catalog', `/api/v1/products/${id}`), { cache: 'no-store', signal })
    if (response.status === 404) return []
    if (!response.ok) throw new Error('product unavailable')
    const { products } = parseAccountOpeningProducts([await response.json()])
    if (products.some(product => product.id !== id)) throw new Error('catalogue returned another product')
    return products
  }))
  return {
    products: reads.flatMap(read => read.status === 'fulfilled' ? read.value : []),
    incomplete: reads.some(read => read.status === 'rejected'),
  }
}
