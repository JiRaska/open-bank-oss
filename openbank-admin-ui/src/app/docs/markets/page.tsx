// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Server component (ADR-0056). "Markets and distribution" guide (#16327). Glossary enums and the
// delivered-vs-planned block come from build-baked markets.json, never from hand-typed copy.
import { MarketsGuide } from '@/components/docs/MarketsGuide'
import { loadMarketsFacts } from '@/lib/docs/marketsEvidence'

export const dynamic = 'force-dynamic'

export default async function MarketsPage() {
  return <MarketsGuide facts={await loadMarketsFacts()} />
}
