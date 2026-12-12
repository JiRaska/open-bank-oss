// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.governed

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Test payload: money and rates are [DecimalString]s, so floating-point money cannot be expressed. */
data class RatePack(
    val currency: String,
    val note: String,
    val rates: Map<String, DecimalString>,
    val tiers: List<Int>,
) : GovernedPayload {
    init {
        require(currency.matches(Regex("^[A-Z]{3}$"))) { "ISO 4217 code expected" }
    }

    override fun canonicalValue(): Any? = mapOf(
        "currency" to currency,
        "note" to note,
        "rates" to rates.mapValues { it.value.value },
        "tiers" to tiers,
    )
}

/** Test-only HMAC-free fake: "signs" by prefixing the envelope hash with the key id. */
private class FakeVerifier(private val knownKeys: Set<String> = setOf("k1")) : SignatureVerifier {
    override fun verify(envelopeHash: String, signature: ArtifactSignature): SignatureVerdict = when {
        signature.keyId !in knownKeys -> SignatureVerdict.UNKNOWN_KEY
        signature.value == sign(signature.keyId, envelopeHash) -> SignatureVerdict.VALID
        else -> SignatureVerdict.INVALID
    }

    companion object {
        fun sign(keyId: String, envelopeHash: String) = "$keyId:$envelopeHash"
    }
}

class GovernedArtifactTest {
    private val prague = ZoneId.of("Europe/Prague")
    private val from = Instant.parse("2027-01-01T00:00:00Z")
    private val registry = HashProfileRegistry.governedDefault()
    private val verifier = FakeVerifier()
    private val golden: Map<String, String> = jacksonObjectMapper().readValue(
        requireNotNull(javaClass.getResourceAsStream("/governed/golden-envelope-v1.json")).readAllBytes(),
    )

    private val payload = RatePack(
        currency = "CZK",
        note = "Sazba € é\u0001",
        rates = mapOf(
            "standard" to DecimalString.parse("0.0350"),
            "bonus" to DecimalString.of(BigDecimal("0.0125"), 4),
        ),
        tiers = listOf(1, 250000),
    )

    private fun goldenArtifact(): GovernedArtifact<RatePack> = GovernedArtifact.seal(
        artifactType = "market-manifest",
        id = "cz-retail",
        version = 3,
        effectiveFrom = from,
        payload = payload,
    ).copy(
        effectiveUntil = EffectiveUntil.OnLocalDate(LocalDate.parse("2027-12-31"), prague, EndSemantics.INCLUSIVE),
        schemaRef = "governed/market-manifest/v1",
        approval = ArtifactApproval("four-eyes/v1", "maker-1", "checker-1", Instant.parse("2026-12-01T09:30:00Z")),
        approvalPolicy = "four-eyes/v1",
        legalSources = listOf("example-decree-2026-01"),
        owner = "team-products",
        lifecycleState = "ACTIVE",
        dependencies = listOf(
            ArtifactRef(
                "product-ir",
                "current-account",
                2,
                golden.getValue("dependencyContentHash"),
                "product-ir-canonical-v1",
            ),
        ),
    )

    private fun signed(a: GovernedArtifact<RatePack>, keyId: String = "k1") =
        a.copy(signature = ArtifactSignature(keyId, "test-fake", FakeVerifier.sign(keyId, a.envelopeHash())))

    private fun refusal(r: GovernedVerification) = (r as GovernedVerification.Refused).reason

    // --- golden fixtures (expected values computed independently in ECMAScript) ---

    @Test
    fun `payload canonical form and contentHash match the golden fixture`() {
        assertThat(Jcs.canonicalString(payload.canonicalValue())).isEqualTo(golden["payloadCanonical"])
        assertThat(goldenArtifact().contentHash).isEqualTo(golden["contentHash"])
    }

    @Test
    fun `envelope canonical form and envelopeHash match the golden fixture`() {
        val a = goldenArtifact()
        assertThat(Jcs.canonicalString(a.envelopeCanonicalValue())).isEqualTo(golden["envelopeCanonical"])
        assertThat(a.envelopeHash()).isEqualTo(golden["envelopeHash"])
    }

    @Test
    fun `signature and lifecycleState are outside the envelope hash, payload only through contentHash`() {
        val a = goldenArtifact()
        assertThat(signed(a).envelopeHash()).isEqualTo(a.envelopeHash())
        assertThat(a.copy(lifecycleState = "RETIRED").envelopeHash()).isEqualTo(a.envelopeHash())
        assertThat(a.copy(owner = "other").envelopeHash()).isNotEqualTo(a.envelopeHash())
    }

    // --- verify ---

    @Test
    fun `a signed artefact verifies inside its interval`() {
        val a = signed(goldenArtifact())
        val r = GovernedArtifactVerifier.verify(
            a,
            registry,
            verifier,
            Instant.parse("2027-06-01T00:00:00Z"),
            golden["envelopeHash"],
        )
        assertThat(r).isEqualTo(GovernedVerification.Verified(golden.getValue("envelopeHash")))
    }

    @Test
    fun `unknown hash profile is refused`() {
        val a = signed(goldenArtifact().copy(hashProfile = "product-ir-canonical-v1"))
        assertThat(
            refusal(GovernedArtifactVerifier.verify(a, registry, verifier, from)),
        ).isEqualTo(GovernedRefusal.UNKNOWN_HASH_PROFILE)
        val empty = HashProfileRegistry(emptyList())
        assertThat(refusal(GovernedArtifactVerifier.verify(signed(goldenArtifact()), empty, verifier, from)))
            .isEqualTo(GovernedRefusal.UNKNOWN_HASH_PROFILE)
    }

    @Test
    fun `tampered payload is refused`() {
        val a = signed(goldenArtifact())
        val tampered = a.copy(
            payload = a.payload.copy(
                rates =
                a.payload.rates + ("standard" to DecimalString.parse("0.0351")),
            ),
        )
        assertThat(refusal(GovernedArtifactVerifier.verify(tampered, registry, verifier, from)))
            .isEqualTo(GovernedRefusal.CONTENT_HASH_MISMATCH)
    }

    @Test
    fun `a payload outside the profile's value model is refused, not thrown`() {
        val bad = GovernedPayload { mapOf("amount" to BigDecimal("1.00")) }
        val a = GovernedArtifact("t", "i", 1, from, "0".repeat(64), Rfc8785HashProfile.ID, bad)
        assertThat(refusal(GovernedArtifactVerifier.verify(a, registry, verifier, from)))
            .isEqualTo(GovernedRefusal.PAYLOAD_NOT_CANONICALISABLE)
    }

    @Test
    fun `tampered envelope breaks the signature and a pinned envelope hash`() {
        val a = signed(goldenArtifact())
        listOf(
            a.copy(version = 4),
            a.copy(effectiveFrom = from.minusSeconds(1)),
            a.copy(legalSources = emptyList()),
            a.copy(schemaRef = null),
            a.copy(dependencies = emptyList()),
            a.copy(
                effectiveUntil = EffectiveUntil.OnLocalDate(
                    LocalDate.parse("2027-12-31"),
                    prague,
                    EndSemantics.EXCLUSIVE,
                ),
            ),
        ).forEach { t ->
            assertThat(
                refusal(GovernedArtifactVerifier.verify(t, registry, verifier, from)),
            ).isEqualTo(GovernedRefusal.SIGNATURE_INVALID)
            assertThat(refusal(GovernedArtifactVerifier.verify(t, registry, verifier, from, golden["envelopeHash"])))
                .isEqualTo(GovernedRefusal.ENVELOPE_HASH_MISMATCH)
        }
    }

    @Test
    fun `tampered, unsigned, unknown-key and foreign signing-input signatures are refused`() {
        val a = goldenArtifact()
        val s = signed(a)
        val cases = mapOf(
            a to GovernedRefusal.UNSIGNED,
            s.copy(signature = s.signature!!.copy(value = "k1:" + "0".repeat(64))) to GovernedRefusal.SIGNATURE_INVALID,
            signed(a, keyId = "k9") to GovernedRefusal.SIGNATURE_KEY_UNKNOWN,
            s.copy(signature = s.signature.copy(signingInputProfile = "raw-payload")) to
                GovernedRefusal.UNSUPPORTED_SIGNING_INPUT,
        )
        cases.forEach { (artifact, reason) ->
            assertThat(refusal(GovernedArtifactVerifier.verify(artifact, registry, verifier, from))).isEqualTo(reason)
        }
    }

    @Test
    fun `a declared approval policy with no approval is refused`() {
        val a = signed(goldenArtifact().copy(approval = null))
        val r = GovernedArtifactVerifier.verify(a, registry, verifier, from)
        assertThat(refusal(r)).isEqualTo(GovernedRefusal.APPROVAL_MISSING)
        assertThat(GovernedRefusal.APPROVAL_MISSING.code).isEqualTo("governed.approval_missing")
    }

    @Test
    fun `an approval recorded under another policy is refused`() {
        val other =
            ArtifactApproval("single-approver/v1", "maker-1", "checker-1", Instant.parse("2026-12-01T09:30:00Z"))
        val a = signed(goldenArtifact().copy(approval = other))
        val r = GovernedArtifactVerifier.verify(a, registry, verifier, from)
        assertThat(refusal(r)).isEqualTo(GovernedRefusal.APPROVAL_POLICY_MISMATCH)
        assertThat(GovernedRefusal.APPROVAL_POLICY_MISMATCH.code).isEqualTo("governed.approval_policy_mismatch")
    }

    @Test
    fun `no declared approval policy means approval is not required`() {
        val a = signed(goldenArtifact().copy(approvalPolicy = null, approval = null))
        assertThat(GovernedArtifactVerifier.verify(a, registry, verifier, from))
            .isEqualTo(GovernedVerification.Verified(a.envelopeHash()))
    }

    @Test
    fun `refusal codes are stable and unique`() {
        val codes = GovernedRefusal.entries.map { it.code }
        assertThat(codes).doesNotHaveDuplicates().allMatch { it.matches(Regex("^governed\\.[a-z_]+$")) }
        assertThat(GovernedRefusal.CONTENT_HASH_MISMATCH.code).isEqualTo("governed.content_hash_mismatch")
    }

    // --- interval edges ---

    @Test
    fun `local-date INCLUSIVE end covers the whole day in its zone`() {
        val a = signed(goldenArtifact())
        val lastNano = Instant.parse("2027-12-31T22:59:59.999999999Z") // 23:59:59.999999999 CET
        val nextDay = Instant.parse("2027-12-31T23:00:00Z")
        assertThat(
            GovernedArtifactVerifier.verify(a, registry, verifier, lastNano),
        ).isInstanceOf(GovernedVerification.Verified::class.java)
        assertThat(
            refusal(GovernedArtifactVerifier.verify(a, registry, verifier, nextDay)),
        ).isEqualTo(GovernedRefusal.EXPIRED)
        assertThat(refusal(GovernedArtifactVerifier.verify(a, registry, verifier, from.minusNanos(1))))
            .isEqualTo(GovernedRefusal.NOT_YET_EFFECTIVE)
        assertThat(
            GovernedArtifactVerifier.verify(a, registry, verifier, from),
        ).isInstanceOf(GovernedVerification.Verified::class.java)
    }

    @Test
    fun `local-date EXCLUSIVE end stops at the start of that day in its zone`() {
        val until = EffectiveUntil.OnLocalDate(LocalDate.parse("2027-07-01"), prague, EndSemantics.EXCLUSIVE)
        assertThat(until.exclusiveEnd()).isEqualTo(Instant.parse("2027-06-30T22:00:00Z")) // CEST
        val a = goldenArtifact().copy(effectiveUntil = until)
        assertThat(a.isEffectiveAt(Instant.parse("2027-06-30T21:59:59.999999999Z"))).isTrue()
        assertThat(a.isEffectiveAt(Instant.parse("2027-06-30T22:00:00Z"))).isFalse()
    }

    @Test
    fun `instant end semantics differ exactly at the bound`() {
        val end = Instant.parse("2027-03-01T00:00:00Z")
        val excl = goldenArtifact().copy(effectiveUntil = EffectiveUntil.AtInstant(end, EndSemantics.EXCLUSIVE))
        val incl = goldenArtifact().copy(effectiveUntil = EffectiveUntil.AtInstant(end, EndSemantics.INCLUSIVE))
        assertThat(excl.isEffectiveAt(end)).isFalse()
        assertThat(incl.isEffectiveAt(end)).isTrue()
        assertThat(incl.isEffectiveAt(end.plusNanos(1))).isFalse()
        assertThat(excl.isEffectiveAt(end.minusNanos(1))).isTrue()
        assertThat(excl.envelopeHash()).isNotEqualTo(incl.envelopeHash())
        assertThat(goldenArtifact().copy(effectiveUntil = null).isEffectiveAt(Instant.MAX)).isTrue()
    }

    @Test
    fun `an interval that ends before it starts is refused, INCLUSIVE at the start is a one-instant interval`() {
        assertThatThrownBy {
            goldenArtifact().copy(effectiveUntil = EffectiveUntil.AtInstant(from, EndSemantics.EXCLUSIVE))
        }
            .isInstanceOf(IllegalArgumentException::class.java)
        val single = goldenArtifact().copy(effectiveUntil = EffectiveUntil.AtInstant(from, EndSemantics.INCLUSIVE))
        assertThat(single.isEffectiveAt(from)).isTrue()
        assertThat(single.isEffectiveAt(from.plusNanos(1))).isFalse()
    }

    // --- construction validation ---

    @Test
    fun `maker equal to checker is refused`() {
        assertThatThrownBy { ArtifactApproval("p", "same", "same", from) }
            .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("four-eyes")
    }

    @Test
    fun `envelope invariants are validated on construction`() {
        val ok = goldenArtifact()
        val bad = listOf<() -> Any>(
            { ok.copy(version = 0) },
            { ok.copy(id = " ") },
            { ok.copy(artifactType = "") },
            { ok.copy(contentHash = "ABC") },
            { ok.copy(contentHash = ok.contentHash.uppercase()) },
            { ok.copy(hashProfile = "") },
            { ok.copy(schemaRef = "") },
            { ok.copy(approvalPolicy = "") },
            { ok.copy(owner = "") },
            { ok.copy(lifecycleState = "") },
            { ok.copy(legalSources = listOf("a", "a")) },
            { ok.copy(legalSources = listOf("")) },
            { ok.copy(dependencies = ok.dependencies + ok.dependencies) },
            { ArtifactRef("t", "i", 0, ok.contentHash, "p") },
            { ArtifactRef("", "i", 1, ok.contentHash, "p") },
            { ArtifactRef("t", "", 1, ok.contentHash, "p") },
            { ArtifactRef("t", "i", 1, "x", "p") },
            { ArtifactRef("t", "i", 1, ok.contentHash, "") },
            { ArtifactSignature("", "a", "v") },
            { ArtifactSignature("k", "", "v") },
            { ArtifactSignature("k", "a", "") },
            { ArtifactSignature("k", "a", "v", "") },
            { ArtifactApproval("", "m", "c", from) },
            { ArtifactApproval("p", "", "c", from) },
            { ArtifactApproval("p", "m", "", from) },
            { HashProfileRegistry(listOf(Rfc8785HashProfile, Rfc8785HashProfile)) },
            { RatePack("czk", "", emptyMap(), emptyList()) },
        )
        bad.forEachIndexed { i, f ->
            assertThatThrownBy { f() }.describedAs("case $i").isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(HashProfileRegistry.governedDefault().ids).containsExactly(Rfc8785HashProfile.ID)
    }

    @Test
    fun `DecimalString keeps scale and refuses non-plain forms`() {
        assertThat(DecimalString.of(BigDecimal("4.5"), 2).value).isEqualTo("4.50")
        assertThat(DecimalString.of(BigDecimal("-0.000"), 2).value).isEqualTo("0.00")
        assertThat(DecimalString.parse("-12.50").toBigDecimal()).isEqualByComparingTo("-12.5")
        assertThat(DecimalString.parse("7").toString()).isEqualTo("7")
        listOf("1e3", "+1", "01.0", "1.", ".5", "-0", "-0.00", "1,5", "NaN", "").forEach { s ->
            assertThatThrownBy {
                DecimalString.parse(s)
            }.describedAs(s).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThatThrownBy {
            DecimalString.of(BigDecimal("1.005"), 2)
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { DecimalString.of(BigDecimal.ONE, -1) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    // --- properties ---

    @Test
    fun `contentHash is deterministic and independent of map insertion order (property)`(): Unit = runBlocking {
        checkAll(300, Arb.map(Arb.string(0..12), Arb.int(0..1_000_000), maxSize = 12)) { m ->
            val forward = GovernedPayload { mapOf("rates" to m.mapValues { "0.${it.value}" }, "k" to m.keys.sorted()) }
            val reversed = GovernedPayload {
                linkedMapOf(
                    "k" to m.keys.sorted(),
                    "rates" to LinkedHashMap(m.entries.reversed().associate { it.key to "0.${it.value}" }),
                )
            }
            assertThat(
                Rfc8785HashProfile.hash(forward),
            ).isEqualTo(Rfc8785HashProfile.hash(reversed)).isEqualTo(Rfc8785HashProfile.hash(forward))
        }
    }

    @Test
    fun `envelopeHash is deterministic and changes with any core field (property)`(): Unit = runBlocking {
        checkAll(200, Arb.int(1..100_000), Arb.list(Arb.string(1..8), 0..4)) { version, sources ->
            val a = goldenArtifact().copy(
                version = version,
                legalSources = sources.distinct().filter {
                    it.isNotBlank()
                },
            )
            assertThat(a.envelopeHash()).isEqualTo(a.copy().envelopeHash())
            assertThat(a.copy(version = version + 1).envelopeHash()).isNotEqualTo(a.envelopeHash())
            val verified = GovernedArtifactVerifier.verify(signed(a), registry, verifier, from)
            assertThat(verified).isEqualTo(GovernedVerification.Verified(a.envelopeHash()))
        }
    }

    // --- set-level: pack version overlap (ADR-0394 D7 point 2) ---

    private fun version(v: Int, start: String, until: EffectiveUntil?): GovernedArtifact<RatePack> =
        GovernedArtifact.seal("market-manifest", "cz-retail", v, Instant.parse(start), payload)
            .copy(effectiveUntil = until)

    @Test
    fun `two versions of one pack with overlapping intervals are refused`() {
        val v1 =
            version(
                1,
                "2027-01-01T00:00:00Z",
                EffectiveUntil.AtInstant(Instant.parse("2027-07-01T00:00:00Z"), EndSemantics.EXCLUSIVE),
            )
        val v2 = version(2, "2027-06-01T00:00:00Z", null)
        val r = GovernedArtifactVerifier.verifySet(listOf(v2, v1))
        assertThat(r?.reason).isEqualTo(GovernedRefusal.PACK_VERSION_OVERLAP)
        assertThat(r?.reason?.code).isEqualTo("governed.pack_version_overlap")
    }

    @Test
    fun `an open-ended older version overlaps every later version of the same pack`() {
        val v1 = version(1, "2027-01-01T00:00:00Z", null)
        val v2 = version(2, "2030-01-01T00:00:00Z", null)
        assertThat(GovernedArtifactVerifier.verifySet(listOf(v1, v2))?.reason)
            .isEqualTo(GovernedRefusal.PACK_VERSION_OVERLAP)
    }

    @Test
    fun `an INCLUSIVE end at the next start overlaps by one instant`() {
        val at = Instant.parse("2027-07-01T00:00:00Z")
        val v1 = version(1, "2027-01-01T00:00:00Z", EffectiveUntil.AtInstant(at, EndSemantics.INCLUSIVE))
        val v2 = version(2, "2027-07-01T00:00:00Z", null)
        assertThat(GovernedArtifactVerifier.verifySet(listOf(v1, v2))?.reason)
            .isEqualTo(GovernedRefusal.PACK_VERSION_OVERLAP)
    }

    @Test
    fun `consecutive versions with an exclusive end equal to the next start are valid`() {
        val at = Instant.parse("2027-07-01T00:00:00Z")
        val v1 = version(1, "2027-01-01T00:00:00Z", EffectiveUntil.AtInstant(at, EndSemantics.EXCLUSIVE))
        val v2 = version(2, "2027-07-01T00:00:00Z", null)
        assertThat(GovernedArtifactVerifier.verifySet(listOf(v2, v1))).isNull()
    }

    @Test
    fun `overlapping intervals of DIFFERENT packs are not an overlap`() {
        val a = version(1, "2027-01-01T00:00:00Z", null)
        val b = a.copy(id = "sk-retail")
        val c = a.copy(artifactType = "kyb-country-pack")
        assertThat(GovernedArtifactVerifier.verifySet(listOf(a, b, c))).isNull()
    }

    // --- new publication: references only in payload (ADR-0394 D7 point 4) ---

    @Test
    fun `a new publication with non-empty envelope dependencies is refused`() {
        val a = signed(goldenArtifact())
        val r = GovernedArtifactVerifier.verifyNewPublication(
            a,
            registry,
            verifier,
            Instant.parse("2027-06-01T00:00:00Z"),
        )
        assertThat(refusal(r)).isEqualTo(GovernedRefusal.REF_OUTSIDE_PAYLOAD)
        assertThat(refusal(r).code).isEqualTo("governed.ref_outside_payload")
    }

    @Test
    fun `a new publication with empty dependencies verifies`() {
        val a = signed(goldenArtifact().copy(dependencies = emptyList()))
        val r = GovernedArtifactVerifier.verifyNewPublication(
            a,
            registry,
            verifier,
            Instant.parse("2027-06-01T00:00:00Z"),
        )
        assertThat(r).isEqualTo(GovernedVerification.Verified(a.envelopeHash()))
    }

    @Test
    fun `an existing signed v1 envelope with dependencies keeps its original hash and still verifies`() {
        val a = signed(goldenArtifact())
        assertThat(a.dependencies).isNotEmpty()
        val r = GovernedArtifactVerifier.verify(
            a,
            registry,
            verifier,
            Instant.parse("2027-06-01T00:00:00Z"),
            golden["envelopeHash"],
        )
        assertThat(r).isEqualTo(GovernedVerification.Verified(golden.getValue("envelopeHash")))
    }
}
