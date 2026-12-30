// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
//
// The software device signs what sca-service verifies: both read the same published vectors.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { linkingPayload } from '../src/sca-device.ts'
import type { Decision, PendingChallenge } from '../src/sca-device.ts'

type Vector = Omit<PendingChallenge, 'id'> & { challengeId: string; decision: Decision; signed: string }

const file = new URL('../../../openbank-contracts/openbank-sca-service/approval-linking-vectors.json', import.meta.url)
const vectors = JSON.parse(readFileSync(file, 'utf8')) as { requests: Vector[] }

test('a third-party consent is signed as published, approved and denied', () => {
  assert.deepEqual(vectors.requests.map((v) => v.decision).sort(), ['APPROVED', 'DENIED'])
  for (const v of vectors.requests) {
    const challenge = { ...v, id: v.challengeId, reference: v.approvalRequestId }
    assert.equal(linkingPayload(challenge, v.decision), v.signed)
  }
})

test('every other consent grant keeps the general form', () => {
  const own = { id: 'c', purpose: 'CONSENT_GRANT', reference: 'r', approvalRequestId: 'r' }
  assert.equal(linkingPayload(own, 'APPROVED'), 'c|APPROVED||||r')
})
