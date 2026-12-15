# Governed artifact envelope and the `governed-rfc8785-v1` hash profile

`com.openbank.libs.governed` in `openbank-libs-domain` is a shared envelope for governed
artefacts. A governed artefact is a versioned, effective-dated document whose content is pinned by
a hash and may be signed and approved. Market packs are meant to be the first users. Nothing
adopts the envelope yet. The package is pure Kotlin: it has no framework, no I/O and no clock
reads, so every time is passed in explicitly.

## Parts

| Part | Role |
|---|---|
| `GovernedArtifact<P : GovernedPayload>` | The envelope. It is immutable and validated when constructed. `seal(...)` computes `contentHash` from the payload. |
| `EffectiveUntil.AtInstant` / `EffectiveUntil.OnLocalDate` | End of the effective interval. `EndSemantics` (`EXCLUSIVE` or `INCLUSIVE`) is always stated, and a local date always carries its zone. |
| `ArtifactSignature`, `ArtifactApproval`, `ArtifactRef` | Signature over `envelopeHash`, the four-eyes approval (construction refuses maker == checker), and pinned dependencies. |
| `HashProfile`, `HashProfileRegistry` | A named, pure hashing rule, and the explicit set a verifier accepts. There is no global registry. |
| `Rfc8785HashProfile`, `Jcs`, `JcsParser` | The `governed-rfc8785-v1` profile and its canonicaliser and strict parser. |
| `DecimalString` | A fixed-scale decimal carried as a JSON string. It is the only way money and rates enter a payload. |
| `SignatureVerifier` (port) | Signature check. The crypto adapter belongs in libs-runtime and does not exist yet. |
| `GovernedArtifactVerifier` | `verify(artifact, registry, verifier, at, expectedEnvelopeHash?)` returns `Verified` or `Refused`. |

## The envelope

The core fields are `artifactType`, `id`, `version` (≥ 1), `effectiveFrom`, `contentHash`,
`hashProfile` and `payload`. The optional fields are `effectiveUntil`, `schemaRef`, `signature`,
`approval`, `approvalPolicy`, `legalSources`, `owner`, `lifecycleState` and `dependencies`.

`contentHash` is stored exactly as given. An existing pack family adopts the envelope by
registering its OWN legacy profile, and the verifier recomputes the hash with that profile. No
stored hash is ever recomputed with a different rule. That is why `CanonicalJson` and the
product-IR canonicaliser are left untouched.

`envelopeHash` is `governed-rfc8785-v1` over the envelope fields plus the marker
`"envelopeFormat": "governed-envelope-v1"`. Three fields are left out:

- `payload`, which is represented by `contentHash` + `hashProfile`;
- `signature`, because it signs this hash;
- `lifecycleState`, which is operational state, so a state transition does not need a new
  signature. As a consequence the signature does not cover `lifecycleState`.

The signing input is the UTF-8 bytes of the lowercase hex `envelopeHash`.

## The profile `governed-rfc8785-v1`

The profile is SHA-256 over the RFC 8785 (JCS) canonical UTF-8 form:

- object members are sorted by UTF-16 code units;
- strings are escaped as RFC 8785 §3.2.2.2 specifies;
- numbers are serialised exactly as ECMAScript `Number.prototype.toString` does;
- there is no whitespace.

Money and rates are never JSON numbers. A double cannot hold `0.10`, and RFC 8785 would print
`4.50` as `4.5`. They must therefore be `DecimalString` values. The canonicaliser refuses
`BigDecimal`, `BigInteger`, `Float`, and any `Long` beyond ±2^53.

Conformance is pinned by tests in `openbank-libs-domain/src/test`:

- the RFC 8785 Appendix B number samples;
- the §3.2.2 and §3.2.3 examples;
- 5000 numbers checked against V8;
- an independently computed golden envelope fixture.

## Limits

| Limit | Value | Code |
|---|---|---|
| Container nesting (objects + arrays), outermost = 1 | `Jcs.MAX_DEPTH` = 256 | `jcs.max_depth_exceeded` |
| Size of a serialised document (`hashBytes`) | `Jcs.MAX_INPUT_BYTES` = 4 MiB | `jcs.max_input_size_exceeded` |
| Byte input must be well-formed UTF-8 (never replaced with U+FFFD) | strict decoder | `jcs.invalid_utf8` |

Each limit throws `JcsLimitExceeded`, which is an `IllegalArgumentException` carrying the stable
`JcsLimit.code`. The depth is checked before the parser goes one level deeper, so hostile input
can never cause a `StackOverflowError`.

## Refusal codes

`verify` returns a refusal and never throws for one. It runs the checks in the order below and
returns the first refusal it hits.

| Code | When |
|---|---|
| `governed.unknown_hash_profile` | The artefact's `hashProfile` is not in the registry. |
| `governed.payload_not_canonicalisable` | The payload is outside the profile's value model, or its bytes are not UTF-8. |
| `governed.payload_limit_exceeded` | The payload exceeds `MAX_DEPTH` or `MAX_INPUT_BYTES`. |
| `governed.content_hash_mismatch` | The recomputed content hash differs from `contentHash`. |
| `governed.envelope_hash_mismatch` | The envelope hash differs from the pinned `expectedEnvelopeHash`. |
| `governed.approval_missing` | `approvalPolicy` is declared but no `approval` is carried. |
| `governed.approval_policy_mismatch` | `approval.policyRef` differs from `approvalPolicy`. |
| `governed.unsigned` | There is no signature. |
| `governed.unsupported_signing_input` | The signature is over something other than `governed-envelope-v1/envelope-hash`. |
| `governed.signature_key_unknown` | The port does not know the key. |
| `governed.signature_invalid` | The port rejects the signature. |
| `governed.not_yet_effective` | `at` is before `effectiveFrom`. |
| `governed.expired` | `at` is at or after the exclusive end of the interval. |

Two further codes come from separate entry points, not from `verify`:

| Code | When |
|---|---|
| `governed.pack_version_overlap` | `verifySet`: two versions of one pack (`artifactType`, `id`) have overlapping effective intervals. An absent `effectiveUntil` is infinite; an exclusive end equal to the next `effectiveFrom` is adjacent, not overlapping. |
| `governed.ref_outside_payload` | `verifyNewPublication`: a new publication carries a non-empty envelope `dependencies`. References belong in `payload`. `dependencies` is the only reference-carrying envelope field; existing signed v1 envelopes keep it and still pass `verify`. |
