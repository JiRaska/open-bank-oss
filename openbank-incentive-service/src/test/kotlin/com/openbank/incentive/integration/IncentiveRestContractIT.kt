// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.integration

import com.openbank.incentive.infrastructure.outbox.IncentiveOutboxDispatcher
import com.openbank.incentive.infrastructure.persistence.OutboxEntities
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.persistence.outbox.SentOutboxRetention
import com.openbank.libs.testing.containers.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.test.security.oidc.OidcTestSecurityIdentityAugmentor
import io.quarkus.vertx.VertxContextSupport
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.mutiny.coroutines.asUni
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.eclipse.microprofile.reactive.messaging.Message
import org.eclipse.microprofile.reactive.messaging.spi.Connector
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.hasKey
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.notNullValue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_incentive_it")],
)
@QuarkusTestResource(IncentiveRestContractIT.InMemoryKafkaResource::class)
// #12448: customer-incentive calls are admitted only from customer-edge's own service-account token.
@TestSecurity(user = "maker@openbank.test", roles = ["ROLE_OPERATOR", "ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
        Claim(key = "azp", value = "openbank-edge"),
        Claim(key = "preferred_username", value = "service-account-openbank-edge"),
    ],
)
class IncentiveRestContractIT {
    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("incentive-events-out")

        override fun stop() = InMemoryConnector.clear()
    }

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var testIdentity: TestIdentityAssociation

    @Inject lateinit var meterRegistry: MeterRegistry

    @Inject lateinit var dispatcher: IncentiveOutboxDispatcher

    @Inject lateinit var outbox: OutboxEntities

    @Inject
    @Connector("smallrye-in-memory")
    lateinit var connector: InMemoryConnector

    @Suppress("LongMethod")
    @Test
    fun `published inventory reserves once under concurrency then releases commits and expires`() {
        useStaffIdentity("maker@openbank.test")
        val publicationsBefore = meterRegistry.counter("openbank.incentive.offers.published").count()
        val effectiveFrom = Instant.now().minusSeconds(60)
        val expiresAt = Instant.now().plusSeconds(86_400)
        val offerId = Given {
            contentType("application/json")
            body(
                """{
                    "name":"summer-current-account",
                    "version":1,
                    "productScope":["current-account"],
                    "effectiveFrom":"$effectiveFrom",
                    "expiresAt":"$expiresAt",
                    "totalLimit":10,
                    "perPartyLimit":2,
                    "stackingPolicy":"EXCLUSIVE"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/incentives/offers") } Then {
            statusCode(201)
            body("status", equalTo("DRAFT"))
        } Extract { path<String>("ref.id") }

        When { get("/api/v1/incentives/offers") } Then {
            statusCode(200)
            body("items.ref.id", not(hasItem(offerId)))
        }

        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/offers/$offerId/publish") }
            .Then {
                statusCode(409)
                body("error", equalTo("offer is not pending approval"))
                body("code", equalTo("INCENTIVE_CONFLICT"))
                body("type", equalTo("urn:openbank:error:incentive-conflict"))
                body("title", equalTo("The incentive request conflicts with the current state"))
                body("status", equalTo(409))
                body("detail", equalTo("offer is not pending approval"))
                body("message", equalTo("offer is not pending approval"))
                body("retryable", equalTo(false))
                body("instance", notNullValue())
                body("correlationId", notNullValue())
                body("traceId", notNullValue())
                body("timestamp", notNullValue())
            }
        assertThat(meterRegistry.counter("openbank.incentive.offers.published").count())
            .isEqualTo(publicationsBefore)

        Given {
            contentType("application/json")
            body("""{"codes":["SUMMER-0001","SUMMER-0002","SUMMER-0003","SUMMER-0004"]}""")
        } When { post("/api/v1/incentives/offers/$offerId/codes") } Then {
            statusCode(201)
            body("imported", equalTo(4))
        }

        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/offers/$offerId/submit") }
            .Then {
                statusCode(200)
                body("status", equalTo("PENDING_APPROVAL"))
            }
        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/offers/$offerId/publish") }
            .Then { statusCode(409) }
        assertThat(meterRegistry.counter("openbank.incentive.offers.published").count())
            .isEqualTo(publicationsBefore)

        useStaffIdentity("checker@openbank.test")
        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/offers/$offerId/publish") }
            .Then {
                statusCode(200)
                body("status", equalTo("PUBLISHED"))
            }
        assertThat(meterRegistry.counter("openbank.incentive.offers.published").count())
            .isEqualTo(publicationsBefore + 1.0)

        When { get("/api/v1/incentives/offers/$offerId") } Then {
            statusCode(200)
            body("ref.id", equalTo(offerId))
            body("ref.name", equalTo("summer-current-account"))
            body("ref.version", equalTo(1))
            body("status", equalTo("PUBLISHED"))
        }
        When { get("/api/v1/incentives/offers") } Then {
            statusCode(200)
            body("items.ref.id", hasItem(offerId))
            body("items.find { it.ref.id == '$offerId' }.status", equalTo("PUBLISHED"))
        }

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        val futures = (1..6).map {
            pool.submit(
                Callable {
                    start.await()
                    Given {
                        contentType("application/json")
                        header("Idempotency-Key", "checkout-$offerId")
                        body("""{"code":"SUMMER-0001","partyRef":"party-1","productRef":"current-account"}""")
                    } When { post("/api/v1/incentives/offers/$offerId/reservations") } Then {
                        statusCode(201)
                        body("$", not(hasKey("codeDigest")))
                    } Extract { path<String>("id") }
                },
            )
        }
        start.countDown()
        val ids = futures.map { it.get() }
        pool.shutdown()
        assertThat(ids.toSet()).hasSize(1)
        assertThat(count("select count(*) from promo_reservation where offer_id = '$offerId'")).isEqualTo(1)

        useEdgeIdentity()
        val customerParty = java.util.UUID.randomUUID()
        val attributionRef = java.util.UUID.randomUUID()
        Given {
            contentType("application/json")
            header("Idempotency-Key", "customer-claim-$offerId")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/customer-incentives/offers/$offerId/reservations") } Then {
            statusCode(400)
        }

        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            header("Idempotency-Key", "spoofed-party-$offerId")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef",
                    "partyRef":"spoofed-party"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/customer-incentives/offers/$offerId/reservations") } Then {
            statusCode(400)
        }

        val attributedId = Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            header("Idempotency-Key", "customer-claim-$offerId")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/customer-incentives/offers/$offerId/reservations") } Then {
            statusCode(201)
            body("attributionRef", equalTo(attributionRef.toString()))
            body("$", not(hasKey("partyRef")))
            body("$", not(hasKey("idempotencyKey")))
            body("$", not(hasKey("codeDigest")))
        } Extract { path<String>("id") }
        // An offer this service does not hold is a 404, even when the request's attributionRef has
        // already been reserved (it has, one call above). The conflict check used to run first, so
        // this answered 409 and the 404 branch was unreachable — which broke customer-edge's
        // *POST an attributed customer reservation for an offer the bank does not hold* pact and,
        // because can-i-deploy fails closed on one contract regression, every auto-deploy run
        // (issue #9794). Asserted HERE rather than as its own @Test so the already-reserved
        // attribution is real state rather than a fixture: with the fix reverted this line is the
        // one that goes red.
        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            header("Idempotency-Key", "customer-claim-missing-offer")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef"
                }
                """.trimIndent(),
            )
        } When {
            post("/api/v1/customer-incentives/offers/${java.util.UUID.randomUUID()}/reservations")
        } Then {
            statusCode(404)
            body("error", equalTo("offer not found"))
            body("code", equalTo("INCENTIVE_NOT_FOUND"))
            body("type", equalTo("urn:openbank:error:incentive-not-found"))
            body("title", equalTo("The incentive resource does not exist"))
            body("status", equalTo(404))
            body("detail", equalTo("offer not found"))
            body("message", equalTo("offer not found"))
            body("retryable", equalTo(false))
            body("instance", notNullValue())
            body("correlationId", notNullValue())
            body("traceId", notNullValue())
            body("timestamp", notNullValue())
        }

        assertThat(string("select party_ref from promo_reservation where id = '$attributedId'"))
            .isEqualTo(customerParty.toString())
        assertThat(string("select attribution_ref::text from promo_reservation where id = '$attributedId'"))
            .isEqualTo(attributionRef.toString())
        assertThat(
            count(
                """select count(*) from incentive_outbox where aggregate_id = '$attributedId'
                    and event_type = 'incentive.reservation.created.v2'
                    and payload::jsonb ->> 'attributionRef' = '$attributionRef'
                    and payload::jsonb -> 'offerRef' ->> 'id' = '$offerId'
                    and not (payload::jsonb ?| array['partyRef','code','codeDigest'])
                """.trimIndent(),
            ),
        ).isEqualTo(1)

        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            header("Idempotency-Key", "customer-claim-$offerId")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/customer-incentives/offers/$offerId/reservations") } Then {
            statusCode(201)
            body("id", equalTo(attributedId))
        }

        execute(
            """
            update promo_reservation
            set reserved_at = now() - interval '3 seconds', expires_at = now() - interval '1 second'
            where id = '$attributedId'
            """.trimIndent(),
        )
        useStaffIdentity("checker@openbank.test")
        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/maintenance/expire") }
            .Then { statusCode(200) }
        assertThat(string("select status from promo_reservation where id = '$attributedId'"))
            .isEqualTo("RESERVED")
        assertThat(
            count(
                """select count(*) from incentive_outbox where aggregate_id = '$attributedId'
                    and event_type = 'incentive.reservation.expired.v2'
                """.trimIndent(),
            ),
        ).isZero()

        useEdgeIdentity()
        val qualifiedAt = Instant.now().minusSeconds(2)
        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            body(
                """{"productRef":"current-account","qualifiedAt":"$qualifiedAt","partyRef":"spoofed"}""",
            )
        } When { post("/api/v1/customer-incentives/reservations/$attributedId/commit") } Then {
            statusCode(400)
        }
        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", java.util.UUID.randomUUID().toString())
            body("""{"productRef":"current-account","qualifiedAt":"$qualifiedAt"}""")
        } When { post("/api/v1/customer-incentives/reservations/$attributedId/commit") } Then {
            statusCode(404)
        }
        repeat(2) {
            Given {
                contentType("application/json")
                header("X-Customer-Party-Id", customerParty.toString())
                body("""{"productRef":"current-account","qualifiedAt":"$qualifiedAt"}""")
            } When { post("/api/v1/customer-incentives/reservations/$attributedId/commit") } Then {
                statusCode(200)
                body("status", equalTo("COMMITTED"))
                body("attributionRef", equalTo(attributionRef.toString()))
                body("$", not(hasKey("partyRef")))
            }
        }
        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            body("""{"productRef":"current-account"}""")
        } When { post("/api/v1/customer-incentives/reservations/$attributedId/release") } Then {
            statusCode(409)
        }
        assertThat(
            count(
                """select count(*) from incentive_outbox where aggregate_id = '$attributedId'
                    and event_type = 'incentive.reservation.committed.v2'
                """.trimIndent(),
            ),
        ).isEqualTo(1)

        Given {
            contentType("application/json")
            header("X-Customer-Party-Id", customerParty.toString())
            header("Idempotency-Key", "second-key-$offerId")
            body(
                """{
                    "code":"SUMMER-0004",
                    "productRef":"current-account",
                    "attributionRef":"$attributionRef"
                }
                """.trimIndent(),
            )
        } When { post("/api/v1/customer-incentives/offers/$offerId/reservations") } Then {
            statusCode(409)
        }
        assertThat(string("select digest from promo_code_inventory where offer_id = '$offerId' limit 1"))
            .doesNotContain("SUMMER")

        useStaffIdentity("checker@openbank.test")
        Given {
            contentType("application/json")
            header("Idempotency-Key", "checkout-$offerId")
            body("""{"code":"SUMMER-0002","partyRef":"party-2","productRef":"current-account"}""")
        } When { post("/api/v1/incentives/offers/$offerId/reservations") } Then {
            statusCode(409)
        }
        assertThat(count("select count(*) from promo_reservation where offer_id = '$offerId'")).isEqualTo(2)

        val firstId = ids.toSet().single()
        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/reservations/$firstId/release") }
            .Then {
                statusCode(200)
                body("status", equalTo("RELEASED"))
            }

        val committedId = Given {
            contentType("application/json")
            header("Idempotency-Key", "checkout-commit-$offerId")
            body("""{"code":"SUMMER-0002","partyRef":"party-1","productRef":"current-account"}""")
        } When { post("/api/v1/incentives/offers/$offerId/reservations") } Then {
            statusCode(201)
        } Extract { path<String>("id") }

        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/reservations/$committedId/commit") }
            .Then {
                statusCode(200)
                body("status", equalTo("COMMITTED"))
            }
        Given { contentType("application/json") }
            .When { post("/api/v1/incentives/reservations/$committedId/release") }
            .Then { statusCode(409) }

        val expiringId = Given {
            contentType("application/json")
            header("Idempotency-Key", "checkout-expire-$offerId")
            body("""{"code":"SUMMER-0003","partyRef":"party-2","productRef":"current-account"}""")
        } When { post("/api/v1/incentives/offers/$offerId/reservations") } Then {
            statusCode(201)
        } Extract { path<String>("id") }
        execute(
            """
            update promo_reservation
            set reserved_at = now() - interval '2 seconds', expires_at = now() - interval '1 second'
            where id = '$expiringId'
            """.trimIndent(),
        )

        val expiryStart = CountDownLatch(1)
        val expiryPool = Executors.newFixedThreadPool(2)
        val expiryResults = (1..2).map {
            expiryPool.submit(
                Callable {
                    expiryStart.await()
                    Given { contentType("application/json") }
                        .When { post("/api/v1/incentives/maintenance/expire") }
                        .Then { statusCode(200) }
                        .Extract { path<Int>("expired") }
                },
            )
        }
        expiryStart.countDown()
        assertThat(expiryResults.sumOf { it.get() }).isEqualTo(1)
        expiryPool.shutdown()
        assertThat(string("select status from promo_reservation where id = '$expiringId'")).isEqualTo("EXPIRED")
        assertThat(
            count(
                """select count(*) from incentive_audit_event
                    where aggregate_id = '$expiringId' and event_type = 'incentive.reservation.expired.v1'
                """.trimIndent(),
            ),
        ).isEqualTo(1)
        assertThat(count("select count(*) from incentive_audit_event where actor in ('inventory','party-1','party-2')"))
            .isZero()
        assertThat(count("select count(*) from incentive_audit_event")).isGreaterThanOrEqualTo(7)
        assertThat(
            count("select count(*) from incentive_outbox"),
        ).isEqualTo(count("select count(*) from incentive_audit_event"))
        assertThat(
            count(
                """select count(*) from incentive_outbox
                    where payload::jsonb ?& array['eventId','correlationId','aggregateId','eventType','occurredAt']
                """.trimIndent(),
            ),
        ).isEqualTo(count("select count(*) from incentive_outbox"))

        val eventCount = count("select count(*) from incentive_outbox")
        drainOutbox()
        // Delivery to the in-memory sink is asynchronous: on a loaded machine the last ack can
        // land after dispatchForTest returns, so await the full batch instead of racing it.
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            @Suppress("UNCHECKED_CAST")
            val received = connector.sink<String>("incentive-events-out").received().map { it as Message<String> }
            assertThat(received)
                .describedAs(
                    string("select string_agg(status || ':' || coalesce(last_error, ''), ',') from incentive_outbox"),
                )
                .hasSize(eventCount.toInt())
        }
        @Suppress("UNCHECKED_CAST")
        val published = connector.sink<String>("incentive-events-out").received().map { it as Message<String> }
        published.forEach { message ->
            val metadata = message.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow()
            val eventId = message.payload.substringAfter("\"eventId\":\"").substringBefore('"')
            val aggregateId = message.payload.substringAfter("\"aggregateId\":\"").substringBefore('"')
            val eventType = message.payload.substringAfter("\"eventType\":\"").substringBefore('"')
            assertThat(metadata.key).isEqualTo(aggregateId)
            assertThat(header(metadata, OutboxKafkaHeaders.HEADER_EVENT_ID))
                .isEqualTo(eventId)
            assertThat(header(metadata, OutboxKafkaHeaders.HEADER_IDEMPOTENCY_KEY)).isEqualTo(eventId)
            assertThat(header(metadata, OutboxKafkaHeaders.HEADER_EVENT_TYPE)).isEqualTo(eventType)
            assertThat(eventType).isIn(CONTRACTED_EVENT_TYPES)
        }
        assertThat(count("select count(*) from incentive_outbox where status = 'SENT'")).isEqualTo(eventCount)
        drainOutbox()
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(connector.sink<String>("incentive-events-out").received()).hasSize(eventCount.toInt())
        }

        // A real attributed reservation generated these audit and outbox rows in one transaction.
        // Simulate the delivery age, then prove retention removes only delivery metadata: the
        // transition evidence and current business facts remain queryable by reservation id.
        execute(
            """update incentive_outbox set published_at = now() - interval '8 days'
                where aggregate_id = '$attributedId' and status = 'SENT'
            """.trimIndent(),
        )
        val retention: SentOutboxRetention = outbox
        assertThat(onVertxContext { retention.purgeSent(Duration.ofDays(7), 100, Instant.now()) })
            .isGreaterThanOrEqualTo(2)
        assertThat(count("select count(*) from incentive_outbox where aggregate_id = '$attributedId'"))
            .isZero()
        assertThat(
            count(
                """select count(*) from incentive_audit_event where aggregate_id = '$attributedId'
                    and event_type in ('incentive.reservation.created.v2', 'incentive.reservation.committed.v2')
                """.trimIndent(),
            ),
        ).isEqualTo(2)
        assertThat(string("select status from promo_reservation where id = '$attributedId'"))
            .isEqualTo("COMMITTED")
        assertThat(string("select offer_id::text from promo_reservation where id = '$attributedId'"))
            .isEqualTo(offerId)
        assertThat(string("select attribution_ref::text from promo_reservation where id = '$attributedId'"))
            .isEqualTo(attributionRef.toString())
        assertThat(string("select party_ref from promo_reservation where id = '$attributedId'"))
            .isEqualTo(customerParty.toString())
        assertThat(string("select product_ref from promo_reservation where id = '$attributedId'"))
            .isEqualTo("current-account")

        val raceOfferId = Given {
            contentType("application/json")
            body(
                """{"name":"claim-race","version":1,"productScope":["current-account"],
                    "effectiveFrom":"$effectiveFrom","expiresAt":"$expiresAt","totalLimit":1,
                    "perPartyLimit":1,"stackingPolicy":"EXCLUSIVE"}
                """.trimIndent(),
            )
        } When { post("/api/v1/incentives/offers") } Then { statusCode(201) } Extract { path<String>("ref.id") }
        val raceEventId = string(
            "select id::text from incentive_outbox where aggregate_id = '$raceOfferId'",
        )
        val firstClaim = onVertxContext { outbox.claimWithToken(1, Duration.ofMinutes(2)).single() }
        assertThat(firstClaim.entry.eventId.toString()).isEqualTo(raceEventId)
        execute("update incentive_outbox set claimed_at = now() - interval '3 minutes' where id = '$raceEventId'")
        val secondClaim = onVertxContext { outbox.claimWithToken(1, Duration.ofMinutes(2)).single() }
        assertThat(onVertxContext { outbox.markSentClaimed(secondClaim, Instant.now()) }).isTrue()
        assertThat(onVertxContext { outbox.markFailedClaimed(firstClaim, "stale worker", Instant.now()) }).isNull()
        assertThat(string("select status from incentive_outbox where id = '$raceEventId'")).isEqualTo("SENT")
    }

    @Test
    fun `missing offer read returns the legacy and typed not found envelope`() {
        useStaffIdentity("maker@openbank.test")

        When { get("/api/v1/incentives/offers/${java.util.UUID.randomUUID()}") } Then {
            statusCode(404)
            body("error", equalTo("offer not found"))
            body("code", equalTo("INCENTIVE_NOT_FOUND"))
            body("type", equalTo("urn:openbank:error:incentive-not-found"))
            body("title", equalTo("The incentive resource does not exist"))
            body("status", equalTo(404))
            body("detail", equalTo("offer not found"))
            body("message", equalTo("offer not found"))
            body("retryable", equalTo(false))
            body("instance", notNullValue())
            body("correlationId", notNullValue())
            body("traceId", notNullValue())
            body("timestamp", notNullValue())
        }
    }

    private fun useStaffIdentity(username: String) = useIdentity("openbank-admin-ui", username, "ROLE_OPERATOR")

    private fun useEdgeIdentity() = useIdentity("openbank-edge", "service-account-openbank-edge", "ROLE_API")

    private fun useIdentity(clientId: String, username: String, role: String) {
        val base = QuarkusSecurityIdentity.builder().setPrincipal { username }.addRole(role).build()
        val annotation = OidcSecurity(
            claims = arrayOf(
                Claim(key = "azp", value = clientId),
                Claim(key = "sub", value = username),
                Claim(key = "preferred_username", value = username),
            ),
        )
        val identity = OidcTestSecurityIdentityAugmentor(Optional.empty()).augment(base, arrayOf(annotation))
        TestJsonWebToken.actor = username
        testIdentity.setTestIdentity(identity)
    }

    /**
     * Drives the dispatcher until the module outbox has no PENDING row left. A single
     * [IncentiveOutboxDispatcher.dispatchForTest] pass claims at most the dispatcher batch size
     * (25) rows, and every @QuarkusTest class in the module shares one outbox table, so one pass
     * under-runs as soon as this journey plus the rows other classes left behind exceed the batch.
     */
    private fun drainOutbox() {
        onVertxContext {
            repeat(OUTBOX_DRAIN_MAX_PASSES) {
                dispatcher.dispatchForTest()
                if (count("select count(*) from incentive_outbox where status = 'PENDING'") == 0L) {
                    return@onVertxContext
                }
            }
        }
    }

    private fun <T> onVertxContext(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }

    private fun header(metadata: OutgoingKafkaRecordMetadata<*>, name: String): String =
        String(metadata.headers.lastHeader(name).value(), StandardCharsets.UTF_8)

    @Test
    @TestSecurity(user = "service-account-openbank-other", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "0b7e3c51-2f4a-4d8e-9c16-7a5b3e2d1f08"),
            Claim(key = "azp", value = "openbank-other"),
            Claim(key = "preferred_username", value = "service-account-openbank-other"),
        ],
    )
    fun `customer reservation refuses a different api workload principal`() {
        customerReservationRequest(java.util.UUID.randomUUID().toString()).Then { statusCode(403) }
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer reservation refuses the edge's name on a token issued to another client (#12448)`() {
        customerReservationRequest(java.util.UUID.randomUUID().toString()).Then { statusCode(403) }
    }

    @Test
    fun `customer reservation refuses the nil party uuid`() {
        customerReservationRequest("00000000-0000-0000-0000-000000000000").Then { statusCode(400) }
    }

    private fun customerReservationRequest(partyId: String) = Given {
        contentType("application/json")
        header("X-Customer-Party-Id", partyId)
        header("Idempotency-Key", "trust-boundary-check")
        body(
            """{
                "code":"SUMMER-0001",
                "productRef":"current-account",
                "attributionRef":"${java.util.UUID.randomUUID()}"
            }
            """.trimIndent(),
        )
    } When { post("/api/v1/customer-incentives/offers/${java.util.UUID.randomUUID()}/reservations") }

    companion object {
        private const val OUTBOX_DRAIN_MAX_PASSES = 5

        private val CONTRACTED_EVENT_TYPES =
            setOf(
                "incentive.offer.created.v1",
                "incentive.offer.submitted.v1",
                "incentive.offer.published.v1",
                "incentive.codes.imported.v1",
                "incentive.reservation.created.v1",
                "incentive.reservation.committed.v1",
                "incentive.reservation.released.v1",
                "incentive.reservation.expired.v1",
                "incentive.reservation.created.v2",
                "incentive.reservation.committed.v2",
                "incentive.reservation.released.v2",
                "incentive.reservation.expired.v2",
            )
    }

    private fun count(sql: String): Long = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getLong(1)
            }
        }
    }

    private fun string(sql: String): String = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                result.next()
                result.getString(1)
            }
        }
    }

    private fun execute(sql: String) {
        dataSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }
}
