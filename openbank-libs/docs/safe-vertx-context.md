# Running coroutines on the safe Vert.x context

`com.openbank.libs.vertx.runOnSafeVertxContext(block)` (`openbank-libs-runtime`) runs a suspending block from a non-Vert.x thread, such as a Temporal activity or a startup hook, and returns its result.

## What it guarantees

- The block starts on the safe (isolated) duplicated context that `VertxContextSupport.subscribeAndAwait` provides.
- **Every continuation returns to that same context**, including after awaiting a future completed on another Vert.x context or on a plain thread. Hibernate Reactive calls such as `withTransaction` therefore always see a context flagged as safe.
- **A refused resume fails and never hangs.** If the context rejects a continuation (for example, because its event loop has shut down), the coroutine is cancelled with that failure as the cause, and the caller's `subscribeAndAwait` returns the failure.
- Exceptions and cancellation from the block propagate to the caller unchanged.

## When to use it

Use it instead of `subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { ... }.asUni() }`. That shape only starts on the safe context. `Unconfined` resumes each continuation on whichever thread completed the awaited future, so a reactive-persistence call after an await fails with "requires a safe (isolated) Vert.x sub-context". The failure stays latent until an asynchronous await precedes a transaction.

Code on the path should rethrow `CancellationException` before any catch-all. Otherwise a cancelled block degrades into a failure value and keeps running.

## Enforcement

The enforced gate `unconfined-in-subscribe-and-await` (`.github/scripts/check-unconfined-in-subscribe-and-await.py`) flags `Dispatchers.Unconfined` in any `src/main` file that calls a `VertxContextSupport` entry point. Existing occurrences sit in its shrink-only baseline, and each baseline key names the migration issue.
