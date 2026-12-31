// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.party.application.usecase.DocumentNotFullyScannableException
import com.openbank.party.application.usecase.DocumentScanUnavailableException
import com.openbank.party.application.usecase.MalwareDetectedException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class DocumentScanExceptionMapperTest {
    @Test
    fun `malware maps to 422 without signature disclosure`() {
        val response = DomainExceptionMapper().toResponse(MalwareDetectedException())
        assertThat(response.status).isEqualTo(422)
        val error = response.entity as ProblemDetail
        assertThat(error.code).isEqualTo("MALWARE_DETECTED")
        assertThat(error.message).doesNotContain("Eicar", "FOUND")
    }

    @Test
    fun `incomplete scan maps to 422 and tells the customer what to do`() {
        val response = DomainExceptionMapper().toResponse(DocumentNotFullyScannableException())
        assertThat(response.status).isEqualTo(422)
        val error = response.entity as ProblemDetail
        assertThat(error.code).isEqualTo("DOCUMENT_NOT_FULLY_SCANNABLE")
        assertThat(error.message).contains("without encryption").doesNotContain("Heuristics", "FOUND")
    }

    @Test
    fun `scanner failure maps to 503`() {
        val response = DomainExceptionMapper().toResponse(DocumentScanUnavailableException())
        assertThat(response.status).isEqualTo(503)
        val error = response.entity as ProblemDetail
        assertThat(error.code).isEqualTo("MALWARE_SCAN_UNAVAILABLE")
        assertThat(error.message).doesNotContain("socket detail")
    }
}
