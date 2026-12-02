package com.openbank.libs.json

import io.quarkus.jackson.JsonMapperBuilderCustomizer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.Properties

/**
 * Pins the Jackson features whose default flipped in Jackson 3 (#17914) to the Jackson 2 wire
 * behaviour the fleet shipped with. Under Quarkus 4 the mapper IS Jackson 3, so the honesty check
 * is now the other way round: the table must hold the Jackson 2 values (written out literally
 * below) and, for the four that flipped, differ from the Jackson 3 default — otherwise the pin
 * would be decorative.
 */
class WireDefaultsJacksonTest {
    private val jackson3Defaults = JsonMapper.builder().build()

    @Test
    fun `the table holds the Jackson 2 values`() {
        assertThat(WireDefaults.deserialization).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS to false,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES to false,
            ),
        )
        assertThat(WireDefaults.serialization).containsExactlyInAnyOrderEntriesOf(
            mapOf(SerializationFeature.FAIL_ON_EMPTY_BEANS to true),
        )
        assertThat(WireDefaults.dateTime).containsExactlyInAnyOrderEntriesOf(
            mapOf(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS to true),
        )
        assertThat(WireDefaults.mapper).containsExactlyInAnyOrderEntriesOf(
            mapOf(MapperFeature.DEFAULT_VIEW_INCLUSION to true, MapperFeature.USE_GETTERS_AS_SETTERS to true),
        )
    }

    @Test
    fun `the four flipped features really differ from the Jackson 3 default`() {
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(jackson3Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(!v)
        }
        WireDefaults.mapper.forEach { (f, v) ->
            assertThat(jackson3Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(!v)
        }
    }

    @Test
    fun `the customizer leaves the mapper with exactly the pinned values`() {
        // Start from the opposite of every pin, so the assertion proves the customizer sets each value.
        val builder = JsonMapper.builder()
        WireDefaults.deserialization.forEach { (f, v) -> builder.configure(f, !v) }
        WireDefaults.serialization.forEach { (f, v) -> builder.configure(f, !v) }
        WireDefaults.dateTime.forEach { (f, v) -> builder.configure(f, !v) }
        WireDefaults.mapper.forEach { (f, v) -> builder.configure(f, !v) }
        WireDefaultsObjectMapperCustomizer().customize(builder)
        val mapper = builder.build()
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.dateTime.forEach { (f, v) -> assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        WireDefaults.mapper.forEach { (f, v) -> assertThat(mapper.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        assertThat(
            WireDefaultsObjectMapperCustomizer().priority(),
        ).isEqualTo(JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY)
    }

    @Test
    fun `wire behaviour - trailing tokens accepted, null primitive decodes, duration is numeric`() {
        val mapper = JsonMapper.builder().also { WireDefaultsObjectMapperCustomizer().customize(it) }.build()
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
        assertThat(props.getProperty("quarkus.jackson.fail-on-trailing-tokens")).isEqualTo("false")
        assertThat(props.getProperty("quarkus.jackson.fail-on-null-for-primitives")).isEqualTo("false")
        assertThat(props.getProperty("quarkus.jackson.default-view-inclusion")).isEqualTo("true")
        assertThat(props.getProperty("quarkus.jackson.use-getters-as-setters")).isEqualTo("true")
    }
}
