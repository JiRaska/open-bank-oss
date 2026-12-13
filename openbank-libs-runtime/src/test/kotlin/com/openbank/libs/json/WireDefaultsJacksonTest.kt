package com.openbank.libs.json

import com.fasterxml.jackson.core.json.JsonWriteFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.util.Properties

/**
 * Pins the Jackson features whose default flips in Jackson 3 (#17914) to today's wire behaviour.
 * The first test is what makes the pin honest: each pinned value must equal the Jackson 2 default,
 * so this PR changes nothing today and the Quarkus 4 bump inherits nothing.
 */
class WireDefaultsJacksonTest {
    private val jackson2Defaults = ObjectMapper()

    @Test
    fun `every pinned value equals the current Jackson 2 default`() {
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(jackson2Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(jackson2Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.mapper.forEach { (f, v) ->
            assertThat(jackson2Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.node.forEach { (f, v) ->
            assertThat(jackson2Defaults.deserializationConfig.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.generator.forEach { (f, v) ->
            assertThat(jackson2Defaults.factory.isEnabled(f.mappedFeature())).describedAs(f.name).isEqualTo(v)
        }
    }

    @Test
    fun `standalone apply leaves the mapper with exactly the pinned values`() {
        val mapper = ObjectMapper()
        // Start from the opposite of every pinned value, so the assertion proves apply sets each value.
        WireDefaults.deserialization.forEach { (f, v) -> mapper.configure(f, !v) }
        WireDefaults.serialization.forEach { (f, v) -> mapper.configure(f, !v) }
        @Suppress("DEPRECATION")
        WireDefaults.mapper.forEach { (f, v) -> mapper.configure(f, !v) }
        WireDefaults.generator.forEach { (f, v) -> mapper.factory.configure(f.mappedFeature(), !v) }
        WireDefaults.node.forEach { (f, v) -> mapper.configure(f, !v) }
        WireDefaults.apply(mapper)
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.mapper.forEach { (f, v) ->
            assertThat(mapper.serializationConfig.isEnabled(f)).describedAs("serialization %s", f.name).isEqualTo(v)
            assertThat(mapper.deserializationConfig.isEnabled(f)).describedAs("deserialization %s", f.name).isEqualTo(v)
        }
        WireDefaults.node.forEach { (f, v) ->
            assertThat(mapper.deserializationConfig.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.generator.forEach { (f, v) ->
            assertThat(mapper.factory.isEnabled(f.mappedFeature())).describedAs(f.name).isEqualTo(v)
        }
    }

    @Test
    fun `wire behaviour - trailing tokens accepted, null primitive decodes, duration is numeric`() {
        val mapper = ObjectMapper().registerModule(JavaTimeModule()).also {
            WireDefaults.apply(it)
        }
        assertThat(mapper.readTree("""{"a":1} {"b":2}""").get("a").asInt()).isEqualTo(1)
        assertThat(mapper.readValue("null", Long::class.javaPrimitiveType)).isEqualTo(0L)
        assertThat(mapper.writeValueAsString(Duration.ofSeconds(90))).isEqualTo("90.000000000")
    }

    @Test
    fun `wire behaviour - a BigDecimal in a JsonNode loses trailing zeroes even when stripping was off`() {
        val mapper = ObjectMapper()
        mapper.configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)
        WireDefaults.apply(mapper)
        assertThat(mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(BigDecimal("1.10")).decimalValue())
            .isEqualTo(BigDecimal("1.1"))
    }

    @Test
    fun `wire behaviour - a surrogate pair is written as escapes even when the factory had combined it`() {
        val mapper = ObjectMapper()
        mapper.factory.configure(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8.mappedFeature(), true)
        WireDefaults.apply(mapper)
        val bytes = mapper.writeValueAsBytes("\uD83D\uDE00")
        assertThat(String(bytes, Charsets.UTF_8)).isEqualTo("\"\\uD83D\\uDE00\"")
    }

    @Test
    fun `the CDI customizer leaves both Quarkus serialization settings untouched`() {
        val features = listOf(
            SerializationFeature.FAIL_ON_EMPTY_BEANS,
            SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS,
        )
        for (disabled in features) {
            val mapper = ObjectMapper().disable(disabled).enable(SerializationFeature.WRITE_ENUMS_USING_TO_STRING)

            WireDefaultsObjectMapperCustomizer().customize(mapper)

            assertThat(mapper.isEnabled(disabled)).isFalse()
            assertThat(mapper.isEnabled(features.single { it != disabled })).isTrue()
            assertThat(mapper.isEnabled(SerializationFeature.WRITE_ENUMS_USING_TO_STRING)).isFalse()
        }
    }

    @Test
    fun `the quarkus keys pin the same values`() {
        val props = Properties()
        javaClass.getResourceAsStream("/META-INF/microprofile-config.properties").use { props.load(it) }
        assertThat(props.getProperty("quarkus.jackson.fail-on-empty-beans")).isEqualTo("true")
        assertThat(props.getProperty("quarkus.jackson.write-durations-as-timestamps")).isEqualTo("true")
    }
}
