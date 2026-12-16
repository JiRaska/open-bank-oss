// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.api.error.ApiError
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.security.MalwareScanUnavailableException
import com.openbank.party.application.usecase.MalwareDetectedException
import com.openbank.party.application.usecase.UnsupportedDocumentContentException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import java.time.Instant

private const val UNPROCESSABLE_ENTITY = 422

@Provider
class MalwareDetectedMapper : ExceptionMapper<MalwareDetectedException> {
    override fun toResponse(e: MalwareDetectedException): Response = documentScanError(
        UNPROCESSABLE_ENTITY,
        "MALWARE_DETECTED",
        "Document rejected by malware scanning",
    )
}

@Provider
class MalwareScanUnavailableMapper : ExceptionMapper<MalwareScanUnavailableException> {
    override fun toResponse(e: MalwareScanUnavailableException): Response = documentScanError(
        Response.Status.SERVICE_UNAVAILABLE.statusCode,
        "MALWARE_SCAN_UNAVAILABLE",
        "Document malware scanning is temporarily unavailable",
    )
}

@Provider
class UnsupportedDocumentContentMapper : ExceptionMapper<UnsupportedDocumentContentException> {
    override fun toResponse(e: UnsupportedDocumentContentException): Response = documentScanError(
        Response.Status.UNSUPPORTED_MEDIA_TYPE.statusCode,
        "UNSUPPORTED_DOCUMENT_CONTENT",
        "Only PDF, JPEG and PNG document content is supported",
    )
}

private fun documentScanError(status: Int, code: String, message: String): Response = Response.status(status)
    .entity(ApiError(Ids.randomId().toString(), status, code, message, timestamp = Instant.now()))
    .build()
