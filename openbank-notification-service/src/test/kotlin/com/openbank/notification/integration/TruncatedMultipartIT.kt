// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.restassured.RestAssured.given
import jakarta.annotation.security.PermitAll
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.core.MediaType
import org.jboss.resteasy.reactive.RestForm
import org.junit.jupiter.api.Test

/**
 * A multipart body that ends before its closing boundary must answer 400 through the REAL
 * Quarkus REST stack (#17914).
 *
 * Under Quarkus 3.x RESTEasy Reactive raised a plain `IOException("Connection terminated reading
 * multipart data")`, which libs-runtime's GenericExceptionMapper classifies by message and frame.
 * resteasy-reactive 4.0.1 no longer contains that message: its parser resumes the request with
 * `WebApplicationException(BAD_REQUEST)` instead, which libs' WebApplicationExceptionMapper renders.
 * A unit test that hand-builds the old IOException stays green either way, so this drives real
 * bytes through the running application. Test-only resource: it exists only on the test classpath.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class TruncatedMultipartIT {

    @Path("/test-only/multipart-probe")
    class MultipartProbeResource {
        @POST
        @PermitAll
        @Consumes(MediaType.MULTIPART_FORM_DATA)
        fun upload(@RestForm("note") note: String?): String = note ?: ""
    }

    private val boundary = "q4probeboundary"

    @Test
    fun `a complete multipart body is accepted`() {
        val body =
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"note\"\r\n" +
                "\r\n" +
                "hello\r\n" +
                "--$boundary--\r\n"
        given()
            .contentType("multipart/form-data; boundary=$boundary")
            .body(body.toByteArray())
            .post("/test-only/multipart-probe")
            .then()
            .statusCode(200)
    }

    @Test
    fun `a multipart body truncated before its closing boundary answers 400, not 500`() {
        given()
            .contentType("multipart/form-data; boundary=$boundary")
            .body("--$boundary\r\nContent-Disposition: form-data; name=\"note\"\r\n\r\nhel".toByteArray())
            .post("/test-only/multipart-probe")
            .then()
            .statusCode(400)
    }
}
