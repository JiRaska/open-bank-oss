// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { readSandboxPostureArtifact } from '@/lib/discovery'
import { PostureMatrix } from '../PostureViews'
import { loadOverview, requirePostureViewer } from '../posture-access'

export const dynamic = 'force-dynamic'

export default async function PostureMatrixPage() {
  await requirePostureViewer()
  const [snapshot, matrix] = await Promise.all([
    loadOverview(),
    readSandboxPostureArtifact('MATRIX.md').then(data => data.toString('utf8')).catch(() => null),
  ])
  return <PostureMatrix snapshot={snapshot} matrix={matrix} reportSite={process.env.OPENBANK_SANDBOX_POSTURE_REPORTS_URL ?? null} />
}
