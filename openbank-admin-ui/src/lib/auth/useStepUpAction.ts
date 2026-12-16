// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import { signIn as nextAuthSignIn } from 'next-auth/react'
import {
  clearPendingStepUp,
  readStepUpRequired,
  resumePendingStepUp,
  sendStepUpRequest,
  startStepUp,
  type SignInFn,
  type StepUpDemand,
  type StepUpRequest,
  type StepUpResume,
} from '@/lib/auth/stepUp'

/**
 * State of a high-impact action that may need a passkey step-up (ADR-0399 D3).
 *  - `idle` / `running`
 *  - `prompt`        the backend asked for a step-up; show `StepUpPrompt`, wait for the operator
 *  - `redirecting`   the operator agreed; the browser is leaving for Keycloak
 *  - `cancelled`     the operator declined; nothing was sent again
 *  - `done`          a response arrived (the caller interprets it: 2xx, 409, a plain 403 …)
 *  - `still_required` the one automatic retry after a step-up was refused again — no further retry
 */
export type StepUpActionState =
  | { kind: 'idle' }
  | { kind: 'running' }
  | { kind: 'prompt'; demand: StepUpDemand }
  | { kind: 'redirecting' }
  | { kind: 'cancelled' }
  | { kind: 'done'; response: Response; afterStepUp: boolean }
  | { kind: 'still_required' }
  | { kind: 'failed' }

export interface UseStepUpActionOptions {
  /** Stable id of the action (e.g. `catalog.publish-ir`); binds the stored retry to this action. */
  actionId: string
  /** Where Keycloak returns the operator. Defaults to the current path + query. */
  returnTo?: () => string
  fetchFn?: typeof fetch
  signIn?: SignInFn
}

const defaultSignIn: SignInFn = (provider, options, params) => nextAuthSignIn(provider, options, params)

function currentPath(): string {
  if (typeof window === 'undefined') return '/'
  return `${window.location.pathname}${window.location.search}`
}

export function useStepUpAction(opts: UseStepUpActionOptions) {
  const { actionId } = opts
  const fetchFn = opts.fetchFn ?? fetch
  const signIn = opts.signIn ?? defaultSignIn
  const returnTo = opts.returnTo ?? currentPath
  const [state, setState] = useState<StepUpActionState>({ kind: 'idle' })
  const pending = useRef<{ request: StepUpRequest; demand: StepUpDemand } | null>(null)
  const resumeAttempt = useRef<Promise<StepUpResume> | null>(null)

  // On return from Keycloak: replay the stored action once (resumePendingStepUp deletes it first).
  useEffect(() => {
    let alive = true
    // React can restart this effect on mount. Reuse the consumed retry and observe its result.
    resumeAttempt.current ??= resumePendingStepUp(actionId, fetchFn)
    void resumeAttempt.current.then(result => {
      if (!alive) return
      if (result.kind === 'retried') setState({ kind: 'done', response: result.response, afterStepUp: true })
      else if (result.kind === 'still_required') setState({ kind: 'still_required' })
    }).catch(() => { if (alive) setState({ kind: 'failed' }) })
    return () => { alive = false }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- once per mount, by design
  }, [actionId])

  const run = useCallback(async (request: StepUpRequest) => {
    setState({ kind: 'running' })
    let response: Response
    try {
      response = await sendStepUpRequest(request, fetchFn)
    } catch {
      setState({ kind: 'failed' })
      return
    }
    const demand = await readStepUpRequired(response)
    if (demand) {
      pending.current = { request, demand }
      setState({ kind: 'prompt', demand })
      return
    }
    setState({ kind: 'done', response, afterStepUp: false })
  }, [fetchFn])

  const confirm = useCallback(async () => {
    const p = pending.current
    if (!p) return
    pending.current = null
    setState({ kind: 'redirecting' })
    try {
      await startStepUp({ actionId, request: p.request, demand: p.demand, returnTo: returnTo(), signIn })
    } catch {
      clearPendingStepUp()
      setState({ kind: 'failed' })
    }
  }, [actionId, returnTo, signIn])

  const cancel = useCallback(() => {
    pending.current = null
    clearPendingStepUp()
    setState({ kind: 'cancelled' })
  }, [])

  return { state, run, confirm, cancel }
}
