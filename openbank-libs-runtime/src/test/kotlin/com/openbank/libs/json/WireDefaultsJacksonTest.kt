package com.openbank.libs.json

import io.quarkus.jackson.JsonMapperBuilderCustomizer
import io.quarkus.jackson.runtime.ConfigurationCustomizer
import io.quarkus.jackson.runtime.JacksonBuildTimeConfig
import io.quarkus.jackson.runtime.JacksonSupport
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
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.time.Duration
import java.time.Month
import java.time.ZoneId
import java.util.Optional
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

    /** Quarkus' real ConfigurationCustomizer, fed every `quarkus.jackson.*` boolean as [value]. */
    private fun quarkusConfig(value: Boolean): ConfigurationCustomizer {
        val cfg = Proxy.newProxyInstance(
            JacksonBuildTimeConfig::class.java.classLoader,
            arrayOf(JacksonBuildTimeConfig::class.java),
        ) { _, m, _ ->
            when (m.returnType) {
                Boolean::class.javaPrimitiveType -> value
                ZoneId::class.java -> ZoneId.of("UTC")
                Optional::class.java -> Optional.empty<Any>()
                else -> error("unexpected ${m.name}")
            }
        } as JacksonBuildTimeConfig
        val support = JacksonSupport { Optional.empty() }
        return ConfigurationCustomizer(cfg, support)
    }

    /** Applies both customizers the way Quarkus' JsonMapperProducer does: descending priority. */
    private fun quarkusPipeline(value: Boolean): JsonMapper {
        val customizers = listOf<JsonMapperBuilderCustomizer>(
            WireDefaultsObjectMapperCustomizer(),
            quarkusConfig(value),
        )
            .sorted()
        val builder = JsonMapper.builder()
        customizers.forEach { it.customize(builder) }
        return builder.build()
    }

    @Test
    fun `the CDI customizer runs right after Quarkus config and before service customizers`() {
        assertThat(WireDefaultsObjectMapperCustomizer().priority())
            .isEqualTo(JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY - 1)
        assertThat(quarkusConfig(true).priority()).isEqualTo(JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY)
        assertThat(WireDefaultsObjectMapperCustomizer().priority())
            .isGreaterThan(JsonMapperBuilderCustomizer.DEFAULT_PRIORITY)
    }

    @Test
    fun `a service's quarkus jackson keys win over the CDI customizer, either value`() {
        for (value in listOf(true, false)) {
            val m = quarkusPipeline(value)
            QUARKUS_OWNED_DESERIALIZATION.forEach { assertThat(m.isEnabled(it)).describedAs(it.name).isEqualTo(value) }
            QUARKUS_OWNED_SERIALIZATION.forEach { assertThat(m.isEnabled(it)).describedAs(it.name).isEqualTo(value) }
            QUARKUS_OWNED_MAPPER.forEach { assertThat(m.isEnabled(it)).describedAs(it.name).isEqualTo(value) }
            QUARKUS_OWNED_DATE_TIME.forEach {
                assertThat(m.deserializationConfig().isEnabled(it)).describedAs(it.name).isEqualTo(value)
            }
            // Features with no Quarkus key still carry the pin.
            assertThat(m.deserializationConfig().isEnabled(DateTimeFeature.ONE_BASED_MONTHS)).isFalse()
            assertThat(m.deserializationConfig().isEnabled(EnumFeature.WRITE_ENUMS_USING_TO_STRING)).isFalse()
            assertThat(m.isEnabled(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)).isFalse()
            assertThat(m.isEnabled(SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY)).isTrue()
            assertThat(String(m.writeValueAsBytes("😀"), Charsets.UTF_8)).isEqualTo("\"\\uD83D\\uDE00\"")
        }
    }

    @Test
    fun `every feature the CDI customizer skips is pinned by a quarkus key instead`() {
        val props = Properties()
        javaClass.getResourceAsStream("/META-INF/microprofile-config.properties").use { props.load(it) }
        val keyed = mapOf(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS.name to "fail-on-trailing-tokens",
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES.name to "fail-on-null-for-primitives",
            SerializationFeature.FAIL_ON_EMPTY_BEANS.name to "fail-on-empty-beans",
            DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS.name to "write-durations-as-timestamps",
            MapperFeature.DEFAULT_VIEW_INCLUSION.name to "default-view-inclusion",
            MapperFeature.USE_GETTERS_AS_SETTERS.name to "use-getters-as-setters",
            MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS.name to "allow-final-fields-as-mutators",
        )
        val skipped = (
            QUARKUS_OWNED_DESERIALIZATION + QUARKUS_OWNED_SERIALIZATION + QUARKUS_OWNED_DATE_TIME +
                QUARKUS_OWNED_MAPPER
            )
            .map { (it as Enum<*>).name }
        assertThat(keyed.keys).containsExactlyInAnyOrderElementsOf(skipped)
        val all =
            WireDefaults.deserialization + WireDefaults.serialization + WireDefaults.dateTime + WireDefaults.mapper
        all.filterKeys { (it as Enum<*>).name in keyed }.forEach { (f, v) ->
            val name = (f as Enum<*>).name
            assertThat(
                props.getProperty("quarkus.jackson.${keyed.getValue(name)}"),
            ).describedAs(name).isEqualTo(v.toString())
        }
    }

    @Test
    fun `wire bytes - an integer month is zero-based, as on Jackson 2`() {
        assertThat(pinned.readValue("1", Month::class.java)).isEqualTo(Month.FEBRUARY)
        // Negative control: Jackson 3's default reads it one-based.
        assertThat(jackson3Defaults.readValue("1", Month::class.java)).isEqualTo(Month.JANUARY)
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
        assertThat(props.getProperty("quarkus.jackson.allow-final-fields-as-mutators")).isEqualTo("true")
    }
}
