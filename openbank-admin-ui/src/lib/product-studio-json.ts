// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { parse, stringify } from 'lossless-json'
import type { ProductRevision } from '@/lib/product-catalog-v2'

type DraftDocument = Record<string, unknown>

/** Studio metadata uses ordinary numbers. IR values retain the exact JSON numeric tokens. */
export function parseStudioRevisions(text: string): ProductRevision[] {
  const revisions = JSON.parse(text) as ProductRevision[]
  const exact = parse(text) as ProductRevision[]
  return revisions.map((revision, index) => {
    const behaviour = exact[index].content.behaviour
    return behaviour === undefined ? revision : { ...revision, content: { ...revision.content, behaviour } }
  })
}

export function parseStudioDraft(text: string): DraftDocument | null {
  const document: unknown = JSON.parse(text)
  if (!document || typeof document !== 'object' || Array.isArray(document)) return null
  return 'behaviour' in document ? { ...document, behaviour: (parse(text) as DraftDocument).behaviour } : document as DraftDocument
}

export function serializeStudioJson(value: object, space?: number): string {
  const text = stringify(value, undefined, space)
  if (text === undefined) throw new TypeError('Expected a Studio JSON object')
  return text
}
