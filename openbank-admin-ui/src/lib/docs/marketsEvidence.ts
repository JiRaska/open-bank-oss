// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Reads the build-baked markets.json (scripts/generate-markets.mjs). An absent or malformed file
// yields null, which the guide renders as "not available in this build", never as an empty list.
import 'server-only'
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { isMarketsFacts, type MarketsFacts } from './marketsFacts'

export async function loadMarketsFacts(): Promise<MarketsFacts | null> {
  try {
    const file = process.env.OPENBANK_MARKETS_JSON ?? path.resolve(process.cwd(), 'markets.json')
    const parsed: unknown = JSON.parse(await readFile(file, 'utf8'))
    return isMarketsFacts(parsed) ? parsed : null
  } catch {
    return null
  }
}
