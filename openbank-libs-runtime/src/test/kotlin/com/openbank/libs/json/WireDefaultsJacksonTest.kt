package com.openbank.libs.json

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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
    }

    @Test
    fun `the customizer leaves the mapper with exactly the pinned values`() {
        val mapper = ObjectMapper()
        // Start from the opposite of every pinned value, so the assertion proves the customizer sets each value.
        WireDefaults.deserialization.forEach { (f, v) -> mapper.configure(f, !v) }
        WireDefaults.serialization.forEach { (f, v) -> mapper.configure(f, !v) }
        @Suppress("DEPRECATION")
        WireDefaults.mapper.forEach { (f, v) -> mapper.configure(f, !v) }
        WireDefaultsObjectMapperCustomizer().customize(mapper)
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.mapper.forEach { (f, v) -> assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
    }

    @Test
    fun `wire behaviour - trailing tokens accepted, null primitive decodes, duration is numeric`() {
        val mapper = ObjectMapper().registerModule(JavaTimeModule()).also {
            WireDefaultsObjectMapperCustomizer().customize(it)
        }
        assertThat(mapper.readTree("""{"a":1} {"b":2}""").get("a").asInt()).isEqualTo(1)
        assertThat(mapper.readValue("null", Long::class.javaPrimitiveType)).isEqualTo(0L)
        assertThat(mapper.writeValueAsString(Duration.ofSeconds(90))).isEqualTo("90.000000000")
    }

    @Test
    fun `the quarkus keys pin the same values`() {
        val props = Properties()
        javaClass.getResourceAsStream("/META-INF/microprofile-config.properties").use { props.load(it) }
        assertThat(props.getProperty("quarkus.jackson.fail-on-empty-beans")).isEqualTo("true")
        assertThat(props.getProperty("quarkus.jackson.write-durations-as-timestamps")).isEqualTo("true")
    }
}
