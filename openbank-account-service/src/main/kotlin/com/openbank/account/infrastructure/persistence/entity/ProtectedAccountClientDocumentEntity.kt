// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.entity

import com.openbank.account.application.port.out.ClientSuppliedDocument
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/** Append-only (V45 trigger refuses UPDATE/DELETE); inserted with `persist`, never merged. */
@Entity
@Table(name = "protected_account_client_documents")
class ProtectedAccountClientDocumentEntity {
    @Id
    @Column(name = "id", nullable = false, updatable = false)
    lateinit var id: UUID

    @Column(name = "request_id", nullable = false, updatable = false)
    lateinit var requestId: UUID

    @Column(name = "document_kind", nullable = false, updatable = false, length = 32)
    lateinit var documentKind: String

    @Column(name = "reference", nullable = false, updatable = false, length = 128)
    lateinit var reference: String

    @Column(name = "file_name", updatable = false, length = 255)
    var fileName: String? = null

    @Column(name = "content_type", updatable = false, length = 64)
    var contentType: String? = null

    @Column(name = "size_bytes", updatable = false)
    var sizeBytes: Int? = null

    @Column(name = "content_sha256", updatable = false, length = 64)
    var contentSha256: String? = null

    @Column(name = "content", updatable = false)
    var content: ByteArray? = null

    @Column(name = "verification", nullable = false, updatable = false, length = 16)
    lateinit var verification: String

    @Column(name = "supplied_by", nullable = false, updatable = false, length = 255)
    lateinit var suppliedBy: String

    @Column(name = "supplied_at", nullable = false, updatable = false)
    lateinit var suppliedAt: Instant

    companion object {
        fun from(d: ClientSuppliedDocument) = ProtectedAccountClientDocumentEntity().apply {
            id = d.id
            requestId = d.requestId
            documentKind = d.kind.name
            reference = d.reference
            fileName = d.fileName
            contentType = d.contentType
            sizeBytes = d.sizeBytes
            contentSha256 = d.contentSha256
            content = d.content
            verification = d.verification
            suppliedBy = d.suppliedBy
            suppliedAt = d.suppliedAt
        }
    }
}
