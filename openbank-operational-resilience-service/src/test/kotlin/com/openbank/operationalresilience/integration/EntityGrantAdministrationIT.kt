// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.infrastructure.security.EntityGrantAdministration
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
import java.time.Instant

@QuarkusTest
@TestProfile(ResilienceOutboxDispatchIT.DispatchProfile::class)
@QuarkusTestResource(ResiliencePostgresResource::class)
@QuarkusTestResource(value = ResilienceKafkaResource::class, restrictToAnnotatedClass = true)
class EntityGrantAdministrationIT {
    @Inject
    lateinit var administration: EntityGrantAdministration

    @Inject
    lateinit var lookup: EntityGrantLookup

    @Inject
    lateinit var pool: PgPool

    @Test
    fun `grant needs independent approver and revocation emits audit`(): Unit = runBlocking {
        val maker = StaffIdentity("maker-account", "maker-person", true)
        val checker = StaffIdentity("checker-account", "checker-person", true)
        val id = administration.propose(
            maker,
            "subject-person",
            "entity-admin-test",
            Instant.now(),
            Instant.now().plusSeconds(3600),
            "Approved access request",
        )
        val selfApproval = runCatching { administration.approve(maker, id) }
        assertThat(selfApproval.exceptionOrNull()).isInstanceOf(AccessDenied::class.java)
        assertThat(lookup.isGranted("subject-person", "entity-admin-test")).isFalse()
        val subject = StaffIdentity("subject-account", "subject-person", true)
        val subjectApproval = runCatching { administration.approve(subject, id) }
        assertThat(subjectApproval.exceptionOrNull()).isInstanceOf(AccessDenied::class.java)
        administration.approve(checker, id)
        assertThat(lookup.isGranted("subject-person", "entity-admin-test")).isTrue()
        administration.revoke(checker, id)
        assertThat(lookup.isGranted("subject-person", "entity-admin-test")).isFalse()
        val rows = pool.preparedQuery(
            "SELECT count(*) AS count FROM operational_resilience_outbox WHERE aggregate_id = $1",
        ).execute(io.vertx.mutiny.sqlclient.Tuple.of(id)).awaitSuspending()
        assertThat(rows.first().getLong("count")).isEqualTo(3L)
    }
}
