# Runtime retries and pinned revision loading

## Concurrent reads

Reuse a PinnedRevisionLoader instance across requests that share a revision source and verifier.
Concurrent cold reads of one revision identity share the source fetch. If the caller supplies
a signed copy, verification is shared only for matching content, including the optional ML-DSA
signature. A failed load is not cached. A later call can recover after the source becomes available.

The loader is synchronous. Keep blocking reads off the event loop and bound source I/O.
Coalescing is local to the loader instance. It cannot suppress traffic across replicas.

## Timeouts and cancellation

Size the synchronous Transit timeout for the whole operation. Waiting for the token lock,
logging in and retrying an authorized request after token refresh all spend the same budget.
A slow login can therefore leave too little time for the next attempt. Check login latency
and lock contention before increasing the timeout. An HTTP timeout leaves the remote outcome
uncertain. Reconcile state before retrying an operation with side effects.

EventRetry checks coroutine cancellation between attempts even when backoff is zero.
Allow cancellation to propagate so a stopped consumer does not start another attempt.
