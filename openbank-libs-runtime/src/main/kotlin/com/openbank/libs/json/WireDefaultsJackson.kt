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
 * The Jackson features whose default flips between Jackson 2 and Jackson 3, pinned to the value
 * the fleet's wire format has today (Jackson 2).
 *
 * Every entry here is a no-op on Jackson 2 — it restates the default. It exists so the Quarkus 4
 * move (Jackson 3, #17914) cannot silently change what a service accepts or emits: a request with
 * trailing tokens would start answering 400, a `null` for a primitive field would stop decoding to
 * `0`/`false`, a `java.time.Duration` would serialise as an ISO-8601 string instead of a number, and
 * a `@JsonView` would drop un-annotated properties. Any of those is a breaking API change hidden
 * inside a framework bump. Changing one of these values is a deliberate, versioned API decision —
 * not something to inherit.
 *
 * `fail-on-empty-beans` and `write-durations-as-timestamps` also have Quarkus keys; they are set in
 * this module's `microprofile-config.properties` as well, so the pin survives a customizer that is
 * rewritten for the Jackson 3 builder API.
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
        )

    /** Jackson 3 moved `READ_/WRITE_ENUMS_USING_TO_STRING` out of Deserialization/SerializationFeature. */
    val enums: Map<EnumFeature, Boolean> =
        mapOf(
            EnumFeature.READ_ENUMS_USING_TO_STRING to false,
            EnumFeature.WRITE_ENUMS_USING_TO_STRING to false,
        )

    /**
     * `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES`: Jackson 2 normalised `1.10` to `1.1` when a
     * `BigDecimal` became a tree node; Jackson 3 keeps the scale. Money and fingerprinting go through
     * trees (`valueToTree`), so the flip would change both bytes on the wire and idempotency hashes.
     */
    val nodes: Map<JsonNodeFeature, Boolean> =
        mapOf(
            JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES to true,
        )

    /** jackson-core generator: an emoji stays a `\uXXXX\uXXXX` escape pair, not raw 4-byte UTF-8. */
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

    /** Jackson 3 mappers are immutable: the pin is applied to the builder, before the mapper exists. */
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
 * Applies [WireDefaults] to every service's `JsonMapper` builder (same discovery path as
 * `NulByteObjectMapperCustomizer`).
 *
 * Under Quarkus 4 the `quarkus.jackson.*` keys for six of these features (set in this module's
 * `microprofile-config.properties`) are applied by Quarkus' own customizer, which shares
 * [JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY] with this one — so their relative order is not
 * defined. Where both set a feature they carry the same value, so either order yields the pinned mapper; the config keys are
 * the primary pin and this customizer is the belt that a config edit alone cannot remove.
 */
@Singleton
class WireDefaultsObjectMapperCustomizer : JsonMapperBuilderCustomizer {
    // Run first, so a service-local customizer that deliberately changes one of these still wins.
    override fun priority(): Int = JsonMapperBuilderCustomizer.MAXIMUM_PRIORITY

    override fun customize(builder: JsonMapper.Builder) = WireDefaults.apply(builder)
}
