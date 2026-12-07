// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useCallback, useMemo, useRef, useState } from 'react'
import {
  acceptRephrase,
  buildRephrasePrompt,
  explainSimulation,
  type Lang,
  type PassportAdmissionSimulation,
  type PassportMode,
  type SimulationExplanation,
} from './explain'

export type RephraseStatus = 'idle' | 'loading' | 'rephrased' | 'rejected' | 'unavailable'

export interface UseSimulationExplanation {
  explanation: SimulationExplanation | null
  /** The assistant's rephrasing, only when it passed the citation check. */
  rephrased: string | null
  status: RephraseStatus
  /** Operator-triggered: ask the existing ui-assistant (`/api/agent/chat`) to rephrase the template. */
  requestRephrase: () => Promise<void>
}

/**
 * Deterministic explanation of a simulation result, plus an opt-in assistant rephrasing.
 * Nothing is sent until `requestRephrase()` is called, and what is sent is `buildRephrasePrompt`
 * over the allow-listed projection — never the raw response.
 */
export function useSimulationExplanation(
  sim: PassportAdmissionSimulation | null,
  lang: Lang,
  mode?: PassportMode | null,
  fetchImpl: typeof fetch = (...args) => fetch(...args),
): UseSimulationExplanation {
  const explanation = useMemo(() => (sim ? explainSimulation(sim, lang, mode) : null), [sim, lang, mode])
  const [state, setState] = useState<{ key: SimulationExplanation | null; status: RephraseStatus; text: string | null }>(
    { key: null, status: 'idle', text: null },
  )
  const generation = useRef(0)

  const requestRephrase = useCallback(async () => {
    if (!explanation) return
    const mine = ++generation.current
    setState({ key: explanation, status: 'loading', text: null })
    try {
      const res = await fetchImpl('/api/agent/chat', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          messages: [{ role: 'user', content: buildRephrasePrompt(explanation, lang) }],
          context: 'admin page passport admission simulation',
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (mine !== generation.current) return
      if (!res.ok || data?.error) {
        setState({ key: explanation, status: 'unavailable', text: null })
        return
      }
      const accepted = acceptRephrase(data?.reply, explanation)
      setState({ key: explanation, status: accepted ? 'rephrased' : 'rejected', text: accepted })
    } catch {
      if (mine === generation.current) setState({ key: explanation, status: 'unavailable', text: null })
    }
  }, [explanation, lang, fetchImpl])

  // A rephrasing belongs to the explanation it was made for; a new result or language resets it.
  const current = state.key === explanation
  return {
    explanation,
    rephrased: current ? state.text : null,
    status: current ? state.status : 'idle',
    requestRephrase,
  }
}
