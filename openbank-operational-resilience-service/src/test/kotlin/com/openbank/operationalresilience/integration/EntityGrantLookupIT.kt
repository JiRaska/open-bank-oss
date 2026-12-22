// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.operationalresilience.infrastructure.security.EntityGrantLookup
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

@QuarkusTest
@TestProfile(ResilienceOutboxDispatchIT.DispatchProfile::class)
@QuarkusTestResource(ResiliencePostgresResource::class)
@QuarkusTestResource(value = ResilienceKafkaResource::class, restrictToAnnotatedClass = true)
class EntityGrantLookupIT {
    @Inject
    lateinit var grants: EntityGrantLookup

    @Inject
    lateinit var pool: PgPool

    @Test
    fun `revocation and expiry deny without stale cached access`(): Unit = runBlocking {
        pool.query(
            """
            INSERT INTO resilience_entity_access_grants
                (grant_id, person_id, entity_id, requested_by, approved_by, approved_at,
                 valid_from, expires_at, approval_ref)
            VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa', 'person-fixture', 'entity-fixture',
                    'maker', 'checker', now(), now() - interval '1 minute', now() + interval '1 hour', 'fixture')
            """.trimIndent(),
        ).execute().awaitSuspending()
        assertThat(grants.isGranted("person-fixture", "entity-fixture")).isTrue()
        assertThat(grants.isGranted("person-fixture", "other-entity")).isFalse()
        assertThat(grants.isGranted("", "entity-fixture")).isFalse()
        pool.query(
            """
            UPDATE resilience_entity_access_grants SET revoked_at = now(), revoked_by = 'checker'
            WHERE grant_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
            """.trimIndent(),
        ).execute().awaitSuspending()
        assertThat(grants.isGranted("person-fixture", "entity-fixture")).isFalse()
        pool.query(
            """
            INSERT INTO resilience_entity_access_grants
                (grant_id, person_id, entity_id, requested_by, approved_by, approved_at,
                 valid_from, expires_at, approval_ref)
            VALUES ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'person-fixture', 'entity-fixture',
                    'maker', 'checker', now() - interval '2 hours', now() - interval '2 hours',
                    now() - interval '1 hour', 'fixture')
            """.trimIndent(),
        ).execute().awaitSuspending()
        assertThat(grants.isGranted("person-fixture", "entity-fixture")).isFalse()
    }

    @Test
    fun `transactional grant lock orders revocation and expiry is rechecked`(): Unit = runBlocking {
        pool.query(
            """
            INSERT INTO resilience_entity_access_grants
                (grant_id, person_id, entity_id, requested_by, approved_by, approved_at,
                 valid_from, expires_at, approval_ref)
            VALUES ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'lock-person', 'lock-entity',
                    'maker', 'checker', now(), now() - interval '1 minute', now() + interval '1 hour', 'fixture')
            """.trimIndent(),
        ).execute().awaitSuspending()
        val first = pool.connection.awaitSuspending()
        val transaction = first.begin().awaitSuspending()
        try {
            val grant = grants.requireGranted(first, "lock-person", "lock-entity")
            val pending = pool.query(
                """
                UPDATE resilience_entity_access_grants SET revoked_at = now(), revoked_by = 'checker'
                WHERE grant_id = 'cccccccc-cccc-cccc-cccc-cccccccccccc'
                """.trimIndent(),
            ).execute().subscribeAsCompletionStage().toCompletableFuture()
            assertThrows<java.util.concurrent.TimeoutException> { pending.get(200, TimeUnit.MILLISECONDS) }
            grants.requireStillGranted(first, grant)
            transaction.commit().awaitSuspending()
            pending.get(5, TimeUnit.SECONDS)
            assertThat(grants.isGranted("lock-person", "lock-entity")).isFalse()
        } finally {
            first.close().awaitSuspending()
        }

        pool.query(
            """
            INSERT INTO resilience_entity_access_grants
                (grant_id, person_id, entity_id, requested_by, approved_by, approved_at,
                 valid_from, expires_at, approval_ref)
            VALUES ('dddddddd-dddd-dddd-dddd-dddddddddddd', 'expiry-person', 'expiry-entity',
                    'maker', 'checker', now(), now() - interval '1 minute', now() + interval '1 second', 'fixture')
            """.trimIndent(),
        ).execute().awaitSuspending()
        val second = pool.connection.awaitSuspending()
        val expiryTransaction = second.begin().awaitSuspending()
        try {
            val grant = grants.requireGranted(second, "expiry-person", "expiry-entity")
            pool.query("SELECT pg_sleep(1.1)").execute().awaitSuspending()
            val result = runCatching { grants.requireStillGranted(second, grant) }
            assertThat(result.exceptionOrNull()).isInstanceOf(com.openbank.libs.domain.error.AccessDenied::class.java)
            expiryTransaction.rollback().awaitSuspending()
        } finally {
            second.close().awaitSuspending()
        }
    }
}
