// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.application

import com.openbank.audit.application.port.out.AnchorPq
import com.openbank.audit.application.port.out.AnchorSignature
import com.openbank.audit.application.port.out.MlDsaAnchorSigner
import com.openbank.audit.application.port.out.MlDsaAnchorTrust
import com.openbank.audit.domain.model.AuditAnchor
import com.openbank.audit.infrastructure.persistence.AuditAnchorRepository
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.audit.infrastructure.persistence.ChainHead
import com.openbank.audit.infrastructure.persistence.ChainVerification
import com.openbank.audit.infrastructure.signing.LocalHmacAnchorSigner
import com.openbank.audit.infrastructure.signing.LocalMlDsaAnchorSigner
import com.openbank.libs.observability.DomainMetrics
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/**
 * ADR-0403 D5 for audit anchors: the ML-DSA-87 half is additive, verified before it is persisted,
 * and required by KEY marker. Every sabotage below must be rejected; each guard in
 * [AuditAnchorService] was disabled once and the matching test seen to fail.
 */
class AuditAnchorMlDsaTest {

    private val auditRepo = mockk<AuditRepository>()
    private val anchorRepo = mockk<AuditAnchorRepository>()
    private val classical = LocalHmacAnchorSigner("test-key")
    private val mlDsa = LocalMlDsaAnchorSigner()
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val entryId: UUID = UUID.randomUUID()
    private val head = "c".repeat(64)

    private fun service(
        pq: AnchorPq,
        signingRequired: Boolean = true,
        clock: Clock = Clock.fixed(now, ZoneOffset.UTC),
    ) = AuditAnchorService(
        auditRepo = auditRepo,
        anchorRepo = anchorRepo,
        signer = classical,
        clock = clock,
        enabled = true,
        signingRequired = signingRequired,
        domainMetrics = mockk<DomainMetrics>(),
        pq = pq,
    )

    private val dual = AnchorPq(mlDsa, mlDsa, setOf(classical.keyId))

    /** Verification-side config after cutover: no active ML-DSA signer needed to JUDGE anchors. */
    private val verifierAfterCutover = AnchorPq(null, mlDsa, setOf(classical.keyId))

    /** Before cutover: the ML-DSA key is trusted, but no classical key is marked dual-required yet. */
    private val verifierBeforeCutover = AnchorPq(null, mlDsa, emptySet())

    private suspend fun capture(pq: AnchorPq, signingRequired: Boolean = true): AuditAnchor {
        coEvery { auditRepo.chainHead() } returns ChainHead(entryId, head, 7)
        coEvery { auditRepo.verifyChain() } returns ChainVerification(true, 7, 7, 0)
        val saved = slot<AuditAnchor>()
        coEvery { anchorRepo.save(capture(saved)) } returns Unit
        service(pq, signingRequired).captureAnchor()
        return saved.captured
    }

    private suspend fun verdict(anchor: AuditAnchor, pq: AnchorPq) = run {
        coEvery { anchorRepo.all() } returns listOf(anchor)
        coEvery { auditRepo.recordHashOf(entryId) } returns head
        service(pq).verifyAnchors()
    }

    private fun flipByte(b64: String): String {
        val raw = Base64.getDecoder().decode(b64)
        raw[raw.size / 2] = (raw[raw.size / 2].toInt() xor 0x01).toByte()
        return Base64.getEncoder().encodeToString(raw)
    }

    @Test
    fun `dual emission carries a 4627-byte ML-DSA-87 signature over the same digest bytes, and verifies`(): Unit =
        runBlocking {
            val a = capture(dual)

            assertThat(a.mlDsaKeyId).isEqualTo(mlDsa.keyId).isNotEqualTo(a.keyId)
            assertThat(Base64.getDecoder().decode(a.mlDsaSignature)).hasSize(MlDsa87.SIGNATURE_BYTES)
            assertThat(
                MlDsa87.verifies(
                    mlDsa.publicKeyDer(mlDsa.keyId)!!,
                    a.anchorDigest.toByteArray(Charsets.UTF_8),
                    a.mlDsaSignature!!,
                ),
            ).isTrue()
            val result = verdict(a, verifierAfterCutover)
            assertThat(result.status).isEqualTo("INTACT")
            assertThat(result.verifiedCount).isEqualTo(1)
        }

    @Test
    fun `with the switch off the anchor is byte-for-byte the legacy anchor`(): Unit = runBlocking {
        val a = capture(AnchorPq.CLASSICAL)

        val legacyDigest = AuditAnchor.digest(entryId, head, 7, "INTACT", now)
        assertThat(a).isEqualTo(
            AuditAnchor(
                lastEntryId = entryId,
                lastRecordHash = head,
                chainedCount = 7,
                chainStatus = "INTACT",
                anchorDigest = legacyDigest,
                signature = classical.sign(legacyDigest.toByteArray(Charsets.UTF_8)).value,
                keyId = classical.keyId,
                signedAt = now,
            ),
        )
        assertThat(a.mlDsaSignature).isNull()
        assertThat(a.mlDsaKeyId).isNull()
        // An existing classical-only anchor keeps verifying unchanged under the new verifier.
        assertThat(verdict(a, verifierBeforeCutover).status).isEqualTo("INTACT")
    }

    @Test
    fun `a flipped byte in the ML-DSA half is BROKEN even though the classical half is valid`(): Unit = runBlocking {
        val a = capture(dual)
        val result = verdict(a.copy(mlDsaSignature = flipByte(a.mlDsaSignature!!)), verifierAfterCutover)

        assertThat(result.status).isEqualTo("BROKEN")
        assertThat(result.firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `stripping the ML-DSA half under a dual-required key is BROKEN`(): Unit = runBlocking {
        val a = capture(dual)
        val result = verdict(a.copy(mlDsaSignature = null, mlDsaKeyId = null), verifierAfterCutover)

        assertThat(result.status).isEqualTo("BROKEN")
        assertThat(result.firstBroken?.mlDsaMissing).isTrue()
    }

    @Test
    fun `stripping only one field of the pair is BROKEN`(): Unit = runBlocking {
        val a = capture(dual)
        assertThat(verdict(a.copy(mlDsaKeyId = null), verifierAfterCutover).firstBroken?.mlDsaInvalid).isTrue()
        assertThat(verdict(a.copy(mlDsaSignature = null), verifierAfterCutover).firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `a backdated classical-only anchor under a dual-required key is still BROKEN - no timestamp downgrade`(): Unit =
        runBlocking {
            val old = now.minusSeconds(365L * 24 * 3600)
            coEvery { auditRepo.chainHead() } returns ChainHead(entryId, head, 7)
            coEvery { auditRepo.verifyChain() } returns ChainVerification(true, 7, 7, 0)
            val saved = slot<AuditAnchor>()
            coEvery { anchorRepo.save(capture(saved)) } returns Unit
            service(AnchorPq.CLASSICAL, clock = Clock.fixed(old, ZoneOffset.UTC)).captureAnchor()

            val result = verdict(saved.captured, verifierAfterCutover)

            assertThat(result.status).isEqualTo("BROKEN")
            assertThat(result.firstBroken?.mlDsaMissing).isTrue()
        }

    @Test
    fun `a signature from another ML-DSA key under the trusted key id is BROKEN`(): Unit = runBlocking {
        val a = capture(dual)
        val forged = LocalMlDsaAnchorSigner().sign(a.anchorDigest.toByteArray(Charsets.UTF_8)).value

        assertThat(verdict(a.copy(mlDsaSignature = forged), verifierAfterCutover).firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `an ML-DSA key id the runtime does not trust is BROKEN, not merely unverifiable`(): Unit = runBlocking {
        val attacker = LocalMlDsaAnchorSigner()
        val a = capture(dual)
        val signed = attacker.sign(a.anchorDigest.toByteArray(Charsets.UTF_8))

        val result = verdict(a.copy(mlDsaSignature = signed.value, mlDsaKeyId = signed.keyId), verifierAfterCutover)

        assertThat(result.firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `a truncated ML-DSA signature is BROKEN`(): Unit = runBlocking {
        val a = capture(dual)
        val raw = Base64.getDecoder().decode(a.mlDsaSignature)
        val truncated = Base64.getEncoder().encodeToString(raw.copyOf(raw.size - 1))

        assertThat(verdict(a.copy(mlDsaSignature = truncated), verifierAfterCutover).firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `an ML-DSA key id equal to the classical key id is BROKEN`(): Unit = runBlocking {
        val a = capture(dual)

        assertThat(verdict(a.copy(mlDsaKeyId = a.keyId), verifierAfterCutover).firstBroken?.mlDsaInvalid).isTrue()
    }

    @Test
    fun `a classical-only anchor under an unmarked key verifies - accepted before cutover`(): Unit = runBlocking {
        val a = capture(AnchorPq.CLASSICAL)
        assertThat(verdict(a, AnchorPq(null, mlDsa, setOf("some-other-fresh-key"))).status).isEqualTo("INTACT")
    }

    @Test
    fun `an ML-DSA signature that does not self-verify is never persisted`(): Unit = runBlocking {
        val bad = object : MlDsaAnchorSigner {
            override val keyId = mlDsa.keyId
            override fun sign(input: ByteArray): AnchorSignature =
                mlDsa.sign(input).let { it.copy(value = flipByte(it.value)) }
        }
        coEvery { auditRepo.chainHead() } returns ChainHead(entryId, head, 7)
        coEvery { auditRepo.verifyChain() } returns ChainVerification(true, 7, 7, 0)

        assertThatThrownBy { runBlocking { service(AnchorPq(bad, mlDsa, setOf(classical.keyId))).captureAnchor() } }
            .hasMessageContaining("signature_mismatch")
        coVerify(exactly = 0) { anchorRepo.save(any()) }
    }

    @Test
    fun `an ML-DSA key the verifier does not trust is never persisted either`(): Unit = runBlocking {
        coEvery { auditRepo.chainHead() } returns ChainHead(entryId, head, 7)
        coEvery { auditRepo.verifyChain() } returns ChainVerification(true, 7, 7, 0)

        assertThatThrownBy {
            runBlocking { service(AnchorPq(mlDsa, MlDsaAnchorTrust.NONE, setOf(classical.keyId))).captureAnchor() }
        }.hasMessageContaining("not a trusted")
        coVerify(exactly = 0) { anchorRepo.save(any()) }
    }

    @Test
    fun `when signing is optional a failed ML-DSA half stores an UNSIGNED anchor, never a classical-only one`(): Unit =
        runBlocking {
            val bad = object : MlDsaAnchorSigner {
                override val keyId = mlDsa.keyId
                override fun sign(input: ByteArray): AnchorSignature = error("kms down")
            }
            val a = capture(AnchorPq(bad, mlDsa, setOf(classical.keyId)), signingRequired = false)

            assertThat(a.signature).isNull()
            assertThat(a.mlDsaSignature).isNull()
        }

    private suspend fun captureAt(pq: AnchorPq, count: Long): AuditAnchor {
        coEvery { auditRepo.chainHead() } returns ChainHead(entryId, head, count)
        coEvery { auditRepo.verifyChain() } returns ChainVerification(true, count, count, 0)
        val saved = slot<AuditAnchor>()
        coEvery { anchorRepo.save(capture(saved)) } returns Unit
        service(pq).captureAnchor()
        return saved.captured
    }

    private suspend fun verdicts(anchors: List<AuditAnchor>, pq: AnchorPq) = run {
        coEvery { anchorRepo.all() } returns anchors
        coEvery { auditRepo.recordHashOf(entryId) } returns head
        service(pq).verifyAnchors()
    }

    /** Rollback by config: the marker list is cleared, so only the DATA can still demand ML-DSA. */
    private val rolledBack = AnchorPq(null, mlDsa, emptySet())

    @Test
    fun `after the first dual anchor a classical-only anchor is BROKEN even with the marker list cleared`(): Unit =
        runBlocking {
            val before = captureAt(AnchorPq.CLASSICAL, 5)
            val dualAnchor = captureAt(dual, 7)
            val after = captureAt(AnchorPq.CLASSICAL, 9)

            val result = verdicts(listOf(before, dualAnchor, after), rolledBack)

            assertThat(result.status).isEqualTo("BROKEN")
            assertThat(result.firstBroken?.mlDsaMissing).isTrue()
            assertThat(result.verifiedCount).isEqualTo(2)
        }

    @Test
    fun `classical-only anchors before the first dual anchor still verify`(): Unit = runBlocking {
        val before = captureAt(AnchorPq.CLASSICAL, 5)
        val dualAnchor = captureAt(dual, 7)

        val result = verdicts(listOf(before, dualAnchor), rolledBack)

        assertThat(result.status).isEqualTo("INTACT")
        assertThat(result.verifiedCount).isEqualTo(2)
    }

    @Test
    fun `a classical anchor over a later head is BROKEN even if it sorts before the first dual anchor`(): Unit =
        runBlocking {
            // A forger who breaks ECDSA signs a fresh classical anchor over a rewritten, longer chain;
            // where it lands in id order does not matter, its attested position is past the cutover.
            val dualAnchor = captureAt(dual, 7)
            val forged = captureAt(AnchorPq.CLASSICAL, 12)

            val result = verdicts(listOf(forged, dualAnchor), rolledBack)

            assertThat(result.firstBroken?.mlDsaMissing).isTrue()
        }

    @Test
    fun `a classical anchor stored after the first dual anchor over the SAME head is BROKEN`(): Unit = runBlocking {
        // No new audit rows since the dual checkpoint, so chainedCount is equal: only id order shows it is later.
        val dualAnchor = captureAt(dual, 7)
        val after = captureAt(AnchorPq.CLASSICAL, 7)

        val result = verdicts(listOf(dualAnchor, after), rolledBack)

        assertThat(result.firstBroken?.mlDsaMissing).isTrue()
    }

    @Test
    fun `a fully UNSIGNED anchor after the first dual anchor is BROKEN, not merely unverified`(): Unit = runBlocking {
        val dualAnchor = captureAt(dual, 7)
        val unsigned = captureAt(AnchorPq.CLASSICAL, 9).copy(signature = null)

        val result = verdicts(listOf(dualAnchor, unsigned), rolledBack)

        assertThat(result.status).isEqualTo("BROKEN")
        assertThat(result.firstBroken?.mlDsaMissing).isTrue()
    }

    @Test
    fun `a fully UNSIGNED anchor under a dual-required key is BROKEN`(): Unit = runBlocking {
        val unsigned = captureAt(AnchorPq.CLASSICAL, 5).copy(signature = null)

        val result = verdicts(listOf(unsigned), verifierAfterCutover)

        assertThat(result.firstBroken?.mlDsaMissing).isTrue()
    }

    @Test
    fun `an UNSIGNED anchor before any cutover stays UNVERIFIED`(): Unit = runBlocking {
        val unsigned = captureAt(AnchorPq.CLASSICAL, 5).copy(signature = null)

        assertThat(verdicts(listOf(unsigned), verifierBeforeCutover).status).isEqualTo("UNVERIFIED")
    }
}
