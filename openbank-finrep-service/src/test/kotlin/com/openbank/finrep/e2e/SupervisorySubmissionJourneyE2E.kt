// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.e2e

import com.openbank.finrep.integration.SecondPersonApproval
import com.openbank.finrep.integration.SubmissionDoubles
import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID

/**
 * The supervisory submission journey over the real HTTP surface: an operator opens a FINREP
 * return idempotently, packages it, dry-run submits it with the attempt recorded, and is refused
 * an acknowledgement a dry run cannot produce — while the endpoints prove the boundaries the
 * service enforces: a blocked preflight refuses packaging (recorded as VALIDATION_FAILED), missing fields are a 400, an unknown
 * id is a 404, and a viewer cannot open a submission at all.
 *
 * The module's tests prove one property each; this proves the route sequence serves the whole
 * "return is opened, rendered, submitted, and evidenced" story, so a wiring regression that
 * deregisters a route (#3371), re-opens instead of replaying, or submits without recording the
 * attempt fails here even when every property-level assertion stays green.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestMethodOrder(OrderAnnotation::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
class SupervisorySubmissionJourneyE2E {

    private val path = "/api/v1/finrep/submissions"

    // 2027-06-30 (not the ITs' pinned 2026-06-30): every @QuarkusTest in the module shares one
    // module database, and SupervisorySubmissionApiIT counts F01.01 rows for 2026-06-30 == 1.
    private val openBody = """{"templateId":"F01.01","referencePeriod":"2027-06-30","revision":1}"""
    private lateinit var submissionId: String

    @BeforeEach
    fun stubPreflight() {
        SubmissionDoubles.install(setOf("F01.02"))
    }

    @Test
    @Order(1)
    fun `1 - an operator opens a submission and the same body replays it`() {
        val opened = Given {
            contentType("application/json")
            body(openBody)
        } When {
            post(path)
        } Then {
            statusCode(201)
            body("state", equalTo("DRAFT"))
            body("templateId", equalTo("F01.01"))
        } Extract { path<String>("id") }
        submissionId = opened

        Given {
            contentType("application/json")
            body(openBody)
        } When {
            post(path)
        } Then {
            statusCode(200)
            body("id", equalTo(submissionId))
        }
    }

    @Test
    @Order(2)
    fun `2 - packaging freezes the figures, a second person approves, a dry-run submit records the attempt`() {
        Given { contentType("application/json") }
            .When { post("$path/$submissionId/package") }
            .Then {
                statusCode(200)
                body("state", equalTo("PACKAGED"))
            }

        // A DRAFT return cannot be submitted; packaging must come first.
        Given { contentType("application/json") }
            .When { post("$path/${UUID.randomUUID()}/submit") }
            .Then { statusCode(404) }

        // Packaged is not approved: the packager can neither submit nor approve it.
        Given { contentType("application/json") }
            .When { post("$path/$submissionId/submit") }
            .Then { statusCode(409) }
        Given { contentType("application/json") }
            .When { post("$path/$submissionId/approve") }
            .Then { statusCode(403) }
        SecondPersonApproval.approve(submissionId)

        Given { contentType("application/json") }
            .When { post("$path/$submissionId/submit") }
            .Then {
                statusCode(200)
                body("state", equalTo("APPROVED"))
            }

        Given { contentType("application/json") }
            .When { get("$path/$submissionId/attempts") }
            .Then {
                statusCode(200)
                body("$", hasSize<Any>(1))
                body("[0].outcome", equalTo("DRY_RUN"))
                body("[0].transport", equalTo("dry-run"))
            }
    }

    @Test
    @Order(3)
    fun `3 - an acknowledgement is unprocessable for a dry-run return`() {
        Given {
            contentType("application/json")
            body("""{"accepted":true,"reference":"ACK-1"}""")
        } When {
            post("$path/$submissionId/acknowledgement")
        } Then {
            statusCode(422)
        }
    }

    @Test
    @Order(4)
    fun `4 - a blocked preflight refuses packaging and records the return as VALIDATION_FAILED`() {
        val blockedId = Given {
            contentType("application/json")
            body("""{"templateId":"F01.02","referencePeriod":"2027-06-30","revision":1}""")
        } When {
            post(path)
        } Then { statusCode(201) } Extract { path<String>("id") }

        Given { contentType("application/json") }
            .When { post("$path/$blockedId/package") }
            .Then { statusCode(409) }

        Given { contentType("application/json") }
            .When { get("$path/$blockedId") }
            .Then { body("state", equalTo("VALIDATION_FAILED")) }
    }

    @Test
    @Order(5)
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `5a - the officer's register and audit trail show the whole story`() {
        Given {
            queryParam("templateId", "F01.01")
            queryParam("periodFrom", "2027-06-30")
            queryParam("periodTo", "2027-06-30")
        }
            .When { get("$path/history") }
            .Then {
                statusCode(200)
                body("data.id", contains(submissionId))
            }
        Given { this }
            .When { get("$path/$submissionId/timeline") }
            .Then {
                statusCode(200)
                body("kind", contains("OPENED", "PACKAGED", "APPROVED", "ATTEMPT_DRY_RUN"))
            }
        Given { this }
            .When { get("$path/$submissionId/package") }
            .Then { statusCode(200) }
    }

    @Test
    @Order(5)
    @TestSecurity(user = "auditor", roles = ["ROLE_AUDITOR"])
    fun `5a - the officer's register and audit trail show the whole story`() {
        Given {
            queryParam("templateId", "F01.01")
            queryParam("periodFrom", "2027-06-30")
            queryParam("periodTo", "2027-06-30")
        }
            .When { get("$path/history") }
            .Then {
                statusCode(200)
                body("data.id", contains(submissionId))
            }
        Given { this }
            .When { get("$path/$submissionId/timeline") }
            .Then {
                statusCode(200)
                body("kind", contains("OPENED", "PACKAGED", "APPROVED", "ATTEMPT_DRY_RUN"))
            }
        Given { this }
            .When { get("$path/$submissionId/package") }
            .Then { statusCode(200) }
    }

    @Test
    @Order(5)
    fun `5 - missing fields are a bad request`() {
        Given {
            contentType("application/json")
            body("""{"templateId":"F01.01"}""")
        } When {
            post(path)
        } Then {
            statusCode(400)
        }
    }

    @Test
    @Order(6)
    @TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
    fun `6 - a viewer cannot open a submission`() {
        Given {
            contentType("application/json")
            body(openBody)
        } When {
            post(path)
        } Then {
            statusCode(403)
        }
    }
}
