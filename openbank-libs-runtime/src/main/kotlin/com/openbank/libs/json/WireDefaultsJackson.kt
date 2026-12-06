package com.openbank.libs.json

import com.fasterxml.jackson.core.json.JsonWriteFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import io.quarkus.jackson.ObjectMapperCustomizer
import jakarta.inject.Singleton

/**
 * The Jackson features whose default flips between Jackson 2 and Jackson 3 and which can change
 * what goes over the wire, pinned to the value the fleet has today (Jackson 2).
 *
 * The set was derived by comparing defaults by name, Jackson 2.23.0 against 3.1.8, across: every
 * Mapper/Serialization/Deserialization feature (Jackson 3 moved some of them to `EnumFeature` and
 * `DateTimeFeature`), the `DatatypeFeature` enums `JsonNodeFeature` and `EnumFeature`, jsr310's
 * `JavaTimeFeature` (Jackson 3's `DateTimeFeature`), and the jackson-core stream and factory
 * features. Not covered: other modules (Kotlin, JDK8 and so on). Two flips are deliberately NOT pinned here, because Quarkus
 * already sets them and Jackson 3's new default agrees with the Quarkus value:
 * `WRITE_DATES_AS_TIMESTAMPS` (`quarkus.jackson.write-dates-as-timestamps=false`) and
 * `FAIL_ON_UNKNOWN_PROPERTIES` (`quarkus.jackson.fail-on-unknown-properties=false`).
 *
 * The jackson-core stream features (JsonWrite/JsonRead/StreamRead/StreamWrite/factory features,
 * core 2.23.0 vs 3.1.8, compared by `enabledByDefault`) flip in four places. Only
 * `COMBINE_UNICODE_SURROGATES_IN_UTF8` changes bytes on the wire (an emoji as a `\uXXXX\uXXXX`
 * escape pair today, raw 4-byte UTF-8 under Jackson 3), so it is pinned in [generator].
 * `USE_FAST_DOUBLE_PARSER` / `USE_FAST_BIG_NUMBER_PARSER` select a faster parser for the same
 * numeric value, and `INTERN_FIELD_NAMES` (renamed `INTERN_PROPERTY_NAMES`) is a memory-only
 * setting, so neither is pinned.
 *
 * `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES` is pinned to `true` in [node]: Jackson 3 keeps
 * `1.10` as `1.10` in a `JsonNode` (`valueToTree`, `convertValue`, `readTree`) where today it
 * becomes `1.1`. That is an amount's scale.
 *
 * NOT pinned, because it cannot be set from here: `ONE_BASED_MONTHS` is `false` in Jackson 2
 * (jsr310 `JavaTimeFeature`) and `true` in Jackson 3 (`DateTimeFeature`). It changes how an integer
 * reads as a `java.time.Month`. Jackson 2 sets it only where `JavaTimeModule` is constructed, which
 * Quarkus owns. The Jackson 3 migration must set it to `false` explicitly.
 *
 * Every entry here is a no-op on Jackson 2 — it restates the default. It exists so the Quarkus 4
 * move (Jackson 3, #17914) cannot silently change what a service accepts or emits: a request with
 * trailing tokens would start answering 400, a `null` for a primitive field would stop decoding to
 * `0`/`false`, a `java.time.Duration` would serialise as an ISO-8601 string instead of a number, and
 * a `@JsonView` would drop un-annotated properties. Any of those is a breaking API change hidden
 * inside a framework bump. So would response property order (`SORT_PROPERTIES_ALPHABETICALLY`)
 * and enums switching from `name()` to `toString()` (`WRITE_/READ_ENUMS_USING_TO_STRING`). Changing one of these values is a deliberate,
 * versioned API decision — not something to inherit.
 *
 * `fail-on-empty-beans` and `write-durations-as-timestamps` also have Quarkus keys; they are set in
 * this module's `microprofile-config.properties`. Quarkus applies the effective service
 * configuration for these two features. Standalone callers get both pins from [apply].
 */
object WireDefaults {
    val deserialization: Map<DeserializationFeature, Boolean> =
        mapOf(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS to false,
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES to false,
            DeserializationFeature.READ_ENUMS_USING_TO_STRING to false,
        )
    val serialization: Map<SerializationFeature, Boolean> =
        mapOf(
            SerializationFeature.FAIL_ON_EMPTY_BEANS to true,
            SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS to true,
            SerializationFeature.WRITE_ENUMS_USING_TO_STRING to false,
            SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY to true,
        )
    val generator: Map<JsonWriteFeature, Boolean> =
        mapOf(
            JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8 to false,
        )
    val node: Map<JsonNodeFeature, Boolean> =
        mapOf(
            JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES to true,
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

    fun apply(objectMapper: ObjectMapper) = applyFeatures(objectMapper, serialization)
}

@Suppress("DEPRECATION") // ObjectMapper.configure(MapperFeature) is the only post-build hook in Jackson 2.
private fun applyFeatures(
    objectMapper: ObjectMapper,
    serializationFeatures: Map<SerializationFeature, Boolean>,
) {
    WireDefaults.deserialization.forEach { (feature, on) -> objectMapper.configure(feature, on) }
    serializationFeatures.forEach { (feature, on) -> objectMapper.configure(feature, on) }
    WireDefaults.mapper.forEach { (feature, on) -> objectMapper.configure(feature, on) }
    WireDefaults.node.forEach { (feature, on) -> objectMapper.configure(feature, on) }
    WireDefaults.generator.forEach { (feature, on) -> objectMapper.factory.configure(feature.mappedFeature(), on) }
}

/** Applies [WireDefaults] to every service's `ObjectMapper` (same discovery path as `NulByteObjectMapperCustomizer`). */
@Singleton
class WireDefaultsObjectMapperCustomizer : ObjectMapperCustomizer {
    // Apply shared defaults before ordinary service customizers. Quarkus owns its configured features.
    override fun priority(): Int = ObjectMapperCustomizer.MAXIMUM_PRIORITY

    override fun customize(objectMapper: ObjectMapper) =
        applyFeatures(
            objectMapper,
            WireDefaults.serialization - setOf(
                SerializationFeature.FAIL_ON_EMPTY_BEANS,
                SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS,
            ),
        )
}
