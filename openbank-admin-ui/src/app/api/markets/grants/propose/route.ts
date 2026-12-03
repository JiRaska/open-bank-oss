// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import { NextRequest, NextResponse } from 'next/server'
import { toProposalBody, validateProposal, type GrantProposalInput } from '@/lib/markets/grants'
import { passportGrantUpstream } from '@/lib/markets/upstream'

// Propose a passport grant. Approval is deliberately NOT exposed by the console.
export async function POST(req: NextRequest) {
  const input = await req.json().catch(() => null) as Partial<GrantProposalInput> | null
  if (!input || typeof input !== 'object') return NextResponse.json({ error: 'invalid' }, { status: 400 })
  const fields = validateProposal(input)
  if (Object.keys(fields).length > 0) return NextResponse.json({ error: 'invalid', fields }, { status: 400 })
  return passportGrantUpstream('markets:grant:propose', '/api/v2/passport-grants', toProposalBody(input as GrantProposalInput))
}
