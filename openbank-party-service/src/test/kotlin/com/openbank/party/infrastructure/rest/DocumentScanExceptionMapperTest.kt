// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.api.error.ApiError
import com.openbank.libs.security.MalwareScanUnavailableException
import com.openbank.party.application.usecase.MalwareDetectedException
import com.openbank.party.application.usecase.UnsupportedDocumentContentException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DocumentScanExceptionMapperTest {
    @Test
    fun `malware maps to 422 without signature disclosure`() {
        val response = MalwareDetectedMapper().toResponse(MalwareDetectedException())
        assertThat(response.status).isEqualTo(422)
        val error = response.entity as ApiError
        assertThat(error.code).isEqualTo("MALWARE_DETECTED")
        assertThat(error.message).doesNotContain("Eicar", "FOUND")
    }

    @Test
    fun `scanner failure maps to 503`() {
        val response = MalwareScanUnavailableMapper().toResponse(MalwareScanUnavailableException("socket detail"))
        assertThat(response.status).isEqualTo(503)
        val error = response.entity as ApiError
        assertThat(error.code).isEqualTo("MALWARE_SCAN_UNAVAILABLE")
        assertThat(error.message).doesNotContain("socket detail")
    }

    @Test
    fun `unsupported content maps to 415`() {
        val response = UnsupportedDocumentContentMapper().toResponse(UnsupportedDocumentContentException())
        assertThat(response.status).isEqualTo(415)
        val error = response.entity as ApiError
        assertThat(error.code).isEqualTo("UNSUPPORTED_DOCUMENT_CONTENT")
    }
}
