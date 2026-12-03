// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// Reads the build-baked markets-grounding.json (scripts/generate-markets-grounding.mjs). Absent or
// malformed -> null, and the ask route answers 503 rather than asking a model with no corpus.
import 'server-only'
import { readFile } from 'node:fs/promises'
import path from 'node:path'
import { isMarketsGrounding, type MarketsGrounding } from './marketsAsk'

export async function loadMarketsGrounding(): Promise<MarketsGrounding | null> {
  try {
    const file = process.env.OPENBANK_MARKETS_GROUNDING_JSON ?? path.resolve(process.cwd(), 'markets-grounding.json')
    const parsed: unknown = JSON.parse(await readFile(file, 'utf8'))
    return isMarketsGrounding(parsed) ? parsed : null
  } catch {
    return null
  }
}
