// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.fincrime.pack

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.audit.decision.DecisionClass
import com.openbank.libs.audit.decision.DecisionOutcome
import com.openbank.libs.audit.decision.DecisionRecord
import com.openbank.libs.fincrime.vocabulary.FincrimeVocabularyJson
import com.openbank.libs.governance.MakerCheckerViolation
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatIllegalArgumentException
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

class CountShadowEpochTest {
    private val signer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val maker = UUID.randomUUID()
    private val reviewer = UUID.randomUUID()
    private val at = Instant.parse("2026-01-01T00:02:00Z")
    private val input = CountObservation(
        CountFeatureRef("velocity_txn_count_h1", 1, "a".repeat(64)),
        11,
        at.minusSeconds(1),
        at,
    )
    private val cases = listOf(
        CountReplayCase("changed", at, listOf(input.copy(value = 10))),
        CountReplayCase("finding", at, listOf(input)),
        CountReplayCase("missing", at, emptyList()),
    )

    @Test
    fun `AML and fraud both produce findings under their independently signed shadow pins`() {
        for (domain in PackDomain.entries) {
            val (baseline, candidate) = fixtures(domain)
            val replay = CountShadowReplay.evidence(baseline, candidate, cases)
            assertThat(replay.evaluatedCases).isEqualTo(2)
            assertThat(replay.changedCases).isEqualTo(1)
            assertThat(CountShadowReplay.evidence(baseline, candidate, cases.reversed())).isEqualTo(replay)

            val first = epoch(replay)
            val pinned = verify(first, candidate, replay)
            val evaluated = pinned.evaluate(at, listOf(input))
            assertThat(evaluated.epoch).isEqualTo(first.number)
            assertThat(evaluated.pack).isEqualTo(candidate.reference)
            assertThat(evaluated.replayDigest).isEqualTo(replay.digest)
            assertThat((evaluated.result as CountEvaluation.Evaluated).findings).hasSize(1)
            val missing = pinned.evaluate(at, emptyList())
            assertThat((missing.result as CountEvaluation.Incomplete).failure)
                .isEqualTo(CountEvaluationFailure.MISSING_FEATURE)
            assertThatIllegalArgumentException().isThrownBy { pinned.evaluate(at.minusNanos(1), listOf(input)) }

            val rollbackEvidence = CountShadowReplay.evidence(candidate, baseline, cases)
            val rollback = epoch(rollbackEvidence).copy(number = 2)
            val next = verify(rollback, baseline, rollbackEvidence)
            assertThat(next.evaluate(at, listOf(input)).pack).isEqualTo(baseline.reference)
            assertThat(pinned.evaluate(at, listOf(input))).isEqualTo(evaluated)
        }
    }

    @Test
    fun `approval and publisher trust are both checked against the exact shadow contents`() {
        val (baseline, candidate) = fixtures(PackDomain.FRAUD)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        val signature = sign(epoch)
        val changedCase = cases.first().copy(observations = listOf(input.copy(value = 9)))
        val stale = CountShadowReplay.evidence(baseline, candidate, listOf(changedCase))
        assertThat(stale.digest).isNotEqualTo(replay.digest)
        assertThatIllegalArgumentException().isThrownBy { verify(epoch, candidate, stale, signature) }
        assertThatIllegalArgumentException().isThrownBy { verify(epoch, baseline, replay, signature) }
        assertThatIllegalArgumentException().isThrownBy { verify(epoch.copy(number = 2), candidate, replay, signature) }
        assertThatIllegalArgumentException().isThrownBy { verify(epoch, candidate, replay, ByteArray(64)) }
        assertThatIllegalArgumentException().isThrownBy { verify(epoch, candidate, replay, ByteArray(1)) }
        assertThatIllegalArgumentException().isThrownBy { epoch.copy(signerKeyId = "invalid?publisher") }
        val unknownPublisher = epoch.copy(signerKeyId = "unknown")
        assertThatIllegalArgumentException().isThrownBy { verify(unknownPublisher, candidate, replay) }
        assertThatIllegalArgumentException().isThrownBy {
            PinnedCountShadowEpoch.verify(epoch, signature, candidate, replay, keys(), at) { _, _ -> false }
        }
        assertThatThrownBy { verify(epoch.copy(approvedBy = maker), candidate, replay) }
            .isInstanceOf(MakerCheckerViolation::class.java)
        val forged = epoch.copy(proposalId = UUID.randomUUID())
        assertThatIllegalArgumentException().isThrownBy {
            PinnedCountShadowEpoch.verify(forged, sign(forged), candidate, replay, keys(), at) { proposal, domain ->
                proposal.proposalId == epoch.proposalId && proposal.replay == replay && domain == candidate.domain
            }
        }
    }

    @Test
    fun `a dual-signed epoch verifies and a legacy Ed25519-only epoch still verifies`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        val mlDsa = signMlDsa(epoch)
        assertThat(mlDsa).hasSize(4627)
        val dual = verifyDual(epoch, candidate, replay, mlDsa)
        assertThat(dual.mlDsaVerified).isTrue()
        assertThat(dual.evaluate(at, listOf(input)).epoch).isEqualTo(1)
        val legacy = verify(epoch, candidate, replay)
        assertThat(legacy.mlDsaVerified).isFalse()
        assertThat(legacy.evaluate(at, listOf(input)).epoch).isEqualTo(1)
        // Verifiers that know ML-DSA keys still accept an envelope that carries only Ed25519 (D3 step 1).
        assertThat(verifyDual(epoch, candidate, replay, null).mlDsaVerified).isFalse()
        val encoded = Base64.getEncoder().encodeToString(mlDsa)
        val envelope = SignedCountShadowEpoch(epoch, Base64.getEncoder().encodeToString(sign(epoch)), encoded)
        assertThat(envelope.mlDsaSignatureBytes()).isEqualTo(mlDsa)
        assertThat(envelope.copy(mlDsaSignature = null).digest).isNotEqualTo(envelope.digest)
        assertThatIllegalArgumentException().isThrownBy { envelope.copy(mlDsaSignature = encoded.dropLast(4) + "!!!!") }
            .withMessage("invalid encoded shadow publisher ML-DSA signature")
        assertThatIllegalArgumentException().isThrownBy { envelope.copy(mlDsaSignature = "AAAA") }
            .withMessage("invalid encoded shadow publisher ML-DSA signature")
    }

    @Test
    fun `the legacy v1 envelope digest is pinned byte for byte`() {
        val fixed = CountShadowEpoch(
            7,
            at,
            KEY_ID,
            UUID(1, 2),
            UUID(3, 4),
            at.minusSeconds(2),
            UUID(5, 6),
            at.minusSeconds(1),
            CountShadowReplayEvidence(
                PackRef("fixture-aml", 1, "a".repeat(64)),
                PackRef("fixture-aml", 2, "b".repeat(64)),
                "c".repeat(64),
                2,
                1,
            ),
        )
        val legacy = SignedCountShadowEpoch(fixed, Base64.getEncoder().encodeToString(ByteArray(64) { it.toByte() }))
        assertThat(legacy.digest).isEqualTo(LEGACY_V1_DIGEST)
    }

    @Test
    fun `an old reader cannot silently accept a dual envelope`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        val dual = SignedCountShadowEpoch(
            epoch,
            Base64.getEncoder().encodeToString(sign(epoch)),
            Base64.getEncoder().encodeToString(signMlDsa(epoch)),
        )
        val dualJson = ObjectMapper().createObjectNode()
            .put("signature", dual.signature)
            .put("mlDsaSignature", dual.mlDsaSignature)
        val oldReaderEnvelope = SignedCountShadowEpoch(epoch, dualJson["signature"].asText())
        assertThat(oldReaderEnvelope.mlDsaSignature).isNull()
        assertThat(oldReaderEnvelope.digest).isNotEqualTo(dual.digest)
    }

    @Test
    fun `a present but invalid ML-DSA half is rejected even when Ed25519 is valid`() {
        val (baseline, candidate) = fixtures(PackDomain.FRAUD)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        val good = signMlDsa(epoch)
        val tampered = good.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val otherKey = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair()
        val bad = listOf(
            tampered,
            signMlDsa(epoch, otherKey.private),
            signMlDsa(epoch.copy(number = 2)),
            ByteArray(4627),
            good.copyOf(100),
        )
        for (signature in bad) {
            assertThatIllegalArgumentException().isThrownBy { verifyDual(epoch, candidate, replay, signature) }
                .withMessage("invalid shadow epoch ML-DSA signature")
        }
        // Present with no trusted ML-DSA key for the signer fails closed rather than being skipped.
        assertThatIllegalArgumentException().isThrownBy { verifyDual(epoch, candidate, replay, good, emptyMap()) }
            .withMessage("unknown shadow ML-DSA signer key")
        // The ML-DSA half never rescues an invalid Ed25519 half.
        assertThatIllegalArgumentException().isThrownBy {
            PinnedCountShadowEpoch.verify(
                epoch,
                ByteArray(64),
                candidate,
                replay,
                keys(),
                at,
                good,
                mapOf(KEY_ID to pqSigner.public),
            ) { _, _ -> true }
        }.withMessage("invalid shadow epoch signature")
    }

    @Test
    fun `a stripped ML-DSA half passes only until the signer is marked as requiring it`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        val stripped = verifyDual(epoch, candidate, replay, null)
        assertThat(stripped.mlDsaVerified).isFalse()
        assertThatIllegalArgumentException().isThrownBy {
            verifyDual(epoch, candidate, replay, null, required = true)
        }.withMessage("shadow epoch requires its ML-DSA signature")
        assertThat(verifyDual(epoch, candidate, replay, signMlDsa(epoch), required = true).mlDsaVerified).isTrue()
    }

    @Test
    fun `a missing ML-DSA half warns exactly once only when that signer has a trusted key`() {
        val (_, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(candidate, candidate, cases)
        val epoch = epoch(replay)
        val records = mutableListOf<LogRecord>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += record
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        val logger = Logger.getLogger(PinnedCountShadowEpoch::class.java.name)
        logger.addHandler(handler)
        try {
            verifyDual(epoch, candidate, replay, null)
            verifyDual(epoch, candidate, replay, null, emptyMap())
            verifyDual(epoch, candidate, replay, signMlDsa(epoch))
        } finally {
            logger.removeHandler(handler)
        }
        assertThat(records).singleElement().satisfies({
            assertThat(it.level).isEqualTo(java.util.logging.Level.WARNING)
            assertThat(it.message).contains("has no ML-DSA signature although one is trusted")
        })
    }

    @Test
    fun `legacy and dual JVM ABI descriptors from the previous release remain invocable`() {
        val constructor = SignedCountShadowEpoch::class.java.getDeclaredConstructor(
            CountShadowEpoch::class.java,
            String::class.java,
        )
        val copy = SignedCountShadowEpoch::class.java.getDeclaredMethod(
            "copy",
            CountShadowEpoch::class.java,
            String::class.java,
        )
        val copyDefault = SignedCountShadowEpoch::class.java.getDeclaredMethod(
            "copy\$default",
            SignedCountShadowEpoch::class.java,
            CountShadowEpoch::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        val verify = PinnedCountShadowEpoch.Companion::class.java.getDeclaredMethod(
            "verify",
            CountShadowEpoch::class.java,
            ByteArray::class.java,
            CompiledCountPack::class.java,
            CountShadowReplayEvidence::class.java,
            Map::class.java,
            Instant::class.java,
            Function2::class.java,
        )
        assertThat(Modifier.isPublic(constructor.modifiers)).isTrue()
        assertThat(Modifier.isPublic(copy.modifiers)).isTrue()
        assertThat(Modifier.isStatic(copyDefault.modifiers)).isTrue()
        assertThat(Modifier.isPublic(verify.modifiers)).isTrue()

        val (_, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(candidate, candidate, cases)
        val epoch = epoch(replay)
        val legacy = constructor.newInstance(epoch, Base64.getEncoder().encodeToString(sign(epoch)))
        assertThat(copy.invoke(legacy, epoch, legacy.signature)).isEqualTo(legacy)
        assertThat(copyDefault.invoke(null, legacy, epoch, legacy.signature, 3, null)).isEqualTo(legacy)
        assertThat(
            verify.invoke(
                PinnedCountShadowEpoch.Companion,
                epoch,
                sign(epoch),
                candidate,
                replay,
                keys(),
                at,
                { approved: CountShadowEpoch, domain: PackDomain -> approved == epoch && domain == PackDomain.AML },
            ),
        ).isInstanceOf(PinnedCountShadowEpoch::class.java)
    }

    @Test
    fun `only ML-DSA-87 keys are accepted so a mis-provisioned parameter set fails`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        val epoch = epoch(replay)
        for (set in listOf("ML-DSA-44", "ML-DSA-65")) {
            val weaker = KeyPairGenerator.getInstance(set).generateKeyPair()
            val signature = Signature.getInstance(set).run {
                initSign(weaker.private)
                update(epoch.signingInput())
                sign()
            }
            val message = "shadow ML-DSA key '$KEY_ID' must be ML-DSA-87"
            assertThatIllegalArgumentException().isThrownBy {
                verifyDual(epoch, candidate, replay, signature, mapOf(KEY_ID to weaker.public))
            }.withMessage(message)
            // Even a legacy Ed25519-only envelope refuses to load a mis-provisioned map.
            assertThatIllegalArgumentException().isThrownBy {
                verifyDual(epoch, candidate, replay, null, mapOf(KEY_ID to weaker.public))
            }.withMessage(message)
            assertThatIllegalArgumentException().isThrownBy {
                PinnedCountShadowEpoch.requireMlDsa87Keys(mapOf(KEY_ID to weaker.public))
            }.withMessage(message)
        }
        assertThat(PinnedCountShadowEpoch.requireMlDsa87Keys(mapOf(KEY_ID to pqSigner.public))).hasSize(1)
    }

    @Test
    fun `the ledger publishes and pins a dual envelope and refuses a forged half or an empty key map`() = immediate {
        val domain = PackDomain.AML
        val (baseline, candidate) = fixtures(domain)
        val publishAt = at.minusMillis(500)
        val epoch = epoch(CountShadowReplay.evidence(baseline, candidate, cases))
        val dual = signed(epoch, signMlDsa(epoch))
        val store = MemoryEpochStore()
        val ledger = CountShadowEpochLedger(store, trusted(baseline, candidate, dual, mlDsa = true))
        assertThat(ledger.publish(domain, dual, null, publishAt)).isEqualTo(CountShadowAppendOutcome.APPENDED)
        assertThat(requireNotNull(ledger.pin(domain, at)).mlDsaVerified).isTrue()

        val forged = signed(epoch, signMlDsa(epoch.copy(number = 2)))
        assertThatIllegalArgumentException().isThrownBy {
            immediate {
                CountShadowEpochLedger(
                    MemoryEpochStore(),
                    trusted(baseline, candidate, forged, mlDsa = true),
                ).publish(domain, forged, null, publishAt)
            }
        }.withMessage("invalid shadow epoch ML-DSA signature")
        // A replica with no ML-DSA keys fails closed on a dual row instead of pinning it.
        assertThatIllegalArgumentException().isThrownBy {
            immediate { CountShadowEpochLedger(store, trusted(baseline, candidate, dual)).pin(domain, at) }
        }.withMessage("unknown shadow ML-DSA signer key")
        // Once the signer is marked as requiring ML-DSA, a stripped legacy row stops pinning.
        val legacy = signed(epoch)
        val required =
            CountShadowEpochLedger(
                MemoryEpochStore(),
                trusted(baseline, candidate, legacy, mlDsa = true, required = true),
            )
        assertThatIllegalArgumentException().isThrownBy {
            immediate { required.publish(domain, legacy, null, publishAt) }
        }.withMessage("shadow epoch requires its ML-DSA signature")
        Unit
    }

    @Test
    fun `fresh-key dual cutover requires only the new signer and preserves classical history`() = immediate {
        val domain = PackDomain.AML
        val (baseline, candidate) = fixtures(domain)
        val legacyEpoch = epoch(CountShadowReplay.evidence(baseline, candidate, cases))
        val legacy = signed(legacyEpoch)
        val freshClassical = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val freshPq = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair()
        val freshKeyId = "synthetic-publisher-v2"
        val freshEpoch = epoch(CountShadowReplay.evidence(candidate, baseline, cases)).copy(
            number = 2,
            effectiveAt = at.plusSeconds(1),
            signerKeyId = freshKeyId,
        )
        val classical = Signature.getInstance("Ed25519").run {
            initSign(freshClassical.private)
            update(freshEpoch.signingInput())
            sign()
        }
        val pq = Signature.getInstance("ML-DSA-87").run {
            initSign(freshPq.private)
            update(freshEpoch.signingInput())
            sign()
        }
        val dual = SignedCountShadowEpoch(
            freshEpoch,
            Base64.getEncoder().encodeToString(classical),
            Base64.getEncoder().encodeToString(pq),
        )
        val trust = object : CountShadowTrust {
            override fun keys() = mapOf(KEY_ID to signer.public, freshKeyId to freshClassical.public)
            override fun mlDsaKeys() = mapOf(freshKeyId to freshPq.public)
            override fun requiresMlDsa(keyId: String) = keyId == freshKeyId
            override suspend fun compiledPack(domain: PackDomain, reference: PackRef) =
                listOf(baseline, candidate).singleOrNull { it.domain == domain && it.reference == reference }
            override suspend fun approvedReplay(epoch: CountShadowEpoch, domain: PackDomain) =
                listOf(legacyEpoch, freshEpoch).singleOrNull { it == epoch && domain == PackDomain.AML }?.replay
        }
        val ledger = CountShadowEpochLedger(MemoryEpochStore(), trust)
        val publishAt = at.minusMillis(500)
        assertThat(ledger.publish(domain, legacy, null, publishAt)).isEqualTo(CountShadowAppendOutcome.APPENDED)
        assertThat(ledger.publish(domain, dual, 1, publishAt)).isEqualTo(CountShadowAppendOutcome.APPENDED)
        assertThat(requireNotNull(ledger.pin(domain, at)).mlDsaVerified).isFalse()
        assertThat(requireNotNull(ledger.pin(domain, at.plusSeconds(1))).mlDsaVerified).isTrue()
        Unit
    }

    @Test
    fun `an empty evaluation or an epoch predating review cannot be pinned even when signed`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val missing = CountShadowReplay.evidence(baseline, candidate, listOf(cases.last()))
        assertThat(missing.evaluatedCases).isZero()
        assertThatIllegalArgumentException().isThrownBy { verify(epoch(missing), candidate, missing) }
        val replay = CountShadowReplay.evidence(baseline, candidate, cases)
        assertThatIllegalArgumentException().isThrownBy { replay.copy(evaluatedCases = CountPackReplay.MAX_CASES + 1) }
        val approved = epoch(replay)
        for (invalid in listOf(approved.copy(number = 0), approved.copy(approvedAt = at.plusSeconds(1)))) {
            assertThatIllegalArgumentException().isThrownBy { verify(invalid, candidate, replay) }
        }
    }

    @Test
    fun `oversized replay inputs cannot be approved using a digest of their prefix`() {
        val (baseline, candidate) = fixtures(PackDomain.AML)
        val oversized = CountReplayCase("oversized", at, List(CompiledCountPack.MAX_RULES + 1) { input })
        assertThatIllegalArgumentException().isThrownBy {
            CountShadowReplay.evidence(baseline, candidate, cases + oversized)
        }
        val result = candidate.evaluate(candidate.reference, at, oversized.observations)
        assertThat(result).isEqualTo(CountEvaluation.Incomplete(CountEvaluationFailure.INVALID_INPUT))
    }

    @Test
    fun `the existing DecisionRecord preserves exact shadow pins for both outcomes and domains`() {
        for (domain in PackDomain.entries) {
            val (baseline, candidate) = fixtures(domain)
            val replay = CountShadowReplay.evidence(baseline, candidate, cases)
            val pinned = verify(epoch(replay), candidate, replay)
            val evaluated = DecisionRecord.fromMap(
                pinned.decisionRecord(UUID.randomUUID(), "synthetic-subject", at, listOf(input), atomic = true),
            )
            val incomplete = DecisionRecord.fromMap(
                pinned.decisionRecord(UUID.randomUUID(), "synthetic-subject", at, emptyList(), atomic = false),
            )
            assertThat(evaluated.decisionClass).isEqualTo(DecisionClass.SHADOW)
            assertThat(evaluated.engine.id).isEqualTo(candidate.reference.id)
            assertThat(evaluated.engine.version).isEqualTo(candidate.reference.revision.toString())
            assertThat(evaluated.atomic).isTrue()
            assertThat(incomplete.atomic).isFalse()
            val first = evaluated.outcome as DecisionOutcome.Shadow
            val second = incomplete.outcome as DecisionOutcome.Shadow
            assertThat(first.result).isEqualTo(DecisionOutcome.Shadow.Result.EVALUATED)
            assertThat(second.result).isEqualTo(DecisionOutcome.Shadow.Result.INCOMPLETE)
            assertThat(first.artifactHash.hex).isEqualTo(candidate.reference.contentHash)
            assertThat(first.approvedEvidenceHash.hex).isEqualTo(replay.digest)
            assertThat(first.epoch).isEqualTo(1)
            assertThat(first.outputHash).isNotEqualTo(second.outputHash)
            assertThat(evaluated.inputDigest).isNotEqualTo(incomplete.inputDigest)
            val oversized = List(CompiledCountPack.MAX_RULES + 1) { input }
            assertThatIllegalArgumentException().isThrownBy {
                pinned.decisionRecord(UUID.randomUUID(), "synthetic-subject", at, oversized, atomic = false)
            }
        }
    }

    @Test
    fun `durable ledger schedules both domains independently and replays after a rollback`() = immediate {
        for (domain in PackDomain.entries) {
            val (baseline, candidate) = fixtures(domain)
            val publishAt = at.minusMillis(500)
            val first = signed(epoch(CountShadowReplay.evidence(baseline, candidate, cases)))
            val rollback = signed(
                epoch(CountShadowReplay.evidence(candidate, baseline, cases)).copy(
                    number = 2,
                    effectiveAt = at.plusSeconds(2),
                ),
            )
            val store = MemoryEpochStore()
            val trust = trusted(baseline, candidate, first, rollback)
            val writer = CountShadowEpochLedger(store, trust)
            val secondReplica = CountShadowEpochLedger(store, trust)
            assertThat(writer.publish(domain, first, null, publishAt)).isEqualTo(CountShadowAppendOutcome.APPENDED)
            assertThat(secondReplica.pin(domain, publishAt)).isNull()
            assertThat(writer.publish(domain, rollback, null, publishAt)).isEqualTo(CountShadowAppendOutcome.CONFLICT)
            assertThat(writer.publish(domain, rollback, 1, publishAt)).isEqualTo(CountShadowAppendOutcome.APPENDED)
            val firstPin = requireNotNull(secondReplica.pin(domain, at))
            assertThat(firstPin.evaluate(at, listOf(input)).pack).isEqualTo(candidate.reference)
            val rolledBack = requireNotNull(secondReplica.pin(domain, at.plusSeconds(2)))
            assertThat(rolledBack.evaluate(at.plusSeconds(2), listOf(input)).pack).isEqualTo(baseline.reference)
            assertThat(firstPin.evaluate(at, listOf(input)).epoch).isEqualTo(1)
            assertThat(
                writer.publish(domain, first, null, at.plusSeconds(3)),
            ).isEqualTo(CountShadowAppendOutcome.REPLAYED)
            val conflicting = signed(first.epoch.copy(proposalId = UUID.randomUUID()))
            assertThat(writer.publish(domain, conflicting, null, at)).isEqualTo(CountShadowAppendOutcome.CONFLICT)
            assertThat(first.digest).isNotEqualTo(conflicting.digest)
        }
        Unit
    }

    @Test
    fun `durable publish refuses unapproved backdated skipped and unrelated snapshots`() {
        val domain = PackDomain.FRAUD
        val (baseline, candidate) = fixtures(domain)
        val publishAt = at.minusMillis(500)
        val first = signed(epoch(CountShadowReplay.evidence(baseline, candidate, cases)))
        val badNext =
            signed(first.epoch.copy(number = 2, effectiveAt = at.plusSeconds(1), proposalId = UUID.randomUUID()))
        val skipped = signed(first.epoch.copy(number = 4, proposalId = UUID.randomUUID()))
        val store = MemoryEpochStore()
        val writer = CountShadowEpochLedger(store, trusted(baseline, candidate, first, badNext, skipped))
        val unapproved = signed(first.epoch.copy(proposalId = UUID.randomUUID()))
        for (attempt in listOf(unapproved to publishAt, first to at.plusMillis(1), skipped to publishAt)) {
            assertThatIllegalArgumentException().isThrownBy {
                immediate { writer.publish(domain, attempt.first, null, attempt.second) }
            }
        }
        immediate { writer.publish(domain, first, null, publishAt) }
        assertThatIllegalArgumentException().isThrownBy { immediate { writer.publish(domain, badNext, 1, publishAt) } }
        assertThatIllegalArgumentException().isThrownBy {
            immediate { CountShadowEpochLedger(store, trusted(baseline, candidate)).pin(domain, at) }
        }
        assertThatIllegalArgumentException().isThrownBy { SignedCountShadowEpoch(first.epoch, "broken") }
        assertThatIllegalArgumentException().isThrownBy {
            val raw = Base64.getEncoder().encodeToString(ByteArray(64))
            SignedCountShadowEpoch(first.epoch, raw.dropLast(3) + "B==")
        }
        assertThatIllegalArgumentException().isThrownBy { RecordedCountShadowEpoch(domain, 1, first, publishAt) }
        assertThatIllegalArgumentException().isThrownBy {
            RecordedCountShadowEpoch(domain, null, first, at.plusMillis(1))
        }
    }

    private fun signed(epoch: CountShadowEpoch, mlDsa: ByteArray? = null) = SignedCountShadowEpoch(
        epoch,
        Base64.getEncoder().encodeToString(sign(epoch)),
        mlDsa?.let { Base64.getEncoder().encodeToString(it) },
    )

    private fun trusted(
        baseline: CompiledCountPack,
        candidate: CompiledCountPack,
        vararg approved: SignedCountShadowEpoch,
        mlDsa: Boolean = false,
        required: Boolean = false,
    ): CountShadowTrust = object : CountShadowTrust {
        override fun keys() = this@CountShadowEpochTest.keys()

        override fun mlDsaKeys() = if (mlDsa) mapOf(KEY_ID to pqSigner.public) else emptyMap()

        override fun requiresMlDsa(keyId: String) = required

        override suspend fun compiledPack(domain: PackDomain, reference: PackRef) =
            listOf(baseline, candidate).singleOrNull { it.domain == domain && it.reference == reference }

        override suspend fun approvedReplay(epoch: CountShadowEpoch, domain: PackDomain) =
            approved.singleOrNull { it.epoch == epoch && candidate.domain == domain }?.epoch?.replay
    }

    private fun <T> immediate(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(value: Result<T>) {
                result = value
            }
        })
        return requireNotNull(result).getOrThrow()
    }

    private class MemoryEpochStore : CountShadowEpochStore {
        private val history = mutableListOf<RecordedCountShadowEpoch>()

        override suspend fun latest(domain: PackDomain) = history.lastOrNull { it.domain == domain }

        override suspend fun recorded(domain: PackDomain, number: Long) =
            history.singleOrNull { it.domain == domain && it.envelope.epoch.number == number }

        override suspend fun effectiveAt(domain: PackDomain, at: Instant) =
            history.lastOrNull { it.domain == domain && it.envelope.epoch.effectiveAt <= at }

        override suspend fun append(record: RecordedCountShadowEpoch): CountShadowAppendOutcome {
            history += record
            return CountShadowAppendOutcome.APPENDED
        }
    }

    private fun fixtures(domain: PackDomain): Pair<CompiledCountPack, CompiledCountPack> {
        val aml = domain == PackDomain.AML
        val file = if (aml) "aml-count-source.json" else "fraud-count-pack.canonical.json"
        val reasons = FincrimeVocabularyJson.compile(fixture("${domain.name.lowercase()}-reasons-source.json"))
        val scale = if (aml) FincrimeVocabularyJson.compile(fixture("aml-severity-source.json")) else null
        val source = fixture(file)
        val variant = ObjectMapper().readTree(source) as ObjectNode
        variant.put("revision", 2)
        (variant["rules"][0] as ObjectNode).put("minimum", "11")
        val baseline = CountPackJson.compile(source, reasons, scale)
        val candidate = CountPackJson.compile(variant.toString(), reasons, scale)
        return baseline to candidate
    }

    private fun fixture(name: String) = requireNotNull(javaClass.getResource("/fincrime/$name")).readText()

    private fun epoch(replay: CountShadowReplayEvidence) = CountShadowEpoch(
        1, at, KEY_ID, UUID.randomUUID(), maker, at.minusSeconds(2), reviewer, at.minusSeconds(1), replay,
    )

    private fun verify(
        epoch: CountShadowEpoch,
        candidate: CompiledCountPack,
        replay: CountShadowReplayEvidence,
        signature: ByteArray = sign(epoch),
    ) = PinnedCountShadowEpoch.verify(epoch, signature, candidate, replay, keys(), at) { approval, domain ->
        approval.approvedBy == reviewer && approval.replay == replay && domain == candidate.domain
    }

    private fun keys() = mapOf(KEY_ID to signer.public)

    private val pqSigner = KeyPairGenerator.getInstance("ML-DSA-87").generateKeyPair()

    private fun signMlDsa(epoch: CountShadowEpoch, key: PrivateKey = pqSigner.private): ByteArray =
        Signature.getInstance("ML-DSA-87").run {
            initSign(key)
            update(epoch.signingInput())
            sign()
        }

    private fun verifyDual(
        epoch: CountShadowEpoch,
        candidate: CompiledCountPack,
        replay: CountShadowReplayEvidence,
        mlDsa: ByteArray?,
        pqKeys: Map<String, PublicKey> = mapOf(KEY_ID to pqSigner.public),
        required: Boolean = false,
    ) = PinnedCountShadowEpoch.verify(
        epoch,
        sign(epoch),
        candidate,
        replay,
        keys(),
        at,
        mlDsa,
        pqKeys,
        required,
    ) { approval, domain -> approval.approvedBy == reviewer && approval.replay == replay && domain == candidate.domain }

    private fun sign(epoch: CountShadowEpoch): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(signer.private)
        update(epoch.signingInput())
        sign()
    }

    private companion object {
        const val KEY_ID = "synthetic-publisher"
        const val LEGACY_V1_DIGEST = "edbea385c1a10204a6f65824f39e54526989733225bb89f00d1df725860bcfdf"
    }
}
