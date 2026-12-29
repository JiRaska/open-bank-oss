# GDPR erasure of a party

`DELETE /api/v1/parties/{id}` clears the identifying data of the party, keeps and reports the data whose
retention is not decided, and publishes `PARTY_ERASED` in one transaction. The services that already handle the
event act on it, and those that are expected to answer report what they did on `openbank.party.erasure-outcomes`.
It is not a proof that the person is erased everywhere: `notCovered` in the answer of
`GET /api/v1/parties/{id}/erasure` names every other module with personal data, and the sign-in account at the
identity provider is not covered either. What a service is expected to do is declared in
`openbank-libs/governance/erasure-handling.yaml`.

## The erasure was refused (409)

The message names every condition that has to end first: an open account, open credit, an unfinished
protected-account request, or a legal hold. Nothing was erased. A 5xx means that one of these could not be
established; the erasure is refused then as well, so repeat it when the other service is back.

A person can have several party ids after a merge. They are erased together, in one transaction with one event
each, whichever of the ids the request names. An open item of any of them refuses the whole request. If a merge
changes the set during the request, the answer is 409 as well, and repeating the request is enough.

Compliance staff place and release legal holds at `/api/v1/parties/{id}/erasure-holds`. Give a case number as the
reference, not the facts of the case.

## PartyErasureUnanswered

`GET /api/v1/parties/{id}/erasure` lists the services that have not answered in `missing`.
`mergedParties` shows the same for every other id of the person. When nothing is missing, `allExpectedAnswered` is
true: every service that is expected to answer has answered. The modules in `notCovered` have not.

1. Is the service running, and does its consumer of `openbank.party.events` keep up?
2. Is the event in its dead-letter topic? Fix the cause and replay it. Every handler can be repeated.
3. Did the service answer, but the answer is in `openbank.dlq.party.erasure-outcomes-in`? Replay it there.
4. Otherwise repeat the `DELETE`. It publishes the event again and asks every service again.

## PartyErasureMetricsAbsent

The monitor is registered but has measured nothing. Look for a failing `party-erasure-monitor` in the log of
party-service.

## An answer says RETAINED_PENDING_DECISION

The service still holds personal data and nobody has decided for how long. That is not a fault of the
service. The open questions are in `open_decision` in `erasure-handling.yaml`, and
`openbank_party_erasure_pending_decision` counts the affected parties.

## Parties erased before a service had a consumer

They have no request row, or a request that did not expect that service, so nothing reports them as missing.
Repeating the `DELETE` reaches every service that consumes the event now.

An earlier erasure covered only the id it named, so a duplicate can be closed while the party it was merged into
is still in use. A repeated `DELETE` erases all ids of the merge, that party included, and cannot be undone. It is
therefore refused with 409 until `survivorId` names that party. Add it only when the request of the person covers
that party too.
