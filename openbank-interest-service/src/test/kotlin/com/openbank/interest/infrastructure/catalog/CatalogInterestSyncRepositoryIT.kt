// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.interest.infrastructure.catalog

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.interest.domain.model.DayCount
import com.openbank.interest.infrastructure.client.CatalogEventClientResponse
import com.openbank.interest.infrastructure.client.CatalogEventPageClientResponse
import com.openbank.interest.infrastructure.client.CatalogOfferingClientResponse
import com.openbank.interest.infrastructure.client.CatalogRevisionClientResponse
import com.openbank.interest.infrastructure.client.CatalogRevisionContentClientResponse
import com.openbank.interest.infrastructure.client.CatalogSchemaRefClientResponse
import com.openbank.interest.infrastructure.client.ProductCatalogClient
import com.openbank.interest.infrastructure.persistence.entity.CatalogInterestEventReceiptEntity
import com.openbank.interest.infrastructure.persistence.entity.CatalogInterestRateSnapshotEntity
import com.openbank.interest.infrastructure.persistence.entity.CatalogInterestSyncStateEntity
import com.openbank.interest.infrastructure.persistence.entity.InterestRateConfigEntity
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.Uni
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hibernate.reactive.mutiny.Mutiny
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** Proves the local acknowledgement boundary with the real PostgreSQL schema. */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_interest_it")],
)
internal class CatalogInterestSyncRepositoryIT {
    @Inject
    lateinit var repository: CatalogInterestSyncRepository

    @Inject
    lateinit var sessions: Mutiny.SessionFactory

    @Inject
    lateinit var metrics: CatalogRateRejectionMetrics

    @Test
    fun `published fixed rate is exact, durable and idempotent`() {
        val eventId = UUID.randomUUID()
        val revisionId = UUID.randomUUID()
        val profile = CatalogInterestProfile(
            revisionId = revisionId,
            offeringId = UUID.randomUUID(),
            specificationId = UUID.randomUUID(),
            schemaId = "org.openbank.banking.deposit",
            schemaVersion = 2,
            contentHash = "a".repeat(64),
            currency = "EUR",
            annualRate = BigDecimal("0.012345678901234567"),
            dayCount = DayCount.ACT_365,
            effectiveFrom = LocalDate.of(2027, 1, 1),
            effectiveTo = null,
        )
        val resolution = CatalogInterestEventResolution.applied(event(eventId, revisionId), profile)

        assertThat(onEventLoop { repository.record(resolution, "cursor-1") })
            .isEqualTo(CatalogInterestSyncOutcome.APPLIED)
        assertThat(onEventLoop { repository.record(resolution, "cursor-2") })
            .isEqualTo(CatalogInterestSyncOutcome.APPLIED)

        val persisted = onEventLoop {
            sessions.withSession { session ->
                // Hibernate Reactive sessions do not permit concurrent queries. The production write
                // transaction is sequential too; this readback deliberately follows that contract.
                session.find(CatalogInterestRateSnapshotEntity::class.java, revisionId).flatMap { snapshot ->
                    session.find(CatalogInterestEventReceiptEntity::class.java, eventId).flatMap { receipt ->
                        session.find(
                            CatalogInterestSyncStateEntity::class.java,
                            "interest-rate-snapshots",
                        ).flatMap { cursor ->
                            session.find(InterestRateConfigEntity::class.java, snapshot.configId).map { config ->
                                PersistedState(snapshot, receipt, cursor, config)
                            }
                        }
                    }
                }
            }
        }

        assertThat(persisted.snapshot.outcome).isEqualTo("APPLIED")
        assertThat(persisted.snapshot.annualRate).isEqualByComparingTo("0.012345678901234567")
        assertThat(persisted.config.productId).isEqualTo(profile.specificationId.toString())
        assertThat(persisted.config.annualRate).isEqualByComparingTo("0.012345678901234567")
        assertThat(persisted.receipt.outcome).isEqualTo("APPLIED")
        assertThat(persisted.cursor.cursor).isEqualTo("cursor-2")
        assertThat(countSnapshots(revisionId)).isEqualTo(1)
        assertThat(countConfigs(profile.specificationId)).isEqualTo(1)
        // ADR-0314 D5: the applied profile announced its config once, in the same transaction; the
        // idempotent second record wrote no second event.
        assertThat(rateChangedEvents(persisted.config.id)).containsExactly("CREATED")
    }

    @Test
    fun `both intervals keep their rate when the successor is published before the first event is read`() {
        val catalog = FakeCatalog(
            Published("0.03", "2027-01-01", "2027-03-01", state = "SUPERSEDED"),
            Published("0.04", "2027-03-01", null),
        )

        assertThat(catalog.readAll()).containsOnly(CatalogInterestSyncOutcome.APPLIED).hasSize(2)

        assertThat(rates(catalog.specificationId)).containsExactly(
            "0.03 from 2027-01-01 to 2027-02-28",
            "0.04 from 2027-03-01 to null",
        )
    }

    @Test
    fun `a rate that does not fit is rejected and the next one is applied`() {
        val catalog = FakeCatalog(
            Published("100", "2027-01-01", "2027-03-01"),
            Published("0.04", "2027-03-01", null),
        )

        assertThat(catalog.readAll())
            .containsExactly(CatalogInterestSyncOutcome.REJECTED, CatalogInterestSyncOutcome.APPLIED)

        assertThat(rates(catalog.specificationId)).containsExactly("0.04 from 2027-03-01 to null")
    }

    @Test
    fun `only a rejected deposit is counted for the alert`() {
        fun countedFor(vararg revisions: Published): Pair<List<CatalogInterestSyncOutcome>, Double> {
            val before = metrics.rejected.count()
            return FakeCatalog(*revisions).readAll() to metrics.rejected.count() - before
        }
        val applied = Published("0.03", "2027-01-01", null)

        assertThat(countedFor(applied)).isEqualTo(listOf(CatalogInterestSyncOutcome.APPLIED) to 0.0)
        assertThat(countedFor(applied.copy(rate = "100"))).isEqualTo(listOf(CatalogInterestSyncOutcome.REJECTED) to 1.0)
        assertThat(countedFor(applied.copy(schema = "org.openbank.banking.loan")))
            .isEqualTo(listOf(CatalogInterestSyncOutcome.REJECTED) to 0.0)
        // Rejected only when it meets the rate already stored, not by the parser.
        val stored = applied.copy(id = UUID.randomUUID())
        val sameStart = applied.copy(rate = "0.04", id = UUID.randomUUID())
        assertThat(countedFor(stored, sameStart))
            .isEqualTo(listOf(CatalogInterestSyncOutcome.APPLIED, CatalogInterestSyncOutcome.REJECTED) to 1.0)
    }

    private data class Published(
        val rate: String,
        val from: String,
        val to: String?,
        val state: String = "PUBLISHED",
        val schema: String = "org.openbank.banking.deposit",
        val id: UUID = UUID.randomUUID(),
    )

    /** Serves the events in publication order and every revision in its present state, like the catalog. */
    private inner class FakeCatalog(private vararg val revisions: Published) : ProductCatalogClient {
        val specificationId: UUID = UUID.randomUUID()
        private val offeringId = UUID.randomUUID()
        private var next = 0
        private val synchronizer = CatalogInterestProfileSynchronizer(this, repository, metrics)

        fun readAll(): List<CatalogInterestSyncOutcome> = revisions.indices.map {
            next = it
            onEventLoop { synchronizer.synchronizeOne() }
        }

        override fun events(after: String?, limit: Int): Uni<CatalogEventPageClientResponse> = Uni.createFrom().item(
            CatalogEventPageClientResponse(listOf(event(UUID.randomUUID(), revisions[next].id)), "after-$next"),
        )

        override fun revision(id: UUID): Uni<CatalogRevisionClientResponse> {
            val revision = revisions.single { it.id == id }
            val attributes = """{"currency":"CZK","interest":{"rateType":"FIXED",""" +
                """"annualRate":"${revision.rate}","dayCount":"ACT_365"}}"""
            return Uni.createFrom().item(
                CatalogRevisionClientResponse(
                    id = id,
                    offeringId = offeringId,
                    schemaRef = CatalogSchemaRefClientResponse(revision.schema, 3),
                    state = revision.state,
                    content = CatalogRevisionContentClientResponse(jacksonObjectMapper().readTree(attributes)),
                    effectiveFrom = midnight(revision.from),
                    effectiveTo = revision.to?.let(::midnight),
                    contentHash = "b".repeat(64),
                ),
            )
        }

        override fun revisionJson(id: UUID): Uni<String> = error("the rate snapshot never reads raw JSON")

        override fun offering(id: UUID): Uni<CatalogOfferingClientResponse> =
            Uni.createFrom().item(CatalogOfferingClientResponse(id, specificationId))

        private fun midnight(day: String) = LocalDate.parse(day).atStartOfDay().atOffset(ZoneOffset.UTC)
    }

    private fun rates(specificationId: UUID): List<String> = onEventLoop {
        sessions.withSession { session ->
            session.createQuery(
                "FROM InterestRateConfigEntity c WHERE c.productId = :product ORDER BY c.effectiveFrom",
                InterestRateConfigEntity::class.java,
            ).setParameter("product", specificationId.toString()).resultList
        }
    }.map { "${it.annualRate.stripTrailingZeros().toPlainString()} from ${it.effectiveFrom} to ${it.effectiveTo}" }

    private fun event(eventId: UUID, revisionId: UUID) = CatalogEventClientResponse(
        id = eventId,
        aggregateType = "catalog.revision",
        eventType = "com.openbank.catalog.revision_published",
        aggregateId = revisionId,
        occurredAt = OffsetDateTime.now(ZoneOffset.UTC),
    )

    private fun countSnapshots(revisionId: UUID): Long = onEventLoop {
        sessions.withSession { session ->
            session.createQuery(
                "SELECT COUNT(s) FROM CatalogInterestRateSnapshotEntity s WHERE s.revisionId = :revision",
                Long::class.javaObjectType,
            ).setParameter("revision", revisionId).singleResult.map { it.toLong() }
        }
    }

    private fun rateChangedEvents(configId: UUID): List<String> = onEventLoop {
        sessions.withSession { session ->
            session.createNativeQuery<String>(
                "SELECT payload FROM interest_outbox WHERE aggregate_id = :id AND event_type = 'interest.rate.changed.v1'",
                String::class.java,
            ).setParameter("id", configId).resultList
        }
    }.map { Regex("\"change\":\"([A-Z]+)\"").find(it)!!.groupValues[1] }

    private fun countConfigs(specificationId: UUID): Long = onEventLoop {
        sessions.withSession { session ->
            session.createQuery(
                "SELECT COUNT(c) FROM InterestRateConfigEntity c WHERE c.productId = :product",
                Long::class.javaObjectType,
            ).setParameter("product", specificationId.toString()).singleResult.map { it.toLong() }
        }
    }

    private fun <T> onEventLoop(work: () -> Uni<T>): T = VertxContextSupport.subscribeAndAwait(work)

    private data class PersistedState(
        val snapshot: CatalogInterestRateSnapshotEntity,
        val receipt: CatalogInterestEventReceiptEntity,
        val cursor: CatalogInterestSyncStateEntity,
        val config: InterestRateConfigEntity,
    )
}
