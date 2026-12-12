package com.openbank.libs.json

import io.quarkus.jackson.JsonMapperBuilderCustomizer
import jakarta.inject.Singleton
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper

/**
 * The Jackson features whose default flips between Jackson 2 and Jackson 3 and which can change
 * what goes over the wire, pinned to the value the fleet has today (Jackson 2).
 *
 * The set was derived by comparing defaults by name, Jackson 2.23.0 against 3.1.8, across: every
 * Mapper/Serialization/Deserialization feature (Jackson 3 moved some of them to `EnumFeature` and
 * `DateTimeFeature`), the `DatatypeFeature` enums `JsonNodeFeature` and `EnumFeature`, jsr310's
 * `JavaTimeFeature` (Jackson 3's `DateTimeFeature`), and the jackson-core stream and factory
 * features. Not covered: other modules (Kotlin, JDK8 and so on). Two flips are deliberately NOT
 * pinned here, because Quarkus already sets them and Jackson 3's new default agrees with the
 * Quarkus value: `WRITE_DATES_AS_TIMESTAMPS` (`quarkus.jackson.write-dates-as-timestamps=false`)
 * and `FAIL_ON_UNKNOWN_PROPERTIES` (`quarkus.jackson.fail-on-unknown-properties=false`).
 *
 * The jackson-core stream features (JsonWrite/JsonRead/StreamRead/StreamWrite/factory features,
 * core 2.23.0 vs 3.1.8, compared by `enabledByDefault`) flip in four places. Only
 * `COMBINE_UNICODE_SURROGATES_IN_UTF8` changes bytes on the wire (an emoji as a `\uXXXX\uXXXX`
 * escape pair today, raw 4-byte UTF-8 under Jackson 3), so it is pinned in [generator].
 * `USE_FAST_DOUBLE_PARSER` / `USE_FAST_BIG_NUMBER_PARSER` select a faster parser for the same
 * numeric value, and `INTERN_FIELD_NAMES` (renamed `INTERN_PROPERTY_NAMES`) is a memory-only
 * setting, so neither is pinned.
 *
 * [nodes] pins `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES`: Jackson 3 keeps `1.10` as
 * `1.10` in a `JsonNode` (`valueToTree`, `convertValue`, `readTree`) where Jackson 2 makes it
 * `1.1`. That is an amount's scale.
 *
 * Every entry restates the Jackson 2 default. It exists so the Quarkus 4 move (Jackson 3, #17914)
 * cannot silently change what a service accepts or emits: a request with trailing tokens would
 * start answering 400, a `null` for a primitive field would stop decoding to `0`/`false`, a
 * `java.time.Duration` would serialise as an ISO-8601 string instead of a number, and a
 * `@JsonView` would drop un-annotated properties. Response property order and enum names would
 * change too. Changing one of these values is a deliberate, versioned API decision.
 *
 * Seven of these features also have `quarkus.jackson.*` keys; they are pinned through those keys in
 * this module's `microprofile-config.properties`, so the effective service configuration wins.
 * Standalone callers get every pin from [apply].
 */
object WireDefaults {
    val deserialization: Map<DeserializationFeature, Boolean> =
        mapOf(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS to false,
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES to false,
        )

    val serialization: Map<SerializationFeature, Boolean> =
        mapOf(
            SerializationFeature.FAIL_ON_EMPTY_BEANS to true,
            SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY to true,
        )

    /** Jackson 3 moved the java.time switches out of [SerializationFeature] into [DateTimeFeature]. */
    val dateTime: Map<DateTimeFeature, Boolean> =
        mapOf(
            DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS to true,
            DateTimeFeature.ONE_BASED_MONTHS to false,
        )

    /** Jackson 3 moved `READ_/WRITE_ENUMS_USING_TO_STRING` out of the mapper feature enums. */
    val enums: Map<EnumFeature, Boolean> =
        mapOf(
            EnumFeature.READ_ENUMS_USING_TO_STRING to false,
            EnumFeature.WRITE_ENUMS_USING_TO_STRING to false,
        )

    /** Preserve BigDecimal scale normalisation for money trees and idempotency fingerprints. */
    val nodes: Map<JsonNodeFeature, Boolean> =
        mapOf(
            JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES to true,
        )

    /** jackson-core generator: an emoji stays a `\uXXXX\uXXXX` escape pair, not raw UTF-8. */
    val generator: Map<JsonWriteFeature, Boolean> =
        mapOf(
            JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8 to false,
        )

    val mapper: Map<MapperFeature, Boolean> =
        mapOf(
            MapperFeature.DEFAULT_VIEW_INCLUSION to true,
            MapperFeature.USE_GETTERS_AS_SETTERS to true,
            MapperFeature.SORT_PROPERTIES_ALPHABETICALLY to false,
            MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS to true,
            MapperFeature.ALLOW_VOID_VALUED_PROPERTIES to false,
            MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX to false,
        )

    /** Jackson 3 mappers are immutable: pins are applied to the builder before the mapper exists. */
    fun apply(builder: JsonMapper.Builder) {
        deserialization.forEach { (feature, on) -> builder.configure(feature, on) }
        serialization.forEach { (feature, on) -> builder.configure(feature, on) }
        dateTime.forEach { (feature, on) -> builder.configure(feature, on) }
        enums.forEach { (feature, on) -> builder.configure(feature, on) }
        nodes.forEach { (feature, on) -> builder.configure(feature, on) }
        generator.forEach { (feature, on) -> builder.configure(feature, on) }
        mapper.forEach { (feature, on) -> builder.configure(feature, on) }
    }
}

/**
 * Features that Quarkus' own `ConfigurationCustomizer` (priority [JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY])
 * drives from a `quarkus.jackson.*` key. This module pins each of them through that key in
 * `META-INF/microprofile-config.properties` (ordinal 100), so a service's own value overrides it.
 * The CDI customizer runs AFTER Quarkus' (priority `MAXIMUM_PRIORITY - 1`, customizers are applied
 * in descending priority) and must therefore leave these untouched, or it would silently undo the
 * service's configuration.
 */
internal val QUARKUS_OWNED_DESERIALIZATION = setOf(
    DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
)
internal val QUARKUS_OWNED_SERIALIZATION = setOf(SerializationFeature.FAIL_ON_EMPTY_BEANS)
internal val QUARKUS_OWNED_DATE_TIME = setOf(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
internal val QUARKUS_OWNED_MAPPER = setOf(
    MapperFeature.DEFAULT_VIEW_INCLUSION,
    MapperFeature.USE_GETTERS_AS_SETTERS,
    MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS,
)

/** Applies the shared defaults to every service's `JsonMapper` builder. */
@Singleton
class WireDefaultsObjectMapperCustomizer : JsonMapperBuilderCustomizer {
    // Directly after Quarkus' ConfigurationCustomizer (MAXIMUM_PRIORITY), before ordinary service
    // customizers (DEFAULT_PRIORITY), so both a service's quarkus.jackson.* keys and its own
    // customizers win over these defaults.
    override fun priority(): Int = JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY - 1

    override fun customize(builder: JsonMapper.Builder) {
        (WireDefaults.deserialization - QUARKUS_OWNED_DESERIALIZATION).forEach { (f, on) -> builder.configure(f, on) }
        (WireDefaults.serialization - QUARKUS_OWNED_SERIALIZATION).forEach { (f, on) -> builder.configure(f, on) }
        (WireDefaults.dateTime - QUARKUS_OWNED_DATE_TIME).forEach { (f, on) -> builder.configure(f, on) }
        WireDefaults.enums.forEach { (f, on) -> builder.configure(f, on) }
        WireDefaults.nodes.forEach { (f, on) -> builder.configure(f, on) }
        WireDefaults.generator.forEach { (f, on) -> builder.configure(f, on) }
        (WireDefaults.mapper - QUARKUS_OWNED_MAPPER).forEach { (f, on) -> builder.configure(f, on) }
    }
}
