// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.integration

import com.openbank.libs.security.FieldProtectionException
import com.openbank.libs.testing.containers.PostgresRedpandaTestResource
import com.openbank.libs.testing.security.LocalAesGcmFieldProtector
import com.openbank.party.application.port.out.PartyRepository
import com.openbank.party.application.port.out.TaxIdBackfillProgress
import com.openbank.party.application.port.out.TaxIdBackfillRepository
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.application.usecase.TaxIdBackfill
import com.openbank.party.domain.model.StoredTaxId
import com.openbank.party.infrastructure.security.FieldProtectorTaxIdVault
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.uni
import io.vertx.core.Vertx
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import javax.sql.DataSource

/**
 * #16898 against a real Postgres: what the columns hold after a create, which form a read and a search
 * use, and that the backfill resumes, repeats harmlessly and never overwrites a concurrent erasure.
 */
@QuarkusTest
@TestProfile(PartyTaxIdProtectionIT.Profile::class)
@TestSecurity(user = "tax-id-it", roles = ["ROLE_ADMIN", "ROLE_OPERATOR"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-admin-ui"),
        Claim(key = "sub", value = "tax-id-it"),
        Claim(key = "preferred_username", value = "tax-id-it"),
    ],
)
class PartyTaxIdProtectionIT {

    class Profile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun getEnabledAlternatives() = setOf(FaultyVault::class.java)
        override fun getConfigOverrides() = mapOf(
            "openbank.outbox.dispatch-enabled" to "false",
            "openbank.party.tax-id.storage-mode" to "encrypted",
            // This profile also proves that the service starts when one of these lists has become empty.
            "openbank.party.erasure.act-without-answering" to "",
            "openbank.party.erasure.kept-by-decision" to "",
            "openbank.party.erasure.not-handled" to "",
            "quarkus.oidc-client.enabled" to "true",
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
        )
        override fun testResources() = listOf(
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedpandaTestResource::class.java,
                mapOf("db" to "openbank_party_tax_id_it"),
            ),
            // An erasure asks these services first; they answer that nothing is open.
            QuarkusTestProfile.TestResourceEntry(PartyErasureIT.Upstreams::class.java),
        )
    }

    /** Real AES-GCM with the party as associated data; sealing fails for the parties in [down]. */
    @Alternative
    @Priority(200)
    @ApplicationScoped
    class FaultyVault : TaxIdVault {
        private val real = FieldProtectorTaxIdVault(
            LocalAesGcmFieldProtector(mapOf(1 to ByteArray(32) { 5 }), ByteArray(32) { 9 }),
        )
        val down: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

        override val available get() = true
        override suspend fun seal(partyId: UUID, taxId: String): String {
            if (partyId in down) throw FieldProtectionException("key service unavailable")
            return real.seal(partyId, taxId)
        }
        override suspend fun open(partyId: UUID, ciphertext: String) = real.open(partyId, ciphertext)
        override fun index(normalized: String) = real.index(normalized)
    }

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var backfill: TaxIdBackfill

    @Inject lateinit var rows: TaxIdBackfillRepository

    @Inject lateinit var vault: FaultyVault

    @Inject lateinit var parties: PartyRepository

    private data class Row(val plain: String?, val cipher: String?, val index: String?, val verified: String?)

    @BeforeEach
    fun emptyWorkList() {
        vault.down.clear()
        PartyErasureIT.Upstreams.reset()
        execute("UPDATE parties SET tax_id = NULL WHERE tax_id_verified_at IS NULL")
    }

    @Test
    fun `a created party has a ciphertext and an index and no plaintext`() {
        val taxId = newTaxId()
        val row = row(create(taxId))
        assertThat(row.plain).isNull()
        assertThat(row.cipher).startsWith("vault:v1:").doesNotContain(taxId)
        assertThat(row.index).hasSize(64)
    }

    @Test
    fun `search and the subject export work from the ciphertext alone`() {
        val taxId = newTaxId()
        val id = create(taxId)
        execute("UPDATE parties SET tax_id = NULL WHERE party_id = '$id'")

        assertThat(searchHits(taxId.lowercase())).contains(id)
        assertThat(searchHits(taxId.dropLast(1))).doesNotContain(id)
        export(id).then().statusCode(200).body("subject.taxId", equalTo(taxId))
    }

    @Test
    fun `changing a loaded party keeps its tax id although the loaded value has none`() {
        val taxId = newTaxId()
        val id = create(taxId)
        val before = row(id)
        given().contentType("application/json").body("""{"phone":"+420600000001"}""")
            .patch("/api/v1/parties/$id").then().statusCode(200)
        assertThat(row(id)).isEqualTo(before)
    }

    @Test
    fun `a ciphertext copied to another party fails the export instead of disclosing the value`() {
        val taxId = newTaxId()
        val source = create(taxId)
        val target = seedLegacy("LEGACY9999")
        execute(
            "UPDATE parties SET tax_id_ciphertext = (SELECT tax_id_ciphertext FROM parties " +
                "WHERE party_id = '$source') WHERE party_id = '$target'",
        )
        val body = export(target).then().statusCode(503).extract().body().asString()
        assertThat(body).contains("A protected field is temporarily unavailable").doesNotContain(taxId, "LEGACY9999")
    }

    @Test
    fun `the backfill resumes after a partial run, skips a failing row and does nothing when repeated`() {
        val ids = (1..5).map { seedLegacy(newTaxId()) }
        val failing = ids[1]
        vault.down += failing

        assertThat(run(maxRows = 3).unverified).isEqualTo(3)
        assertThat(ids.map { row(it).verified != null }).containsExactly(true, false, true, false, false)

        assertThat(run(maxRows = 100).unverified).isEqualTo(1)
        val afterSecond = ids.map(::row)
        assertThat(afterSecond.map { it.verified != null }).containsExactly(true, false, true, true, true)
        assertThat(afterSecond).allSatisfy { assertThat(it.plain).isNotNull() }

        vault.down.clear()
        assertThat(run(maxRows = 100).unverified).isZero()
        assertThat(ids.filter { it != failing }.map(::row)).isEqualTo(afterSecond.filter { it.cipher != null })

        val settled = ids.map(::row)
        assertThat(run(maxRows = 100)).isEqualTo(TaxIdBackfillProgress(plaintextRows(), 0))
        assertThat(ids.map(::row)).isEqualTo(settled)
    }

    @Test
    fun `an erasure over HTTP leaves no form of a sealed tax id`() {
        val taxId = newTaxId()
        val id = create(taxId)
        run(maxRows = 100)
        assertThat(row(id).plain).isNull()
        assertThat(listOf(row(id).cipher, row(id).index)).doesNotContainNull()

        given().delete("/api/v1/parties/$id").then().statusCode(204)

        assertThat(row(id)).isEqualTo(Row(null, null, null, null))
        assertThat(keyVersion(id)).isNull()
        assertThat(searchHits(taxId)).doesNotContain(id)
    }

    @Test
    fun `an erasure report with empty lists of modules is served`() {
        val id = create(newTaxId())
        given().delete("/api/v1/parties/$id").then().statusCode(204)

        given().get("/api/v1/parties/$id/erasure").then().statusCode(200)
            .body("notCovered.actWithoutAnswering", empty<String>())
            .body("notCovered.keptByDecision", empty<String>())
            .body("notCovered.notHandled", empty<String>())
    }

    @Test
    fun `a row erased after it was read stays erased`() {
        val id = seedLegacy(newTaxId())
        val read = onEventLoop { rows.nextUnverified(0, 10) }.single { it.partyId == id }
        execute("UPDATE parties SET tax_id = NULL WHERE party_id = '$id'")

        val sealed = read.stored.copy(ciphertext = "vault:v1:AAAA", blindIndex = "x", indexKeyVersion = 1)
        assertThat(onEventLoop { rows.storeVerified(read, sealed, Instant.now()) }).isFalse()
        assertThat(row(id)).isEqualTo(Row(null, null, null, null))
    }

    private fun run(maxRows: Int): TaxIdBackfillProgress = onEventLoop { backfill.run(2, maxRows) }

    /** Resumes on the Vert.x context, as Quarkus does for a suspend endpoint or job: the vault leaves it. */
    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        val context = Vertx.currentContext()
        val dispatcher = Executor { task -> context.runOnContext { task.run() } }.asCoroutineDispatcher()
        uni(CoroutineScope(dispatcher)) { block() }
    }

    private fun newTaxId() = "TST" + UUID.randomUUID().toString().filter { it.isDigit() }.padEnd(9, '7').take(9)

    private fun create(taxId: String): UUID = UUID.fromString(
        given().contentType("application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(
                """{"partyType":"COMPANY","legalName":"Tax Probe","taxId":"$taxId",
                    "email":"tax.${UUID.randomUUID()}@openbank.test"}""",
            )
            .post("/api/v1/parties").then().statusCode(201).extract().path("id"),
    )

    private fun export(id: UUID) = given().get("/api/v1/parties/$id/gdpr-export")

    /** At the port: over HTTP only a machine may search by identifier, staff search names. */
    private fun searchHits(term: String): List<UUID> =
        onEventLoop { parties.findByIdentifier(StoredTaxId.normalize(term), 5) }.map { it.id }

    private fun seedLegacy(taxId: String): UUID = UUID.randomUUID().also { id ->
        execute(
            "INSERT INTO parties (id, party_id, party_type, legal_name, email, tax_id) VALUES " +
                "(nextval('parties_seq'), '$id', 'COMPANY', 'Legacy', 'legacy.$id@openbank.test', '$taxId')",
        )
    }

    private fun plaintextRows(): Long = dataSource.connection.use { c ->
        c.createStatement().executeQuery("SELECT count(*) FROM parties WHERE tax_id IS NOT NULL").let {
            it.next()
            it.getLong(1)
        }
    }

    private fun row(id: UUID): Row = dataSource.connection.use { c ->
        c.createStatement().executeQuery(
            "SELECT tax_id, tax_id_ciphertext, tax_id_blind_index, tax_id_verified_at::text " +
                "FROM parties WHERE party_id = '$id'",
        ).let {
            check(it.next())
            Row(it.getString(1), it.getString(2), it.getString(3), it.getString(4))
        }
    }

    private fun keyVersion(id: UUID): Int? = dataSource.connection.use { c ->
        c.createStatement().executeQuery("SELECT tax_id_index_key_version FROM parties WHERE party_id = '$id'").let {
            check(it.next())
            it.getObject(1) as? Int
        }
    }

    private fun execute(sql: String) {
        dataSource.connection.use { it.createStatement().executeUpdate(sql) }
    }
}
