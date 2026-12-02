package com.openbank.libs.json

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import io.quarkus.jackson.ObjectMapperCustomizer
import jakarta.inject.Singleton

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
            SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS to true,
        )
    val mapper: Map<MapperFeature, Boolean> =
        mapOf(
            MapperFeature.DEFAULT_VIEW_INCLUSION to true,
            MapperFeature.USE_GETTERS_AS_SETTERS to true,
        )

    @Suppress("DEPRECATION") // ObjectMapper.configure(MapperFeature) is the only post-build hook in Jackson 2.
    fun apply(objectMapper: ObjectMapper) {
        deserialization.forEach { (feature, on) -> objectMapper.configure(feature, on) }
        serialization.forEach { (feature, on) -> objectMapper.configure(feature, on) }
        mapper.forEach { (feature, on) -> objectMapper.configure(feature, on) }
    }
}

/** Applies [WireDefaults] to every service's `ObjectMapper` (same discovery path as `NulByteObjectMapperCustomizer`). */
@Singleton
class WireDefaultsObjectMapperCustomizer : ObjectMapperCustomizer {
    // Run first, so a service-local customizer that deliberately changes one of these still wins.
    override fun priority(): Int = ObjectMapperCustomizer.MAXIMUM_PRIORITY

    override fun customize(objectMapper: ObjectMapper) = WireDefaults.apply(objectMapper)
}
