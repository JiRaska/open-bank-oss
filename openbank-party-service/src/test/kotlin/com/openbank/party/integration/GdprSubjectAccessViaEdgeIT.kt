// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.party.infrastructure.rest.PartyResource
import com.openbank.party.infrastructure.rest.PartyStaffExportResource
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import jakarta.inject.Inject
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/**
 * GDPR Art. 15 / Art. 20 must be reachable by the only channel a retail customer has (#8421).
 *
 * ## What was broken
 *
 * Both exports accept ROLE_ADMIN, ROLE_DPO, or the subject's own JWT. customer-edge forwards none
 * of those: it validates the customer token in the `openbank-customers` realm and calls upstream
 * with its OWN client_credentials token from the operator realm (`UpstreamClient` KDoc), so
 * party-service saw `service-account-openbank-edge` holding ROLE_OPERATOR alone
 * (`realm-template.json`) — all three branches false, every subject-initiated export a 403.
 *
 * ## Why it has to be an IT
 *
 * The predicate reads `SecurityIdentity.principal.name` and a `@HeaderParam`, both supplied by the
 * container. `PartyResourceAuditTest` builds `PartyResource` by hand with a mocked identity and
 * passes the header itself, so it is structurally incapable of seeing either half. Measured against
 * the pre-fix handler (no header parameter, no edge branch): the first assertion below saw **403**.
 *
 * ## The controls
 *
 * The permissive assertion alone would pass against a handler that had simply stopped checking, so
 * every refusal it must still make is asserted in the same run: a header naming a different party,
 * an absent header, and — the load-bearing one — a caller that holds ROLE_OPERATOR but is not the
 * edge. Real staff carry ROLE_OPERATOR too, so if the identity match were dropped the fourth test
 * is the only one that would notice. The last test is the untouched-behaviour control.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_party_it")],
)
class GdprSubjectAccessViaEdgeIT {

    private lateinit var subjectId: String

    @Inject
    lateinit var dataSource: DataSource

    // Prepare a real row independently of the caller whose export permission is under test.
    @BeforeEach
    fun createSubject() {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO parties (id, party_id, party_type, legal_name, email) " +
                    "VALUES (nextval('parties_seq'), ?, 'INDIVIDUAL', 'Art Fifteen', ?)",
            ).use { statement ->
                statement.setObject(1, id)
                statement.setString(2, "art.fifteen.$id@openbank.test")
                check(statement.executeUpdate() == 1)
            }
        }
        subjectId = id.toString()
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `the customer edge may fetch the Art 15 export for the subject its header names`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
        } When {
            get("/api/v1/parties/$subjectId/gdpr-export")
        } Then {
            statusCode(200)
            header("Cache-Control", "no-store")
        }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `the customer edge may fetch the Art 20 portability export for the subject its header names`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
        } When {
            get("/api/v1/parties/$subjectId/gdpr-portability-export")
        } Then {
            statusCode(200)
            header("Cache-Control", "no-store")
        }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `a header naming a different party cannot export the party in the path`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, UUID.randomUUID().toString())
        } When {
            get("/api/v1/parties/$subjectId/gdpr-export")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `the edge principal without a party header is refused`() {
        Given { this } When { get("/api/v1/parties/$subjectId/gdpr-export") } Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `the customer edge is refused the complete record`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
            contentType("application/json")
            body(FULL_EXPORT_REQUEST)
        } When {
            post("/api/v1/parties/$subjectId/gdpr-export/full")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = "dpo.maker", roles = ["ROLE_DPO"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "1c9d2f4b-6a7e-4d58-8b03-9e5f7a2c1d60"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "dpo.maker"),
            Claim(key = "person_id", value = "EMP-1"),
        ],
    )
    fun `the DPO gets the complete record only after a second approval`() {
        val store = mockk<ApprovalStore>()
        val binding = slot<ApprovalRequestBinding>()
        fun approval(status: ApprovalStatus, checker: String?) = PendingApproval(
            id = "approval-1",
            action = PartyStaffExportResource.ACTION,
            resourceId = subjectId,
            makerId = "dpo.maker",
            status = status,
            createdAt = OffsetDateTime.now(),
            decidedBy = checker,
            requestFingerprint = binding.captured.fingerprint,
            makerPersonId = "EMP-1",
            decidedByPersonId = checker?.let { "EMP-2" },
            decidedByRoles = if (checker == null) emptySet() else setOf("ROLE_ADMIN"),
        )
        coEvery { store.createByPerson(any(), any(), "dpo.maker", "EMP-1", any(), capture(binding), any()) } answers {
            approval(ApprovalStatus.PENDING, null)
        }
        coEvery { store.find("approval-1") } answers { approval(ApprovalStatus.APPROVED, "admin.checker") }
        coEvery { store.markExecuted("approval-1") } answers { approval(ApprovalStatus.EXECUTED, "admin.checker") }
        QuarkusMock.installMockForType(store, ApprovalStore::class.java)

        Given {
            contentType("application/json")
            body("{}")
        } When { post("/api/v1/parties/$subjectId/gdpr-export/full") } Then { statusCode(400) }
        Given {
            contentType("application/json")
            body(FULL_EXPORT_REQUEST)
        } When { post("/api/v1/parties/$subjectId/gdpr-export/full") } Then {
            statusCode(202)
            body("id", equalTo("approval-1"))
            body("subject", nullValue())
        }
        Given {
            contentType("application/json")
            header("X-Approval-Id", "approval-1")
            body(FULL_EXPORT_REQUEST)
        } When { post("/api/v1/parties/$subjectId/gdpr-export/full") } Then {
            statusCode(200)
            body("subject.id", equalTo(subjectId))
        }
    }

    @Test
    @TestSecurity(user = "operator.novak", roles = ["ROLE_OPERATOR"])
    fun `an operator neither lists nor decides requests for a complete record`() {
        Given { this } When { get("/api/v1/parties/full-record-approvals") } Then { statusCode(403) }
        Given {
            contentType("application/json")
            body("""{"approve":true}""")
        } When { patch("/api/v1/parties/full-record-approvals/approval-1") } Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = "operator.novak", roles = ["ROLE_OPERATOR"])
    fun `a ROLE_OPERATOR caller that is not the edge is refused even with a matching header`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
        } When {
            get("/api/v1/parties/$subjectId/gdpr-export")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = "dpo.admin", roles = ["ROLE_ADMIN"])
    fun `an admin still exports without any header (unchanged behaviour control)`() {
        Given { this } When { get("/api/v1/parties/$subjectId/gdpr-export") } Then { statusCode(200) }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = EDGE_PRINCIPAL),
        ],
    )
    fun `the edge's principal name on a token issued to another client is refused (#12448)`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
        } When {
            get("/api/v1/parties/$subjectId/gdpr-export")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = EDGE_PRINCIPAL, roles = ["ROLE_OPERATOR"])
    fun `a non-JWT principal carrying the edge's name is refused (#12448)`() {
        Given {
            header(PartyResource.CUSTOMER_PARTY_HEADER, subjectId)
        } When {
            get("/api/v1/parties/$subjectId/gdpr-export")
        } Then {
            statusCode(403)
        }
    }

    companion object {
        const val FULL_EXPORT_REQUEST = """{"purpose":"DATA_SUBJECT_REQUEST","caseReference":"DSR-1234"}"""

        /**
         * `service-account-<clientId>` is what Keycloak puts in `preferred_username` for a
         * client_credentials token; `rest.rego` hardcodes this same string in three edge rules.
         */
        const val EDGE_PRINCIPAL = "service-account-openbank-edge"
    }
}
