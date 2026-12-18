// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.LegalInboxDatabase
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.common.http.TestHTTPResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import javax.sql.DataSource

/** Default config: the flag is OFF (production shape). */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process")],
)
class AdminElevationDisabledHttpTest {
    @Inject
    lateinit var dataSource: DataSource

    @TestHTTPResource("/api/v1")
    lateinit var api: URI

    private val client = HttpClient.newHttpClient()

    @Test
    @TestSecurity(user = "off-admin", roles = [ROLE_ADMIN], augmentors = [AdminElevationAugmentor::class])
    @OidcSecurity(
        claims = [
            Claim(
                key = "azp",
                value = "openbank-admin-ui",
            ), Claim(key = "sub", value = "off-sub"), Claim(key = "preferred_username", value = "off-admin"),
        ],
    )
    fun `flag off - requesting is 403 and even a live record in the database grants nothing`() {
        val body = """{"reason":"Repair a stuck legal case for issue triage","ticketRef":"#1",""" +
            """"roles":["ROLE_LEGAL_OFFICER"],"access":"WRITE"}"""
        val response = client.send(
            HttpRequest.newBuilder(URI.create("$api/admin-elevations")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(403, response.statusCode())

        // A record smuggled in (or left over from when the flag was on) must not elevate anyone.
        dataSource.connection.use { db ->
            db.prepareStatement(
                """
                INSERT INTO legal_admin_elevation (elevation_id, subject, roles, access, reason, ticket_ref, status, granted_at, expires_at)
                VALUES (?, 'off-admin', ARRAY['ROLE_LEGAL_OFFICER'], 'WRITE', 'Repair a stuck legal case for issue triage', '#1', 'ACTIVE', now(), now() + interval '1 hour')
                """.trimIndent(),
            ).use {
                it.setObject(1, UUID.randomUUID())
                it.executeUpdate()
            }
        }
        val cases = client.send(
            HttpRequest.newBuilder(URI.create("$api/legal-cases")).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(403, cases.statusCode())
    }

    @Test
    @TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-account"),
            Claim(key = "preferred_username", value = "service-account-openbank-account"),
            Claim(key = "client_id", value = "openbank-account"),
            Claim(key = "sub", value = "service-account-openbank-account"),
        ],
    )
    fun `flag off - account cannot verify or record a use, even for a live record`() {
        val id = UUID.randomUUID()
        dataSource.connection.use { db ->
            db.prepareStatement(
                """
                INSERT INTO legal_admin_elevation (elevation_id, subject, roles, access, reason, ticket_ref, status, granted_at, expires_at)
                VALUES (?, 'off-remote-sub', ARRAY['ROLE_LEGAL_APPROVER'], 'WRITE', 'Repair a stuck legal case for issue triage', '#1', 'ACTIVE', now(), now() + interval '1 hour')
                """.trimIndent(),
            ).use {
                it.setObject(1, id)
                it.executeUpdate()
            }
        }
        val live = client.send(
            HttpRequest.newBuilder(
                URI.create("$api/internal/admin-elevations/live?subject=off-remote-sub"),
            ).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(404, live.statusCode())
        val use = client.send(
            HttpRequest.newBuilder(URI.create("$api/internal/admin-elevations/$id/uses"))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString("""{"subject":"off-remote-sub","method":"GET","path":"/x"}"""),
                )
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(404, use.statusCode())
    }
}
