package com.openbank.libs.json

import io.quarkus.jackson.JsonMapperBuilderCustomizer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Duration
import java.util.Properties

/**
 * Pins every Jackson feature whose default flipped in Jackson 3 and that can change wire bytes
 * (#17914, the table #17919 derived on Jackson 2) to the Jackson 2 value. Under Quarkus 4 the mapper
 * IS Jackson 3, so the honesty checks run the other way round: the table holds the Jackson 2 values,
 * written out literally, and EVERY entry differs from the Jackson 3 default (else the pin is
 * decorative). The wire tests assert bytes, not feature flags.
 */
class WireDefaultsJacksonTest {
    private val jackson3Defaults = JsonMapper.builder().build()
    private val pinned = JsonMapper.builder().also { WireDefaults.apply(it) }.build()

    @Test
    fun `the table holds the Jackson 2 values`() {
        assertThat(WireDefaults.deserialization).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS to false,
                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES to false,
            ),
        )
        assertThat(WireDefaults.serialization).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                SerializationFeature.FAIL_ON_EMPTY_BEANS to true,
                SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY to true,
            ),
        )
        assertThat(WireDefaults.dateTime).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS to true,
                DateTimeFeature.ONE_BASED_MONTHS to false,
            ),
        )
        assertThat(WireDefaults.enums).containsExactlyInAnyOrderEntriesOf(
            mapOf(EnumFeature.READ_ENUMS_USING_TO_STRING to false, EnumFeature.WRITE_ENUMS_USING_TO_STRING to false),
        )
        assertThat(WireDefaults.nodes).containsExactlyInAnyOrderEntriesOf(
            mapOf(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES to true),
        )
        assertThat(WireDefaults.generator).containsExactlyInAnyOrderEntriesOf(
            mapOf(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8 to false),
        )
        assertThat(WireDefaults.mapper).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                MapperFeature.DEFAULT_VIEW_INCLUSION to true,
                MapperFeature.USE_GETTERS_AS_SETTERS to true,
                MapperFeature.SORT_PROPERTIES_ALPHABETICALLY to false,
                MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS to true,
                MapperFeature.ALLOW_VOID_VALUED_PROPERTIES to false,
                MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX to false,
            ),
        )
    }

    @Test
    fun `every pinned feature really differs from the Jackson 3 default`() {
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(jackson3Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(!v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(jackson3Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(!v)
        }
        WireDefaults.mapper.forEach { (f, v) ->
            assertThat(jackson3Defaults.isEnabled(f)).describedAs(f.name).isEqualTo(!v)
        }
        val cfg = jackson3Defaults.deserializationConfig()
        WireDefaults.dateTime.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(!v) }
        WireDefaults.enums.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(!v) }
        WireDefaults.nodes.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(!v) }
        WireDefaults.generator.forEach { (f, v) ->
            assertThat(jackson3Defaults.serializationConfig().hasFormatFeature(f)).describedAs(f.name).isEqualTo(!v)
        }
    }

    @Test
    fun `standalone apply leaves the mapper with exactly the pinned values`() {
        val cfg = pinned.deserializationConfig()
        WireDefaults.deserialization.forEach { (f, v) ->
            assertThat(pinned.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.serialization.forEach { (f, v) ->
            assertThat(pinned.isEnabled(f)).describedAs(f.name).isEqualTo(v)
        }
        WireDefaults.mapper.forEach { (f, v) -> assertThat(pinned.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        WireDefaults.dateTime.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        WireDefaults.enums.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        WireDefaults.nodes.forEach { (f, v) -> assertThat(cfg.isEnabled(f)).describedAs(f.name).isEqualTo(v) }
        WireDefaults.generator.forEach { (f, v) ->
            assertThat(pinned.serializationConfig().hasFormatFeature(f)).describedAs(f.name).isEqualTo(v)
        }
    }

    @Test
    fun `the CDI customizer leaves both Quarkus settings untouched`() {
        val quarkusValues = listOf(false to true, true to false)
        for ((failOnEmptyBeans, durationsAsTimestamps) in quarkusValues) {
            val builder = JsonMapper.builder()
                .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, failOnEmptyBeans)
                .configure(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS, durationsAsTimestamps)
                .configure(EnumFeature.WRITE_ENUMS_USING_TO_STRING, true)

            WireDefaultsObjectMapperCustomizer().customize(builder)

            val mapper = builder.build()
            assertThat(mapper.isEnabled(SerializationFeature.FAIL_ON_EMPTY_BEANS)).isEqualTo(failOnEmptyBeans)
            assertThat(mapper.deserializationConfig().isEnabled(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS))
                .isEqualTo(durationsAsTimestamps)
            assertThat(mapper.deserializationConfig().isEnabled(DateTimeFeature.ONE_BASED_MONTHS)).isFalse()
            assertThat(mapper.deserializationConfig().isEnabled(EnumFeature.WRITE_ENUMS_USING_TO_STRING)).isFalse()
            assertThat(WireDefaultsObjectMapperCustomizer().priority())
                .isEqualTo(JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY)
        }
    }

    @Test
    fun `wire bytes - trailing tokens accepted, null primitive decodes, duration is numeric`() {
        assertThat(pinned.readTree("""{"a":1} {"b":2}""").get("a").asInt()).isEqualTo(1)
        assertThat(pinned.readValue("null", Long::class.javaPrimitiveType)).isEqualTo(0L)
        assertThat(pinned.writeValueAsString(Duration.ofSeconds(90))).isEqualTo("90.000000000")
    }

    @Test
    fun `wire bytes - an emoji is written as a surrogate escape pair`() {
        val bytes = pinned.writeValueAsBytes("😀")
        assertThat(String(bytes, Charsets.UTF_8)).isEqualTo("\"\\uD83D\\uDE00\"")
        // Negative control: the same value on an unpinned Jackson 3 mapper is raw 4-byte UTF-8.
        assertThat(jackson3Defaults.writeValueAsBytes("😀")).hasSize(6)
    }

    @Test
    fun `wire bytes - a BigDecimal turned into a tree loses its trailing zeros, as on Jackson 2`() {
        assertThat(pinned.writeValueAsString(pinned.valueToTree<tools.jackson.databind.JsonNode>(BigDecimal("1.10"))))
            .isEqualTo("1.1")
        assertThat(
            jackson3Defaults.writeValueAsString(
                jackson3Defaults.valueToTree<tools.jackson.databind.JsonNode>(BigDecimal("1.10")),
            ),
        )
            .isEqualTo("1.10")
    }

    enum class Side {
        BUY,
        SELL,
        ;

        override fun toString() = name.lowercase()
    }

    data class Order(val zeta: Int, val alpha: Int, val side: Side)

    @Test
    fun `wire bytes - enums by name and properties in declaration order`() {
        assertThat(
            pinned.writeValueAsString(Order(1, 2, Side.SELL)),
        ).isEqualTo("""{"zeta":1,"alpha":2,"side":"SELL"}""")
        assertThat(pinned.readValue(""""SELL"""", Side::class.java)).isEqualTo(Side.SELL)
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
