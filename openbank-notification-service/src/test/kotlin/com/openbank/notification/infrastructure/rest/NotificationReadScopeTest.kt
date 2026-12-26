// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.rest

import com.openbank.notification.domain.AccountRestrictionCopy
import com.openbank.notification.domain.model.NotificationTemplate
import com.openbank.notification.infrastructure.persistence.entity.NotificationEntity
import com.openbank.notification.infrastructure.persistence.repository.NotificationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * Who reads the stored text of a message (#17843): the verified token decides, and the header can only
 * narrow. A malformed header needs real HTTP; `CustomerNotificationCenterJourneyE2E` covers it.
 */
class NotificationReadScopeTest {
    private val id = UUID.randomUUID()
    private val owner = UUID.randomUUID()
    private val stored = "<p>Account <b>CZ-1</b>: stored wording.</p>"
    private val customerCopy = AccountRestrictionCopy.render("CZ-1", null).second
    private val repo = mockk<NotificationRepository> {
        coEvery { findById(id) } returns NotificationEntity().also {
            it.notificationId = id
            it.partyId = owner
            it.channel = "PUSH"
            it.template = NotificationTemplate.ACCOUNT_FROZEN.name
            it.recipient = "r"
            it.subject = "s"
            it.body = stored
            it.status = "SENT"
            it.createdAt = Instant.parse("2026-09-01T00:00:00Z")
        }
    }

    /** The body [who] reads, or `null` when the answer is the 404 of an unknown id. */
    private fun read(who: SecurityIdentity, header: UUID?): Any? = runBlocking {
        val response = TestCallers.resource(repo, who).getNotification(id, header)
        if (response.status == NOT_FOUND) {
            assertThat(response.entity)
                .isEqualTo(mapOf("code" to "NOT_FOUND", "message" to "Notification not found"))
            null
        } else {
            (response.entity as Map<*, *>)["body"]
        }
    }

    @Test
    fun `the edge without the header is refused`() {
        assertThat(read(TestCallers.EDGE, null)).isNull()
        assertThat(read(TestCallers.caller("openbank-edge", "alice"), null)).isNull()
    }

    @Test
    fun `the edge reads the customer copy of its own customer only`() {
        assertThat(read(TestCallers.EDGE, owner)).isEqualTo(customerCopy)
        assertThat(read(TestCallers.EDGE, UUID.randomUUID())).isNull()
    }

    @Test
    fun `another machine never reads the stored text, whatever header it sends`() {
        assertThat(read(TestCallers.MACHINE, null)).isEqualTo(customerCopy)
        assertThat(read(TestCallers.MACHINE, owner)).isEqualTo(customerCopy)
        assertThat(read(TestCallers.MACHINE, UUID.randomUUID())).isNull()
    }

    @Test
    fun `only a signed-in member of staff without the header reads the stored text`() {
        assertThat(read(TestCallers.STAFF, null)).isEqualTo(stored)
        assertThat(read(TestCallers.STAFF, owner)).isEqualTo(customerCopy)
        assertThat(read(TestCallers.STAFF, UUID.randomUUID())).isNull()
    }

    @Test
    fun `a caller that is not proved to be staff does not read the stored text`() {
        // A staff-looking name on another client, and a service account of the staff client.
        assertThat(read(TestCallers.caller("openbank-unknown", "alice"), null)).isEqualTo(customerCopy)
        val account = TestCallers.caller("openbank-admin-ui", "service-account-openbank-admin-ui")
        assertThat(read(account, null)).isEqualTo(customerCopy)
        // No client named in the token.
        assertThat(read(TestCallers.caller(null, "alice"), null)).isNull()
    }

    @Test
    fun `the self read needs the header and the parameter to name the same party`(): Unit = runBlocking {
        coEvery { repo.findByIdAndParty(id, owner) } returns repo.findById(id)
        val other = UUID.randomUUID()
        val edge = TestCallers.resource(repo, TestCallers.EDGE)

        assertThat(edge.getOwnNotification(id, owner, owner).status).isEqualTo(OK)
        assertThat(edge.getOwnNotification(id, owner, other).status).isEqualTo(NOT_FOUND)
        listOf(TestCallers.EDGE, TestCallers.MACHINE, TestCallers.STAFF).forEach { who ->
            assertThat(TestCallers.resource(repo, who).getOwnNotification(id, owner).status).isEqualTo(NOT_FOUND)
        }
        coVerify(exactly = 1) { repo.findByIdAndParty(any(), any()) }
    }

    @Test
    fun `a list for a customer needs the header and the parameter to name the same party`(): Unit = runBlocking {
        coEvery { repo.pageByParty(owner, 0, SIZE) } returns Triple(emptyList(), 0L, 0L)
        coEvery { repo.pageAll(0, SIZE) } returns Pair(emptyList(), 0L)

        suspend fun list(who: SecurityIdentity, party: UUID?, header: UUID?) = TestCallers.resource(repo, who)
            .listNotifications(0, SIZE, party, customerPartyId = header).status

        assertThat(list(TestCallers.EDGE, owner, owner)).isEqualTo(OK)
        listOf(null to null, owner to null, null to owner, owner to UUID.randomUUID()).forEach { (party, header) ->
            val refused = runCatching { list(TestCallers.EDGE, party, header) }.exceptionOrNull()
            assertThat(refused).isInstanceOf(NotFoundException::class.java)
        }
        coVerify(exactly = 1) { repo.pageByParty(any(), any(), any()) }
        coVerify(exactly = 0) { repo.pageAll(any(), any()) }

        // Staff keep the whole store and one party's records.
        assertThat(list(TestCallers.STAFF, null, null)).isEqualTo(OK)
        assertThat(list(TestCallers.STAFF, owner, null)).isEqualTo(OK)
    }

    @Test
    fun `marking as read needs the same party and otherwise changes nothing`(): Unit = runBlocking {
        coEvery { repo.markRead(id, owner) } returns true
        coEvery { repo.markAllRead(owner) } returns 1
        val other = UUID.randomUUID()

        val refused = listOf(TestCallers.EDGE to null, TestCallers.EDGE to other, TestCallers.STAFF to other)
        refused.forEach { (who, header) ->
            val resource = TestCallers.resource(repo, who)
            assertThat(resource.markRead(id, owner, header).status).isEqualTo(NOT_FOUND)
            assertThat(runCatching { resource.markAllRead(owner, header) }.exceptionOrNull())
                .isInstanceOf(NotFoundException::class.java)
        }
        coVerify(exactly = 0) { repo.markRead(any(), any()) }
        coVerify(exactly = 0) { repo.markAllRead(any()) }

        val edge = TestCallers.resource(repo, TestCallers.EDGE)
        assertThat(edge.markRead(id, owner, owner).status).isEqualTo(NO_CONTENT)
        assertThat(edge.markAllRead(owner, owner).status).isEqualTo(OK)
        coVerify(exactly = 1) { repo.markRead(id, owner) }
        coVerify(exactly = 1) { repo.markAllRead(owner) }
    }

    private companion object {
        const val NO_CONTENT = 204
        const val OK = 200
        const val SIZE = 20
        const val NOT_FOUND = 404
    }
}
