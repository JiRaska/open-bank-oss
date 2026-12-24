// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.rest

import com.openbank.notification.domain.AccountRestrictionCopy
import com.openbank.notification.domain.ApprovalCopy
import com.openbank.notification.domain.ReleaseFailureCopy
import com.openbank.notification.domain.model.NotificationLanguage
import com.openbank.notification.domain.model.NotificationTemplate
import com.openbank.notification.domain.model.OperatorMessageTemplate
import com.openbank.notification.domain.model.TemplateSensitivity
import com.openbank.notification.infrastructure.persistence.entity.NotificationEntity
import com.openbank.notification.infrastructure.persistence.repository.NotificationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * The read-side half of the secret-template control (issue #1325 / #1386): whatever is in the
 * `body` column, a secret-bearing template must never be served to a `ROLE_OPERATOR` reader.
 *
 * The rows here deliberately carry a *rendered secret* in `body` — the state a pre-redaction row
 * is actually in — so the assertion fails if the read path stops redacting, which is exactly the
 * fail-open branch that #1386 found for `OperatorMessageTemplate` names.
 */
class NotificationResourceRedactionTest {

    private val repo = mockk<NotificationRepository>()
    private val resource = NotificationResource().also { it.repo = repo }

    private val id: UUID = UUID.randomUUID()
    private val partyId: UUID = UUID.randomUUID()

    private fun row(template: String, body: String) = NotificationEntity().also {
        it.notificationId = id
        it.partyId = partyId
        it.channel = "EMAIL"
        it.template = template
        it.recipient = "a@b.example"
        it.subject = "s"
        it.body = body
        it.status = "SENT"
        it.createdAt = Instant.parse("2026-09-01T00:00:00Z")
    }

    @Suppress("UNCHECKED_CAST")
    private fun body(response: Response): Map<String, Any?> = response.entity as Map<String, Any?>

    @Test
    fun `get - a secret-bearing template is redacted even when the stored row holds the code`(): Unit = runBlocking {
        coEvery { repo.findById(id) } returns row(NotificationTemplate.OTP_CODE.name, "Your code is 314159")

        val view = body(resource.getNotification(id))

        assertThat(view["body"]).isEqualTo(TemplateSensitivity.REDACTED_BODY)
        assertThat(view["body"] as String).doesNotContain("314159")
    }

    @Test
    fun `get - an ordinary template is served verbatim`(): Unit = runBlocking {
        coEvery { repo.findById(id) } returns row(NotificationTemplate.WELCOME.name, "<p>Hello Ada</p>")

        assertThat(body(resource.getNotification(id))["body"]).isEqualTo("<p>Hello Ada</p>")
    }

    @Test
    fun `get - an operator-message template is classified, not fail-open (issue 1386)`(): Unit = runBlocking {
        // GENERIC_NOTICE is non-secret today, so the body is served — but it must reach that
        // answer through OperatorMessageTemplateSensitivity, which is what makes a future
        // secret-bearing operator template redactable by classification alone.
        coEvery {
            repo.findById(id)
        } returns row(OperatorMessageTemplate.GENERIC_NOTICE.name, "<p>Scheduled maintenance</p>")

        assertThat(body(resource.getNotification(id))["body"]).isEqualTo("<p>Scheduled maintenance</p>")
    }

    @Test
    fun `get - a template matching neither enum fails open rather than 500-ing`(): Unit = runBlocking {
        coEvery { repo.findById(id) } returns row("TEMPLATE_REMOVED_IN_A_LATER_RELEASE", "legacy body")

        val response = resource.getNotification(id)

        assertThat(response.status).isEqualTo(Response.Status.OK.statusCode)
        assertThat(body(response)["body"]).isEqualTo("legacy body")
    }

    @Test
    fun `an account restriction reads as current copy for the customer and as stored for staff`(): Unit = runBlocking {
        val template = NotificationTemplate.ACCOUNT_FROZEN.name
        val earlier = "<h2>Account Frozen</h2><p>Your account <b>CZ-1</b>: internal wording.</p>"
        coEvery { repo.findById(id) } returns row(template, earlier)
        coEvery { repo.findByIdAndParty(id, partyId) } returns row(template, earlier)
        val current = AccountRestrictionCopy.render("CZ-1", null).second

        assertThat(body(resource.getNotification(id, partyId.toString()))["body"]).isEqualTo(current)
        assertThat(body(resource.getOwnNotification(id, partyId))["body"]).isEqualTo(current)
        assertThat(body(resource.getNotification(id))["body"]).isEqualTo(earlier)

        val czech = AccountRestrictionCopy.render("CZ-1", NotificationLanguage.CS).second
        coEvery { repo.findByIdAndParty(id, partyId) } returns row(template, czech)
        assertThat(body(resource.getOwnNotification(id, partyId))["body"]).isEqualTo(czech)
    }

    @Test
    fun `a payment that was not sent reads without a reason for the customer and as stored for staff`(): Unit =
        runBlocking {
            val template = NotificationTemplate.PAYMENT_RELEASE_FAILED.name
            val cases = listOf(
                Triple(
                    "<h2>Platba neodešla</h2><p>Platba na <b>10,00 CZK</b> pro A ve firmě <b>B</b> byla podepsaná, " +
                        "ale banka ji neprovedla.",
                    " Důvod: internal wording.",
                    " Peníze z účtu neodešly.</p>",
                ),
                Triple(
                    "<h2>Payment not sent</h2><p>The payment of <b>10.00 CZK</b> to A at <b>B</b> was fully signed, " +
                        "but the bank could not execute it.",
                    " Reason: internal wording. No money has left the account.",
                    " No money has left the account.</p>",
                ),
            )
            cases.forEach { (start, reason, end) ->
                val stored = start + reason + end
                coEvery { repo.findById(id) } returns row(template, stored)
                coEvery { repo.findByIdAndParty(id, partyId) } returns row(template, stored)

                assertThat(body(resource.getNotification(id, partyId.toString()))["body"]).isEqualTo(start + end)
                assertThat(body(resource.getOwnNotification(id, partyId))["body"]).isEqualTo(start + end)
                assertThat(body(resource.getNotification(id))["body"]).isEqualTo(stored)

                // Text without a reason is not changed.
                coEvery { repo.findByIdAndParty(id, partyId) } returns row(template, start + end)
                assertThat(body(resource.getOwnNotification(id, partyId))["body"]).isEqualTo(start + end)
            }
        }

    @Test
    fun `what the approval copy renders reads without its reason, and an unknown shape as the default`() {
        val vars = mapOf("entityName" to "B & <b>C</b>", "amountFormatted" to "10.00 CZK", "payeeName" to "A")
        listOf(NotificationLanguage.CS, NotificationLanguage.EN, null).forEach { language ->
            fun rendered(v: Map<String, String>) =
                ApprovalCopy.render(NotificationTemplate.PAYMENT_RELEASE_FAILED, v, language).second

            assertThat(ReleaseFailureCopy.forCustomer(rendered(vars + ("reason" to "internal wording"))))
                .isEqualTo(rendered(vars))
        }
        assertThat(ReleaseFailureCopy.forCustomer("<p>internal wording</p>"))
            .contains("No money has left the account")
            .doesNotContain("internal wording")
    }

    @Test
    fun `get - unknown id is 404`(): Unit = runBlocking {
        coEvery { repo.findById(id) } returns null

        assertThat(resource.getNotification(id).status).isEqualTo(Response.Status.NOT_FOUND.statusCode)
    }

    @Test
    fun `list - the summary view never carries a body at all`(): Unit = runBlocking {
        coEvery {
            repo.pageAll(0, 20)
        } returns Pair(listOf(row(NotificationTemplate.OTP_CODE.name, "Your code is 271828")), 1L)

        val view = body(resource.listNotifications(0, 20, null))

        @Suppress("UNCHECKED_CAST")
        val items = view["items"] as List<Map<String, Any?>>
        assertThat(items.single()).doesNotContainKey("body")
        assertThat(view["total"]).isEqualTo(1L)
    }

    @Test
    fun `list - page size is clamped into 1_101 before it reaches the repository`(): Unit = runBlocking {
        coEvery { repo.pageAll(0, 101) } returns Pair(emptyList(), 0L)
        coEvery { repo.pageAll(0, 1) } returns Pair(emptyList(), 0L)

        resource.listNotifications(0, 5_000, null)
        resource.listNotifications(0, 0, null)

        coVerify(exactly = 1) { repo.pageAll(0, 101) }
        coVerify(exactly = 1) { repo.pageAll(0, 1) }
    }

    @Test
    fun `list - a partyId routes to the party-scoped query, not the unscoped one`(): Unit = runBlocking {
        coEvery { repo.pageByParty(partyId, 2, 20) } returns Triple(emptyList(), 0L, 0L)

        resource.listNotifications(2, 20, partyId)

        coVerify(exactly = 1) { repo.pageByParty(partyId, 2, 20) }
        coVerify(exactly = 0) { repo.pageAll(any(), any()) }
    }

    @Test
    fun `party list reports the exact unread count beyond the current page`(): Unit = runBlocking {
        coEvery { repo.pageByParty(partyId, 0, 20) } returns Triple(emptyList(), 135L, 42L)

        val view = body(resource.listNotifications(0, 20, partyId))

        assertThat(view["total"]).isEqualTo(135L)
        assertThat(view["unreadCount"]).isEqualTo(42L)
    }

    @Test
    fun `party keyset list uses strict before key and retains exact counts`(): Unit = runBlocking {
        val before = java.time.Instant.parse("2026-10-08T10:00:00Z")
        val beforeId = UUID.randomUUID()
        coEvery { repo.pageByPartyBefore(partyId, before, beforeId, 20) } returns
            Triple(emptyList(), 135L, 42L)

        val view = body(resource.listNotifications(0, 20, partyId, before.toString(), beforeId))

        assertThat(view["total"]).isEqualTo(135L)
        assertThat(view["unreadCount"]).isEqualTo(42L)
        assertThat(view["pageMode"]).isEqualTo("KEYSET")
        coVerify(exactly = 1) { repo.pageByPartyBefore(partyId, before, beforeId, 20) }
        coVerify(exactly = 0) { repo.pageByParty(any(), any(), any()) }
    }

    @Test
    fun `markRead - missing partyId is 400 and the update is never attempted`(): Unit = runBlocking {
        val response = resource.markRead(id, null)

        assertThat(response.status).isEqualTo(Response.Status.BAD_REQUEST.statusCode)
        coVerify(exactly = 0) { repo.markRead(any(), any()) }
    }

    @Test
    fun `markRead - another party's row is a 404 with no existence oracle`(): Unit = runBlocking {
        coEvery { repo.markRead(id, partyId) } returns false

        val response = resource.markRead(id, partyId)

        assertThat(response.status).isEqualTo(Response.Status.NOT_FOUND.statusCode)
        assertThat(body(response)["message"]).isEqualTo("Notification not found")
    }

    @Test
    fun `markAllRead - requires a partyId and otherwise reports how many flipped`(): Unit = runBlocking {
        assertThat(resource.markAllRead(null).status).isEqualTo(Response.Status.BAD_REQUEST.statusCode)

        coEvery { repo.markAllRead(partyId) } returns 3

        assertThat(body(resource.markAllRead(partyId))["marked"]).isEqualTo(3)
    }
}
