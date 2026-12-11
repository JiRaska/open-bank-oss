// SPDX-License-Identifier: Apache-2.0

package com.openbank.productcatalog

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import java.time.Duration

@QuarkusTest
@TestProfile(CatalogJacksonConfigOverrideTest.JacksonOverrideProfile::class)
@QuarkusTestResource(
    value = PostgresTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_products")],
    restrictToAnnotatedClass = true,
)
class CatalogJacksonConfigOverrideTest {
    @Inject
    lateinit var mapper: ObjectMapper

    @Test
    fun `service settings control empty bean and duration serialization`() {
        assertThat(mapper.isEnabled(SerializationFeature.FAIL_ON_EMPTY_BEANS)).isFalse()
        assertThat(mapper.isEnabled(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)).isFalse()
        assertThat(mapper.writeValueAsString(Any())).isEqualTo("{}")
        assertThat(mapper.writeValueAsString(Duration.ofSeconds(90))).isEqualTo("\"PT1M30S\"")
    }

    class JacksonOverrideProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.jackson.fail-on-empty-beans" to "false",
            "quarkus.jackson.write-durations-as-timestamps" to "false",
        )
    }
}
