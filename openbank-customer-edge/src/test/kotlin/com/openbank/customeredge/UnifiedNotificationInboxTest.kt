// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge

import com.openbank.customeredge.infrastructure.rest.ActingForResolver
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UnifiedNotificationInbox
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.jboss.logging.MDC
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLFactory
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class UnifiedNotificationInboxTest {
    private val mapper = ObjectMapper()
    private val human = UUID.randomUUID()
    private val company = UUID.randomUUID()
    private val stranger = UUID.randomUUID()

    @Test
    fun `merges person and company chronologically with their origin and exact unread count`() {
        val upstream = mockk<UpstreamClient>()
        every {
            upstream.get("http://notifications/api/v1/notifications?partyId=$human&page=0&size=3", human.toString())
        } returns
            page(human, "2026-10-08T09:00:00Z", 1)
        every {
            upstream.get("http://notifications/api/v1/notifications?partyId=$company&page=0&size=3", company.toString())
        } returns
            page(company, "2026-10-08T10:00:00Z", 2)

        val response = UnifiedNotificationInbox(
            upstream,
            mapper,
            "http://notifications",
        ).list(listOf(human, company), 2)
        assertThat(response.status).isEqualTo(200)
        val body = mapper.readTree(response.entity as String)
        assertThat(body.path("items").values().map { it.path("partyId").asText() })
            .containsExactly(company.toString(), human.toString())
        assertThat(body.path("total").asInt()).isEqualTo(2)
        assertThat(body.path("unreadCount").asInt()).isEqualTo(3)
        assertThat(body.path("items").first().path("sentAt").isNull).isTrue()
        assertThat(body.path("items").first().path("readAt").isNull).isTrue()
    }

    @Test
    fun `fractional second sorts after whole second even when limit is one`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), human.toString()) } returns page(human, "2026-10-08T10:00:00Z", 1)
        every { upstream.get(any(), company.toString()) } returns page(company, "2026-10-08T10:00:00.500Z", 1)
        val response = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
            .list(listOf(human, company), 1)
        assertThat(response.status).isEqualTo(200)
        assertThat(mapper.readTree(response.entity as String).path("items").first().path("partyId").asText())
            .isEqualTo(company.toString())
    }

    @Test
    fun `malformed timestamp fails the whole aggregate closed`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), human.toString()) } returns page(human, "not-an-instant", 1)
        every { upstream.get(any(), company.toString()) } returns page(company, "2026-10-08T10:00:00Z", 1)
        val response = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
            .list(listOf(human, company), 1)
        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity.toString()).doesNotContain(company.toString())
    }

    @Test
    fun `silent upstream reaches the actual aggregate timeout without unbounded fanout`() {
        val calls = AtomicInteger()
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            calls.incrementAndGet()
            Thread.sleep(5_000)
            page(UUID.fromString(secondArg()), "2026-10-08T10:00:00Z", 1)
        }
        val started = System.nanoTime()
        val response = UnifiedNotificationInbox(
            upstream,
            mapper,
            "http://notifications",
            TimeUnit.MILLISECONDS.toNanos(100),
        ).list(List(200) { UUID.randomUUID() }, 20)
        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity).isEqualTo(mapOf("code" to "NOTIFICATIONS_UNAVAILABLE"))
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_000)
        assertThat(calls.get()).isLessThanOrEqualTo(16)
        // Cancellation does not join in-flight workers. The separate controlled-expiry test
        // establishes no further adapter work after all initial entries and stub-exit acks.
    }

    @Test
    fun `expired aggregate cancels initial feeds without reading the remaining inventory`() {
        val initialEntries = CountDownLatch(16)
        val releaseOne = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val exited = CountDownLatch(16)
        val calls = AtomicInteger()
        val now = AtomicLong()
        val budget = TimeUnit.SECONDS.toNanos(10)
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            val position = calls.incrementAndGet()
            initialEntries.countDown()
            try {
                if (position == 1) {
                    check(releaseOne.await(5, TimeUnit.SECONDS)) { "first feed was not released" }
                    page(UUID.fromString(secondArg()), "2026-10-08T10:00:00Z", 1)
                } else {
                    check(blocked.await(5, TimeUnit.SECONDS)) { "initial feed was not cancelled" }
                    error("blocked feed must be interrupted by aggregate cancellation")
                }
            } finally {
                exited.countDown()
            }
        }
        val caller = Executors.newSingleThreadExecutor()
        try {
            val result = caller.submit<Response> {
                UnifiedNotificationInbox(upstream, mapper, "http://notifications", budget, now::get)
                    .list(List(200) { UUID.randomUUID() }, 20)
            }
            // Prime all initial calls before expiring the virtual clock. An entry counter after
            // cancel is not a submission counter: a descheduled, already-running task can reach
            // a MockK answer later. No arbitrary post-return sleep can establish worker exit.
            assertThat(initialEntries.await(5, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(16)
            assertThat(result.isDone).isFalse()
            now.set(budget)
            val expiredAt = System.nanoTime()
            // A valid completed page wakes the completion loop after expiry. It must not be
            // returned partially or replenish the remaining 184 feeds.
            releaseOne.countDown()
            val response = result.get(2, TimeUnit.SECONDS)
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - expiredAt)).isLessThan(2_000)
            assertThat(response.status).isEqualTo(502)
            assertThat(response.entity).isEqualTo(mapOf("code" to "NOTIFICATIONS_UNAVAILABLE"))
            // These acknowledgements belong to interruptible test stubs, not a guarantee that
            // production HTTP cancellation joins an exchange or retracts a request already sent.
            assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue()
            assertThat(calls.get()).isEqualTo(16)
        } finally {
            releaseOne.countDown()
            blocked.countDown()
            caller.shutdownNow()
            check(caller.awaitTermination(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `one failed party feed returns no partial content`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(match { it.contains("partyId=$human") }, human.toString()) } returns
            page(human, "2026-10-08T09:00:00Z", 1)
        every { upstream.get(match { it.contains("partyId=$company") }, company.toString()) } returns
            Response.status(503).build()

        val response = UnifiedNotificationInbox(
            upstream,
            mapper,
            "http://notifications",
        ).list(listOf(human, company), 20)
        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity.toString()).doesNotContain(human.toString())
    }

    @Test
    fun `a party-mismatched upstream row is never returned to another profile`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), human.toString()) } returns page(company, "2026-10-08T09:00:00Z", 1)
        val response = UnifiedNotificationInbox(upstream, mapper, "http://notifications").list(listOf(human), 20)
        assertThat(response.status).isEqualTo(502)
        assertThat(response.entity.toString()).doesNotContain(company.toString())
    }

    @Test
    fun `more than twenty companies still produce a complete inbox`() {
        val companies = List(24) { UUID.randomUUID() }
        val parties = listOf(human) + companies
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            val party = UUID.fromString(secondArg<String>())
            page(party, "2026-10-08T09:00:00Z", 1)
        }
        val response = UnifiedNotificationInbox(upstream, mapper, "http://notifications").list(parties, 20)
        assertThat(response.status).isEqualTo(200)
        val body = mapper.readTree(response.entity as String)
        assertThat(body.path("total").asInt()).isEqualTo(parties.size)
        assertThat(body.path("unreadCount").asInt()).isEqualTo(parties.size)
        assertThat(body.path("items").size()).isEqualTo(20)
        verify(exactly = parties.size) { upstream.get(any(), any()) }
    }

    @Test
    fun `synthetic requests keep upstream reads on the tainted request thread`() {
        val upstream = mockk<UpstreamClient>()
        val callerThread = Thread.currentThread().threadId()
        val observedThreads = java.util.Collections.synchronizedList(mutableListOf<Long>())
        every { upstream.get(any(), any(), any()) } answers {
            observedThreads += Thread.currentThread().threadId()
            page(UUID.fromString(secondArg()), "2026-10-08T09:00:00Z", 1)
        }
        MDC.put("synthetic", "true")
        try {
            val response = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
                .list(listOf(human, company), 20)
            assertThat(response.status).isEqualTo(200)
            assertThat(observedThreads).containsExactly(callerThread, callerThread)
        } finally {
            MDC.remove("synthetic")
        }
    }

    @Test
    fun `synthetic sequential reads shrink their per-call timeout within one deadline`() {
        // Virtual ticker: each upstream read "takes" 60 ms of a 100 ms budget without sleeping,
        // so the assertion is about the computed per-call timeouts, not scheduler latency.
        val now = java.util.concurrent.atomic.AtomicLong()
        val upstream = mockk<UpstreamClient>()
        val budgets = mutableListOf<Long>()
        every { upstream.get(any(), any(), any()) } answers {
            val budget = thirdArg<Long>()
            budgets += budget
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(minOf(60, budget)))
            if (budget < 60) {
                Response.status(502).build()
            } else {
                page(UUID.fromString(secondArg()), "2026-10-08T09:00:00Z", 1)
            }
        }
        MDC.put("synthetic", "true")
        try {
            val response = UnifiedNotificationInbox(
                upstream,
                mapper,
                "http://notifications",
                TimeUnit.MILLISECONDS.toNanos(100),
                now::get,
            ).list(listOf(human, company, stranger), 20)
            assertThat(response.status).isEqualTo(502)
            assertThat(budgets).containsExactly(100L, 40L)
        } finally {
            MDC.remove("synthetic")
        }
    }

    @Test
    fun `concurrent inbox requests reuse a bounded worker pool`() {
        val parties = List(20) { UUID.randomUUID() }
        val pooledThreads = java.util.Collections.synchronizedSet(mutableSetOf<Long>())
        val active = java.util.concurrent.atomic.AtomicInteger()
        val peak = java.util.concurrent.atomic.AtomicInteger()
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers {
            if (Thread.currentThread().name == "unified-notification-feed") {
                pooledThreads += Thread.currentThread().threadId()
            }
            peak.accumulateAndGet(active.incrementAndGet()) { previous, current -> maxOf(previous, current) }
            try {
                Thread.sleep(10)
                page(UUID.fromString(secondArg()), "2026-10-08T09:00:00Z", 1)
            } finally {
                active.decrementAndGet()
            }
        }
        val callers = java.util.concurrent.Executors.newFixedThreadPool(12)
        try {
            val inbox = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
            val responses = List(12) { callers.submit<Response> { inbox.list(parties, 20) } }.map { it.get() }
            assertThat(responses.map { it.status }).containsOnly(200)
            assertThat(pooledThreads.size).isBetween(1, 16)
            assertThat(peak.get()).isLessThanOrEqualTo(16)
            responses.forEach { response ->
                val body = mapper.readTree(response.entity as String)
                assertThat(body.path("total").asInt()).isEqualTo(parties.size)
                assertThat(body.path("unreadCount").asInt()).isEqualTo(parties.size)
            }
        } finally {
            callers.shutdownNow()
        }
    }

    @Test
    fun `foreign party filter is refused before any notification read`() {
        val upstream = mockk<UpstreamClient>()
        val resource = resource(upstream)
        val response = resource.listUnifiedNotifications(20, stranger)
        assertThat(response.status).isEqualTo(403)
        verify(exactly = 0) { upstream.get(match { it.startsWith("http://notifications") }, any()) }
    }

    @Test
    fun `authorized company filter reads only that company's feed`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), company.toString()) } returns page(company, "2026-10-08T09:00:00Z", 1)
        val response = resource(upstream).listUnifiedNotifications(20, company)
        assertThat(response.status).isEqualTo(200)
        verify(exactly = 1) { upstream.get(any(), company.toString()) }
        verify(exactly = 0) { upstream.get(any(), human.toString()) }
    }

    @Test
    fun `explicit company origin authorizes detail and mark read independent of selected profile`() {
        val id = UUID.randomUUID()
        val upstream = mockk<UpstreamClient>()
        every {
            upstream.get("http://notifications/api/v1/notifications/$id/self?partyId=$company", company.toString())
        } returns Response.ok(
            """{"id":"$id","partyId":"$company","body":"message","createdAt":"2026-10-08T10:00:00Z"}""",
        ).build()
        every {
            upstream.patch("http://notifications/api/v1/notifications/$id/read?partyId=$company", company.toString())
        } returns Response.noContent().build()
        val resource = resource(upstream)
        val detail = resource.getNotification(id, company)
        assertThat(detail.status).isEqualTo(200)
        assertThat(mapper.readTree(detail.entity.toString()).path("partyId").asText()).isEqualTo(company.toString())
        assertThat(resource.markNotificationRead(id, company).status).isEqualTo(204)
    }

    @Test
    fun `party-scoped detail only exposes valid proposal IDs for MCP payment drafts`() {
        val id = UUID.randomUUID()
        val proposalId = UUID.randomUUID()
        val upstream = mockk<UpstreamClient>()
        val resource = resource(upstream)
        for ((template, target, expected) in listOf(
            Triple("MCP_PAYMENT_DRAFT", proposalId.toString(), proposalId.toString()),
            Triple("MCP_PAYMENT_DRAFT", "1-2-3-4-5", null),
            Triple("PAYMENT_APPROVAL", proposalId.toString(), null),
        )) {
            every {
                upstream.get("http://notifications/api/v1/notifications/$id/self?partyId=$company", company.toString())
            } returns Response.ok(
                """{"id":"$id","partyId":"$company","template":"$template","proposalId":"$target"}""",
            ).build()
            val detail = resource.getNotification(id, company)
            assertThat(detail.status).isEqualTo(200)
            assertThat(mapper.readTree(detail.entity.toString()).get("proposalId")?.asText()).isEqualTo(expected)
        }
    }

    @Test
    fun `foreign origin is refused before detail or mark read upstream calls`() {
        val upstream = mockk<UpstreamClient>()
        val resource = resource(upstream)
        val id = UUID.randomUUID()
        assertThatThrownBy { resource.getNotification(id, stranger) }.isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { resource.markNotificationRead(id, stranger) }.isInstanceOf(ForbiddenException::class.java)
        verify(exactly = 0) { upstream.get(match { it.startsWith("http://notifications") }, any()) }
        verify(exactly = 0) { upstream.patch(any(), any()) }
    }

    @Test
    fun `explicit company detail refuses a row belonging to another profile`() {
        val id = UUID.randomUUID()
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), company.toString()) } returns Response.ok(
            """{"id":"$id","partyId":"$stranger","body":"private"}""",
        ).build()
        val response = resource(upstream).getNotification(id, company)
        assertThat(response.status).isEqualTo(403)
        assertThat(response.entity.toString()).doesNotContain("private")
    }

    @Test
    fun `unavailable mandate inventory refuses explicit company action`() {
        val upstream = mockk<UpstreamClient>()
        val resolver = mockk<ActingForResolver>()
        val resource = resource(upstream, resolver)
        every { resolver.profilesOfStrict(human) } throws ServiceUnavailableException("down")
        assertThatThrownBy { resource.getNotification(UUID.randomUUID(), company) }
            .isInstanceOf(ServiceUnavailableException::class.java)
        verify(exactly = 0) { upstream.get(match { it.startsWith("http://notifications") }, any()) }
    }

    @Test
    fun `published unified response declares origin and count fields`() {
        val spec = ObjectMapper(YAMLFactory())
            .readTree(requireNotNull(javaClass.getResource("/openapi.yaml")).readText())
        val schema = spec.path("paths").path("/notifications/unified").path("get")
            .path("responses").path("200").path("content").path("application/json").path("schema")
        assertThat(schema.path("required").values().map { it.asText() })
            .contains("items", "total", "unreadCount", "size", "page")
        assertThat(schema.path("properties").path("items").path("items").path("required").values().map { it.asText() })
            .contains("id", "partyId", "createdAt")
        val itemProperties = schema.path("properties").path("items").path("items").path("properties")
        val personalProperties = spec.path("components").path("schemas").path("PersonalNotificationSummary")
            .path("properties")
        val detailProperties = spec.path("paths").path("/notifications/{id}").path("get")
            .path("responses").path("200").path("content").path("application/json").path("schema").path("properties")
        for (properties in listOf(itemProperties, personalProperties, detailProperties)) {
            assertThat(properties.path("proposalId").path("format").asText()).isEqualTo("uuid")
        }
        for (field in listOf("sentAt", "readAt")) {
            assertThat(itemProperties.path(field).path("type").values().map { it.asText() }).contains("string", "null")
        }
        for (route in listOf("/notifications/{id}", "/notifications/{id}/read")) {
            val method = if (route.endsWith("read")) "patch" else "get"
            assertThat(
                spec.path("paths").path(route).path(method).path("parameters").values().map {
                    it.path("name").asText()
                },
            )
                .contains("partyId")
        }
    }

    @Test
    fun `unavailable mandate inventory refuses a misleading personal-only inbox`() {
        val upstream = mockk<UpstreamClient>()
        val resolver = mockk<ActingForResolver>()
        val resource = resource(upstream, resolver)
        every { resolver.profilesOfStrict(human, any()) } throws ServiceUnavailableException("down")
        assertThatThrownBy { resource.listUnifiedNotifications(20, null) }
            .isInstanceOf(ServiceUnavailableException::class.java)
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `mandate inventory upstream read receives remaining aggregate budget`() {
        val upstream = mockk<UpstreamClient>()
        var timeoutMs = Long.MAX_VALUE
        every { upstream.get(any(), human.toString(), any()) } answers {
            timeoutMs = thirdArg()
            Response.status(503).build()
        }
        val resolver = ActingForResolver(upstream, mapper, Clock.systemUTC(), "http://party", true)
        val deadline = TimeUnit.MILLISECONDS.toNanos(100)
        assertThatThrownBy { resolver.profilesOfStrict(human, deadline) { TimeUnit.MILLISECONDS.toNanos(40) } }
            .isInstanceOf(ServiceUnavailableException::class.java)
        assertThat(timeoutMs).isEqualTo(60)
        verify(exactly = 1) { upstream.get(any(), human.toString(), 60) }
    }

    @Test
    fun `expired mandate inventory budget never starts an upstream read`() {
        for (elapsedMs in listOf(100L, 101L)) {
            val upstream = mockk<UpstreamClient>()
            val resolver = ActingForResolver(upstream, mapper, Clock.systemUTC(), "http://party", true)
            val deadline = TimeUnit.MILLISECONDS.toNanos(100)
            assertThatThrownBy {
                resolver.profilesOfStrict(human, deadline) { TimeUnit.MILLISECONDS.toNanos(elapsedMs) }
            }
                .isInstanceOf(ServiceUnavailableException::class.java)
            verify(exactly = 0) { upstream.get(any(), any(), any()) }
        }
    }

    private fun resource(upstream: UpstreamClient, resolver: ActingForResolver = mockk()): CustomerEdgeResource {
        every { resolver.resolve(human, null) } returns human
        every { resolver.profilesOfStrict(human) } returns listOf(mapOf("partyId" to company))
        every { resolver.profilesOfStrict(human, any()) } returns listOf(mapOf("partyId" to company))
        return CustomerEdgeResource(
            upstream,
            mockk(relaxed = true),
            inMemoryPaymentSessionStore(),
            mockk(relaxed = true),
            mockk(relaxed = true),
            Clock.systemUTC(),
        ).apply {
            partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
            actingForResolver = resolver
            jwt = mockk {
                every { getClaim<String>("party_id") } returns human.toString()
                every { subject } returns human.toString()
            }
            objectMapper = mapper
            notificationServiceUrl = "http://notifications"
        }
    }

    @Test
    fun `a full page issues a cursor and the cursor page reads strictly older keyset rows`() {
        val upstream = mockk<UpstreamClient>()
        val newer = UUID.randomUUID()
        val older = UUID.randomUUID()
        every { upstream.get(match { !it.contains("before") }, human.toString()) } returns rows(
            human,
            listOf(newer to "2026-10-08T10:00:00Z", older to "2026-10-08T09:00:00Z"),
        )
        val inbox = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
        val first = mapper.readTree(inbox.list(listOf(human), 1).entity as String)
        assertThat(first.path("items").values().map { it.path("id").asText() }).containsExactly(newer.toString())
        val cursor = first.path("nextCursor").asText()
        assertThat(cursor).isNotBlank()

        every {
            upstream.get(
                "http://notifications/api/v1/notifications?partyId=$human&page=0&size=2" +
                    "&beforeCreatedAt=2026-10-08T10:00:00Z&beforeId=$newer",
                human.toString(),
            )
        } returns rows(human, listOf(older to "2026-10-08T09:00:00Z"), keyset = true)
        val second = mapper.readTree(inbox.list(listOf(human), 1, cursor).entity as String)
        assertThat(second.path("items").values().map { it.path("id").asText() }).containsExactly(older.toString())
        assertThat(second.path("nextCursor").isNull).isTrue()
    }

    @Test
    fun `a cursor page from a provider that does not confirm keyset mode fails closed`() {
        val upstream = mockk<UpstreamClient>()
        val newer = UUID.randomUUID()
        every { upstream.get(match { !it.contains("before") }, human.toString()) } returns rows(
            human,
            listOf(newer to "2026-10-08T10:00:00Z", UUID.randomUUID() to "2026-10-08T09:00:00Z"),
        )
        val inbox = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
        val cursor = mapper.readTree(inbox.list(listOf(human), 1).entity as String).path("nextCursor").asText()
        // An old provider ignores before* and returns the first offset page again.
        every { upstream.get(match { it.contains("before") }, human.toString()) } returns rows(
            human,
            listOf(UUID.randomUUID() to "2026-10-08T09:00:00Z"),
        )
        assertThat(inbox.list(listOf(human), 1, cursor).status).isEqualTo(502)
    }

    @Test
    fun `a keyset row not older than the cursor fails closed`() {
        val upstream = mockk<UpstreamClient>()
        val newer = UUID.randomUUID()
        every { upstream.get(match { !it.contains("before") }, human.toString()) } returns rows(
            human,
            listOf(newer to "2026-10-08T10:00:00Z", UUID.randomUUID() to "2026-10-08T09:00:00Z"),
        )
        val inbox = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
        val cursor = mapper.readTree(inbox.list(listOf(human), 1).entity as String).path("nextCursor").asText()
        every { upstream.get(match { it.contains("before") }, human.toString()) } returns rows(
            human,
            listOf(newer to "2026-10-08T10:00:00Z"),
            keyset = true,
        )
        assertThat(inbox.list(listOf(human), 1, cursor).status).isEqualTo(502)
    }

    @Test
    fun `a malformed or foreign-profile cursor is a client error before any read`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), human.toString()) } returns rows(
            human,
            listOf(UUID.randomUUID() to "2026-10-08T10:00:00Z", UUID.randomUUID() to "2026-10-08T09:00:00Z"),
        )
        val inbox = UnifiedNotificationInbox(upstream, mapper, "http://notifications")
        val humanCursor = mapper.readTree(inbox.list(listOf(human), 1).entity as String).path("nextCursor").asText()

        assertThatThrownBy { inbox.list(listOf(human), 1, "not-a-cursor") }
            .isInstanceOf(jakarta.ws.rs.BadRequestException::class.java)
        assertThatThrownBy { inbox.list(listOf(human, company), 1, humanCursor) }
            .isInstanceOf(jakarta.ws.rs.BadRequestException::class.java)
        verify(exactly = 0) { upstream.get(any(), company.toString()) }
    }

    private fun rows(party: UUID, items: List<Pair<UUID, String>>, keyset: Boolean = false): Response {
        val nodes = items.joinToString(",") { (id, at) -> """{"id":"$id","partyId":"$party","createdAt":"$at"}""" }
        val mode = if (keyset) ""","pageMode":"KEYSET"""" else ""
        return Response.ok("""{"items":[$nodes],"total":${items.size},"unreadCount":0$mode}""").build()
    }

    private fun page(party: UUID, createdAt: String, unread: Int): Response = Response.ok(
        """{"items":[{"id":"${UUID.randomUUID()}","partyId":"$party","createdAt":"$createdAt","sentAt":null,"readAt":null}],"total":1,"unreadCount":$unread}""",
    ).build()
}
