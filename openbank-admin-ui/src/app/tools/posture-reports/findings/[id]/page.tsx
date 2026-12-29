// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { notFound } from 'next/navigation'
import { PostureFinding } from '../../PostureViews'
import { loadOverview, requirePostureViewer } from '../../posture-access'

export const dynamic = 'force-dynamic'

export default async function PostureFindingPage({ params }: { params: Promise<{ id: string }> }) {
  await requirePostureViewer()
  // Next passes the segment still encoded.
  let id: string
  try {
    id = decodeURIComponent((await params).id)
  } catch {
    notFound()
  }
  const snapshot = await loadOverview()
  if (!snapshot?.activeFindings) return <PostureFinding detail={null} />
  const item = snapshot.activeFindings.find(row => row.id === id)
  if (!item) notFound()
  const run = item.carried && snapshot.review ? snapshot.review.run : snapshot.run
  return <PostureFinding detail={{ item, run, fix: snapshot.fixes.find(row => row.id === id) ?? null }} />
}
