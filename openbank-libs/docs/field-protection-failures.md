# Field protection failures

`FieldProtector` (ADR-0320) never returns a value it could not protect or open. It throws, and the type says
what the caller may conclude:

| Exception | Meaning | What a caller may do |
|---|---|---|
| `DecryptionRejectedException` | The key holder answered and refused this ciphertext: wrong key, wrong associated data or a damaged value. | Treat the value as wrong. This is the only failure that can prove that a ciphertext is bound to its row. |
| Any other `FieldProtectionException` | The operation did not happen: timeout, denied token, unreachable service, malformed answer. | Retry later. It says nothing about the value. |

`DecryptionRejectedException` is a `FieldProtectionException`, so code that only needs to fail closed can catch
the parent. `OpenBaoTransitFieldProtector` throws it for a `decrypt` that OpenBao answers with HTTP 400.
OpenBao also answers 400 when the key does not exist, so check the key first (`verifyKey`, or open a value that
must open) before drawing a conclusion about a row.

## Logins during an outage

`CachingOpenBaoTokenSource` runs one login at a time. Callers that wait while a login fails get that failure
instead of repeating the login one after another. The failure is not cached: a caller that comes later tries
again.
