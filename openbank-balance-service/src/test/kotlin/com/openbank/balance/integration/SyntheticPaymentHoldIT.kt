// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.it.PostgresRedpandaTestResource
import com.openbank.libs.synthetic.SyntheticTaint
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

@QuarkusTest
@TestProfile(SyntheticPaymentHoldIT.PilotProfile::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@TestSecurity(user = "service-account-openbank-transaction", roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "sub", value = "synthetic-hold-it-transaction"),
        Claim(key = "azp", value = "openbank-transaction"),
        Claim(key = "preferred_username", value = "service-account-openbank-transaction"),
    ],
)
class SyntheticPaymentHoldIT {
    class PilotProfile : QuarkusTestProfile {
        override fun disableGlobalTestResources() = true
        override fun testResources() =
            listOf(QuarkusTestProfile.TestResourceEntry(PostgresRedpandaTestResource::class.java))

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.balance.synthetic-holds.enabled" to "true",
            "openbank.balance.synthetic-holds.source-account-id" to SOURCE_ACCOUNT,
            "openbank.balance.synthetic-holds.return-account-id" to RETURN_ACCOUNT,
            "openbank.balance.projection.enabled" to "true",
            "mp.messaging.incoming.ledger-events-in.group.id" to "balance-synthetic-hold-it",
            "mp.messaging.incoming.ledger-events-in.auto.offset.reset" to "earliest",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    @Inject
    lateinit var db: DataSource

    @ConfigProperty(name = "kafka.bootstrap.servers")
    lateinit var broker: String

    @Test
    @Order(1)
    fun `synthetic hold and release replay once with origin and balance committed together`() {
        given().contentType("application/json").body("""{"currency":"CZK","initialAmount":10}""")
            .post("/api/v1/balances/$SOURCE_ACCOUNT/initialize").then().statusCode(201)

        val reference = UUID.randomUUID()
        place(SOURCE_ACCOUNT, reference, key = null).then().statusCode(400)
        place(SOURCE_ACCOUNT, reference, key = UUID.randomUUID()).then().statusCode(400)
        val uncovered = place(SOURCE_ACCOUNT, reference, amount = "10.01")
            .then().statusCode(422).extract().path<String>("error")
        assertThat(uncovered).isEqualTo("INSUFFICIENT_FUNDS")
        val missingBalance = place(RETURN_ACCOUNT, reference).then().statusCode(404).extract().path<String>("error")
        assertThat(missingBalance).isEqualTo("NOT_FOUND")
        assertThat(outbox()).isEmpty()

        val accepted = place(SOURCE_ACCOUNT, reference).then().statusCode(201).extract()
        holdId = accepted.path("id")
        assertThat(accepted.path<Boolean>("synthetic")).isTrue()
        val replay = place(SOURCE_ACCOUNT, reference).then().statusCode(201).extract().path<String>("id")
        assertThat(replay).isEqualTo(holdId)
        place(SOURCE_ACCOUNT, reference, amount = "0.02").then().statusCode(409)
        place(SOURCE_ACCOUNT, reference, synthetic = false).then().statusCode(409)
        place(UUID.randomUUID().toString(), reference).then().statusCode(403)
        assertThat(amount("reserved_amount")).isEqualByComparingTo("0.01")
        assertThat(outbox()).containsExactly("HOLD_PLACED:true")

        repeat(2) {
            given().delete("/api/v1/balances/holds/$holdId").then().statusCode(200)
        }
        assertThat(amount("reserved_amount")).isEqualByComparingTo("0.00")
        assertThat(outbox()).containsExactly("HOLD_PLACED:true", "HOLD_RELEASED:true")
        assertThat(query("SELECT synthetic::text FROM balance_holds WHERE hold_id = '$holdId'"))
            .containsExactly("true")
    }

    @Test
    @Order(2)
    @TestSecurity(user = "service-account-openbank-transaction", roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "not-transaction"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-transaction"),
        ],
    )
    fun `a copied principal name grants neither placement nor synthetic release replay`() {
        place(SOURCE_ACCOUNT, UUID.randomUUID()).then().statusCode(403)
        given().delete("/api/v1/balances/holds/$holdId").then().statusCode(404)
        assertThat(outbox()).containsExactly("HOLD_PLACED:true", "HOLD_RELEASED:true")
    }

    @Test
    @Order(3)
    fun `verified broker origin consumes synthetic cover and emits two tainted projection facts`() {
        val reference = UUID.randomUUID()
        val id = place(SOURCE_ACCOUNT, reference).then().statusCode(201).extract().path<String>("id")
        val journal = UUID.randomUUID()
        val date = LocalDate.now()
        val payload = """
            {"eventType":"AccountBookedChanged","aggregateId":"$SOURCE_ACCOUNT","currency":"CZK",
            "delta":"-0.01","transactionId":"$reference","journalEntryId":"$journal","entryDate":"$date"}
        """.trimIndent()
        KafkaProducer<String, String>(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to broker,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java.name,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java.name,
            ),
        ).use { producer ->
            repeat(2) {
                val record = ProducerRecord(LEDGER_TOPIC, SOURCE_ACCOUNT, payload)
                record.headers().add(SyntheticTaint.KAFKA_HEADER, "true".toByteArray())
                producer.send(record).get(10, TimeUnit.SECONDS)
            }
            // Same fact with the trusted header missing is an origin conflict, even on replay.
            producer.send(ProducerRecord(LEDGER_TOPIC, SOURCE_ACCOUNT, payload)).get(10, TimeUnit.SECONDS)
        }
        assertRejectedReplay(payload)

        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (amount("booked_amount").compareTo(BigDecimal("9.99")) != 0 && System.nanoTime() < deadline) {
            Thread.sleep(100)
        }
        assertThat(amount("booked_amount")).isEqualByComparingTo("9.99")
        assertThat(amount("reserved_amount")).isEqualByComparingTo("0.00")
        val holdOrigin = query(
            "SELECT (synthetic AND released_at IS NOT NULL)::text FROM balance_holds WHERE hold_id = '$id'",
        )
        assertThat(holdOrigin).containsExactly("true")
        assertThat(outbox()).containsExactlyInAnyOrder(
            "HOLD_PLACED:true",
            "HOLD_RELEASED:true",
            "HOLD_PLACED:true",
            "BALANCE_UPDATED:true",
            "HOLD_RELEASED:true",
        )
    }

    @Test
    @Order(4)
    fun `return source can reserve and release but a third funded account stays outside the fixture`() {
        val third = UUID.randomUUID().toString()
        listOf(RETURN_ACCOUNT, third).forEach { account ->
            given().contentType("application/json").body("""{"currency":"CZK","initialAmount":1}""")
                .post("/api/v1/balances/$account/initialize").then().statusCode(201)
        }

        val reference = UUID.randomUUID()
        val accepted = place(RETURN_ACCOUNT, reference).then().statusCode(201).extract()
        val id = accepted.path<String>("id")
        assertThat(accepted.path<Boolean>("synthetic")).isTrue()
        val replay = place(RETURN_ACCOUNT, reference).then().statusCode(201).extract()
        assertThat(replay.path<String>("id")).isEqualTo(id)
        place(third, UUID.randomUUID()).then().statusCode(403)

        repeat(2) { given().delete("/api/v1/balances/holds/$id").then().statusCode(200) }
        assertThat(outbox(RETURN_ACCOUNT)).containsExactly("HOLD_PLACED:true", "HOLD_RELEASED:true")
        assertThat(outbox(third)).isEmpty()
        assertThat(query("SELECT reserved_amount FROM balances WHERE account_id = '$third'").single().toBigDecimal())
            .isEqualByComparingTo("0.00")

        val ordinaryReference = UUID.randomUUID()
        place(third, ordinaryReference, synthetic = false).then().statusCode(201)
        val journal = UUID.randomUUID()
        val payload = """
            {"eventType":"AccountBookedChanged","aggregateId":"$third","currency":"CZK",
            "delta":"-0.01","transactionId":"$ordinaryReference","journalEntryId":"$journal","entryDate":"${LocalDate.now()}"}
        """.trimIndent()
        KafkaProducer<String, String>(
            mapOf(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to broker,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java.name,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java.name,
            ),
        ).use { producer ->
            val record = ProducerRecord(LEDGER_TOPIC, third, payload)
            record.headers().add(SyntheticTaint.KAFKA_HEADER, "true".toByteArray())
            producer.send(record).get(10, TimeUnit.SECONDS)
        }

        assertRejectedReplay(payload)
        assertThat(query("SELECT reserved_amount FROM balances WHERE account_id = '$third'").single().toBigDecimal())
            .isEqualByComparingTo("0.01")
        assertThat(query("SELECT (released_at IS NULL)::text FROM balance_holds WHERE account_id = '$third'"))
            .containsExactly("true")
        assertThat(outbox(third)).containsExactly("HOLD_PLACED:false")
    }

    private fun assertRejectedReplay(payload: String) {
        KafkaConsumer<String, String>(
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to broker,
                ConsumerConfig.GROUP_ID_CONFIG to "synthetic-hold-origin-proof",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java.name,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java.name,
            ),
        ).use { consumer ->
            consumer.subscribe(listOf("openbank.dlq.balance.ledger-events-in"))
            val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
            while (System.nanoTime() < deadline) {
                val entry = consumer.poll(Duration.ofMillis(200)).firstOrNull { it.value() == payload }
                if (entry != null) {
                    assertThat(entry.headers().lastHeader("dead-letter-reason")).isNotNull()
                    return
                }
            }
        }
        error("The changed-origin replay did not reach the DLQ")
    }

    private fun place(
        accountId: String,
        reference: UUID,
        amount: String = "0.01",
        synthetic: Boolean = true,
        key: UUID? = reference,
    ) = given().contentType("application/json")
        .apply {
            if (synthetic && key != null) header("Idempotency-Key", key.toString())
        }
        .body(
            """
            {"amount":$amount,"currency":"CZK","reason":"payment $reference",
            "referenceId":"$reference","ttlSeconds":600}
            """.trimIndent(),
        )
        .post("/api/v1/balances/$accountId/holds" + if (synthetic) "/synthetic" else "")

    private fun amount(column: String): BigDecimal {
        val sql = "SELECT $column FROM balances WHERE account_id = '$SOURCE_ACCOUNT' AND currency = 'CZK'"
        return BigDecimal(query(sql).single())
    }

    private fun outbox(account: String = SOURCE_ACCOUNT): List<String> = query(
        "SELECT event_type || ':' || COALESCE(synthetic, false) FROM balance_outbox WHERE aggregate_id = '$account' " +
            "AND event_type IN ('HOLD_PLACED', 'HOLD_RELEASED', 'BALANCE_UPDATED') ORDER BY id",
    )

    private fun query(sql: String): List<String> = db.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    companion object {
        private const val LEDGER_TOPIC = "openbank.ledger.journal.posted"
        private const val SOURCE_ACCOUNT = "94444444-5555-4666-8777-888888888888"
        private const val RETURN_ACCOUNT = "94444444-5555-4666-8777-888888888889"
        private lateinit var holdId: String
    }
}
