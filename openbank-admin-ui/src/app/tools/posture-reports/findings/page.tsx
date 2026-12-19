// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { PostureFindings } from '../PostureViews'
import { loadOverview, requirePostureViewer } from '../posture-access'

export const dynamic = 'force-dynamic'

export default async function PostureFindingsPage() {
  await requirePostureViewer()
  return <PostureFindings snapshot={await loadOverview()} />
}
