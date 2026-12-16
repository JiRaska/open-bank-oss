// SPDX-License-Identifier: Apache-2.0
package com.openbank.lending.contract

import com.openbank.lending.infrastructure.rest.OfficerDossierResource
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class OfficerDossierContractTest {
    @Test
    fun `read-only dossier and policy evidence are part of the published contract`() {
        val openapi = File("src/main/resources/openapi.yaml").readText()
        assertThat(openapi).contains("/api/v1/lending/applications/{id}/officer-dossier:")
            .contains("OfficerDossier:").contains("SourceFact:").contains("PolicyOutcome:")
            .contains("operationId: getOfficerDossier")
        val path = openapi.substringAfter("/api/v1/lending/applications/{id}/officer-dossier:")
            .substringBefore("\n  /")
        assertThat(path).doesNotContain("    post:", "    put:", "    patch:", "    delete:")
            .contains("'401':", "'403':", "'404':")
    }

    @Test
    fun `dossier shares the lending root instead of shadowing application routes`() {
        assertThat(OfficerDossierResource::class.java.getAnnotation(Path::class.java).value)
            .isEqualTo("/api/v1/lending")
        assertThat(
            OfficerDossierResource::class.java.getMethod("dossier", String::class.java)
                .getAnnotation(Path::class.java).value,
        ).isEqualTo("/applications/{id}/officer-dossier")
    }
}
