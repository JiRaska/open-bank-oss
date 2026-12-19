// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { readSandboxPostureArtifact } from '@/lib/discovery'
import { PostureMatrix } from '../PostureViews'
import { requirePostureViewer } from '../posture-access'

export const dynamic = 'force-dynamic'

export default async function PostureMatrixPage() {
  await requirePostureViewer()
  let matrix: string | null = null
  try {
    matrix = (await readSandboxPostureArtifact('MATRIX.md')).toString('utf8')
  } catch {
    // The view says that the matrix could not be read.
  }
  return <PostureMatrix matrix={matrix} reportSite={process.env.OPENBANK_SANDBOX_POSTURE_REPORTS_URL ?? null} />
}
