// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import com.openbank.libs.security.MalwareScanResult
import com.openbank.libs.security.MalwareScanStatus
import com.openbank.libs.security.MalwareScanUnavailableException
import com.openbank.party.application.port.`in`.UploadDocumentCommand
import com.openbank.party.domain.model.DocumentScanStatus
import com.openbank.party.domain.model.DocumentType
import com.openbank.party.domain.model.PartyDocumentFile
import com.openbank.party.domain.model.PartyStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class PartyServiceDocumentScanTest {
    private val partyId = UUID.randomUUID()
    private val now = Instant.parse("2026-12-15T08:00:00Z")
    private val pdf = "%PDF-1.7\nidentity".toByteArray()
    private lateinit var service: PartyService

    @BeforeEach
    fun setUp() {
        service = PartyService().apply {
            partyRepo = mockk(relaxed = true)
            documentFileRepo = mockk(relaxed = true)
            malwareScanner = mockk(relaxed = true)
            metrics = mockk(relaxed = true)
            clock = Clock.fixed(now, ZoneOffset.UTC)
        }
        coEvery { service.partyRepo.findById(partyId) } returns mockk { every { status } returns PartyStatus.ACTIVE }
        coEvery { service.malwareScanner.scan(any()) } returns MalwareScanResult(MalwareScanStatus.CLEAN, "OK")
        coEvery { service.documentFileRepo.save(any()) } answers { firstArg() }
        coEvery { service.documentFileRepo.updateScanEvidence(any()) } answers { firstArg() }
    }

    @Test
    fun `clean upload saves canonical MIME and bound evidence`(): Unit = runBlocking {
        val saved = slot<PartyDocumentFile>()
        coEvery { service.documentFileRepo.save(capture(saved)) } answers { saved.captured }

        service.uploadDocument(command(content = pdf, declaredMime = "image/jpeg"))

        assertThat(saved.captured.mimeType).isEqualTo("application/pdf")
        assertThat(saved.captured.scanStatus).isEqualTo(DocumentScanStatus.CLEAN)
        assertThat(saved.captured.contentSha256).isEqualTo(sha256(pdf))
        assertThat(saved.captured.scannedAt).isEqualTo(now)
        assertThat(saved.captured.scanSignature).isEqualTo("OK")
        coVerify { service.metrics.malwareScan("upload", "clean", any()) }
    }

    @Test
    fun `infected upload is rejected without persistence`(): Unit = runBlocking {
        coEvery { service.malwareScanner.scan(pdf) } returns
            MalwareScanResult(MalwareScanStatus.INFECTED, "Eicar-Test-Signature")

        assertThatThrownBy { runBlocking { service.uploadDocument(command()) } }
            .isInstanceOf(MalwareDetectedException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.save(any()) }
        coVerify { service.metrics.malwareScan("upload", "infected", any()) }
    }

    @Test
    fun `incompletely scanned upload is refused without persistence`(): Unit = runBlocking {
        coEvery { service.malwareScanner.scan(pdf) } returns
            MalwareScanResult(MalwareScanStatus.INCOMPLETE, "Heuristics.Encrypted.PDF")

        assertThatThrownBy { runBlocking { service.uploadDocument(command()) } }
            .isInstanceOf(DocumentNotFullyScannableException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.save(any()) }
        coVerify { service.metrics.malwareScan("upload", "incomplete", any()) }
    }

    @Test
    fun `encrypted document is refused on upload and legacy download`(): Unit = runBlocking {
        val encrypted = "%PDF-1.7 trailer << /Encrypt 9 0 R >>".toByteArray()
        val file = document(scanStatus = DocumentScanStatus.PENDING).copy(content = encrypted)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file

        assertThatThrownBy { runBlocking { service.uploadDocument(command().copy(content = encrypted)) } }
            .isInstanceOf(DocumentNotFullyScannableException::class.java)
        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(DocumentNotFullyScannableException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.save(any()) }
        coVerify(exactly = 0) { service.documentFileRepo.updateScanEvidence(any()) }
        coVerify { service.metrics.malwareScan("upload", "incomplete", any()) }
        coVerify { service.metrics.malwareScan("legacy_download", "incomplete", any()) }
    }

    @Test
    fun `encrypted document is not released from a clean row`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.CLEAN)
            .copy(content = "%PDF-1.7 trailer << /Encrypt 9 0 R >>".toByteArray())
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(DocumentNotFullyScannableException::class.java)
    }

    @Test
    fun `malware in an encrypted document is reported as malware`(): Unit = runBlocking {
        coEvery { service.malwareScanner.scan(any()) } returns
            MalwareScanResult(MalwareScanStatus.INFECTED, "Eicar-Test-Signature")
        val encrypted = "%PDF-1.7 trailer << /Encrypt 9 0 R >>".toByteArray()

        assertThatThrownBy { runBlocking { service.uploadDocument(command().copy(content = encrypted)) } }
            .isInstanceOf(MalwareDetectedException::class.java)
    }

    @Test
    fun `incompletely scanned legacy document stays pending and is not returned`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file
        coEvery { service.malwareScanner.scan(file.content) } returns
            MalwareScanResult(MalwareScanStatus.INCOMPLETE, "Heuristics.Limits.Exceeded.MaxFileSize")

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(DocumentNotFullyScannableException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.updateScanEvidence(any()) }
        coVerify { service.metrics.malwareScan("legacy_download", "incomplete", any()) }
    }

    @Test
    fun `unavailable scanner rejects upload without persistence`(): Unit = runBlocking {
        coEvery { service.malwareScanner.scan(pdf) } throws MalwareScanUnavailableException("down")

        assertThatThrownBy { runBlocking { service.uploadDocument(command()) } }
            .isInstanceOf(DocumentScanUnavailableException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.save(any()) }
        coVerify { service.metrics.malwareScan("upload", "error", any()) }
    }

    @Test
    fun `MIME spoof is rejected before scanner`(): Unit = runBlocking {
        assertThatThrownBy { runBlocking { service.uploadDocument(command(content = "not PDF".toByteArray())) } }
            .isInstanceOf(UnsupportedDocumentContentException::class.java)
        coVerify(exactly = 0) { service.malwareScanner.scan(any()) }
        coVerify(exactly = 0) { service.documentFileRepo.save(any()) }
    }

    @Test
    fun `clean legacy document is returned without another scan`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.CLEAN)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file

        assertThat(service.getDocumentContent(partyId, file.id)).isSameAs(file)
        coVerify(exactly = 0) { service.malwareScanner.scan(any()) }
    }

    @Test
    fun `pending legacy document is scanned and evidence persisted before release`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING)
        val updated = slot<PartyDocumentFile>()
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file
        coEvery { service.documentFileRepo.updateScanEvidence(capture(updated)) } answers { updated.captured }

        val result = service.getDocumentContent(partyId, file.id)

        assertThat(result?.scanStatus).isEqualTo(DocumentScanStatus.CLEAN)
        assertThat(updated.captured.id).isEqualTo(file.id)
        assertThat(updated.captured.contentSha256).isEqualTo(sha256(file.content))
        assertThat(updated.captured.scannedAt).isEqualTo(now)
        coVerify { service.metrics.malwareScan("legacy_download", "clean", any()) }
    }

    @Test
    fun `pending legacy document gets the detected type, not the declared one`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING).copy(mimeType = "text/html")
        val updated = slot<PartyDocumentFile>()
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file
        coEvery { service.documentFileRepo.updateScanEvidence(capture(updated)) } answers { updated.captured }

        val result = service.getDocumentContent(partyId, file.id)

        assertThat(result?.mimeType).isEqualTo("application/pdf")
        assertThat(updated.captured.mimeType).isEqualTo("application/pdf")
    }

    @Test
    fun `pending legacy document of unsupported content is not released`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING)
            .copy(content = "<html>legacy</html>".toByteArray(), mimeType = "text/html")
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(UnreleasableDocumentContentException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.updateScanEvidence(any()) }
    }

    @Test
    fun `infected legacy document is persisted but never returned`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file
        coEvery { service.malwareScanner.scan(file.content) } returns
            MalwareScanResult(MalwareScanStatus.INFECTED, "Eicar-Test-Signature")

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(MalwareDetectedException::class.java)
        coVerify { service.documentFileRepo.updateScanEvidence(match { it.scanStatus == DocumentScanStatus.INFECTED }) }
    }

    @Test
    fun `stored infected document is blocked without rescanning`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.INFECTED)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(MalwareDetectedException::class.java)
        coVerify(exactly = 0) { service.malwareScanner.scan(any()) }
        coVerify(exactly = 0) { service.documentFileRepo.updateScanEvidence(any()) }
    }

    @Test
    fun `legacy scanner failure leaves pending evidence and returns no bytes`(): Unit = runBlocking {
        val file = document(scanStatus = DocumentScanStatus.PENDING)
        coEvery { service.documentFileRepo.findByIdAndPartyId(file.id, partyId) } returns file
        coEvery { service.malwareScanner.scan(file.content) } throws MalwareScanUnavailableException("timeout")

        assertThatThrownBy { runBlocking { service.getDocumentContent(partyId, file.id) } }
            .isInstanceOf(DocumentScanUnavailableException::class.java)
        coVerify(exactly = 0) { service.documentFileRepo.updateScanEvidence(any()) }
    }

    private fun command(content: ByteArray = pdf, declaredMime: String = "application/pdf") = UploadDocumentCommand(
        partyId = partyId,
        documentType = DocumentType.PASSPORT,
        fileName = "passport.pdf",
        mimeType = declaredMime,
        content = content,
    )

    private fun document(scanStatus: DocumentScanStatus) = PartyDocumentFile(
        id = UUID.randomUUID(),
        partyId = partyId,
        documentType = DocumentType.PASSPORT,
        fileName = "legacy.pdf",
        mimeType = "application/pdf",
        content = pdf,
        uploadedAt = now.minusSeconds(3600),
        scanStatus = scanStatus,
    )

    private fun sha256(content: ByteArray) = MessageDigest.getInstance("SHA-256").digest(content)
        .joinToString("") { "%02x".format(it) }
}
