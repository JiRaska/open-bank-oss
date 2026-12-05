# WireDefaults: the Jackson features that flip in Jackson 3, pinned to today's wire format

`com.openbank.libs.json.WireDefaults` (libs-runtime) restates, for every service's `ObjectMapper`,
the value each Jackson feature has **today** (Jackson 2) where Jackson 3 changes the default
(issue #17914). `WireDefaultsObjectMapperCustomizer` applies it at
`ObjectMapperCustomizer.MAXIMUM_PRIORITY`, so it runs first and a service-local customizer that
deliberately changes one of these values still wins.

On Jackson 2 every entry is a no-op. The point is the Quarkus 4 / Jackson 3 upgrade: without the
pin, a framework bump would silently change what the fleet accepts and emits.

| Feature | Pinned | What Jackson 3's default would change |
|---|---|---|
| `DeserializationFeature.FAIL_ON_TRAILING_TOKENS` | `false` | a body with trailing tokens starts answering 400 |
| `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES` | `false` | `null` for a primitive stops decoding to `0`/`false` |
| `SerializationFeature.FAIL_ON_EMPTY_BEANS` | `true` | an empty bean serialises instead of failing |
| `SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS` | `true` | a `Duration` serialises as an ISO-8601 string, not a number |
| `MapperFeature.DEFAULT_VIEW_INCLUSION` | `true` | a `@JsonView` drops un-annotated properties |
| `MapperFeature.USE_GETTERS_AS_SETTERS` | `true` | collection getters stop acting as setters |
| `MapperFeature.SORT_PROPERTIES_ALPHABETICALLY` | `false` | response properties reorder alphabetically |
| `SerializationFeature.WRITE_ENUMS_USING_TO_STRING` | `false` | enums serialise via `toString()`, not `name()` |
| `DeserializationFeature.READ_ENUMS_USING_TO_STRING` | `false` | enums decode via `toString()`, not `name()` |
| `SerializationFeature.FAIL_ON_ORDER_MAP_BY_INCOMPARABLE_KEY` | `true` | (only with `ORDER_MAP_ENTRIES_BY_KEYS`) unsortable maps stop failing |
| `MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS` | `true` | final fields stop being written on deserialisation |
| `MapperFeature.ALLOW_VOID_VALUED_PROPERTIES` | `false` | `void` getters become properties |
| `MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX` | `false` | names of fields like `xValue` change |
| `JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES` | `true` | `1.10` stays `1.10` in a `JsonNode` (`valueToTree`/`convertValue`/`readTree`) instead of `1.1` |
| `JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8` | `false` | an emoji is written as raw 4-byte UTF-8 instead of a `\uXXXX\uXXXX` escape pair |

The set was derived by comparing defaults by name, Jackson 2.23.0 against 3.1.8, across: every
Mapper/Serialization/Deserialization feature (Jackson 3 moved some of them to `EnumFeature` and
`DateTimeFeature`), the `DatatypeFeature` enums `JsonNodeFeature` and `EnumFeature`, jsr310's
`JavaTimeFeature` (Jackson 3's `DateTimeFeature`), and the jackson-core stream and factory
features. Other modules (Kotlin, JDK8 and so on) were not compared. Two flips are deliberately not pinned:
`WRITE_DATES_AS_TIMESTAMPS` and `FAIL_ON_UNKNOWN_PROPERTIES` are already `false` through Quarkus's
own `quarkus.jackson.*` defaults, which equal Jackson 3's new defaults.

The jackson-core stream features (`JsonWriteFeature`, `JsonReadFeature`, `StreamReadFeature`,
`StreamWriteFeature`, factory features; core 2.23.0 vs 3.1.8, by `enabledByDefault`) flip in four
places. Only `COMBINE_UNICODE_SURROGATES_IN_UTF8` is pinned (above). `USE_FAST_DOUBLE_PARSER` and
`USE_FAST_BIG_NUMBER_PARSER` (`false` → `true`) choose a faster parser for the same value.
`INTERN_FIELD_NAMES`, renamed `INTERN_PROPERTY_NAMES` (`true` → `false`), only affects memory. None
of the three changes what goes over the wire, so they are left at Jackson 3's defaults.

**Not pinned, and the Jackson 3 migration must handle it:** `ONE_BASED_MONTHS` is `false` in
Jackson 2 (jsr310 `JavaTimeFeature`) and `true` in Jackson 3 (`DateTimeFeature`). It changes how an
integer reads as a `java.time.Month`. Jackson 2 sets it only where `JavaTimeModule` is constructed,
which Quarkus owns, so this customizer cannot pin it. Set it to `false` explicitly when moving to
Jackson 3.

`fail-on-empty-beans` and `write-durations-as-timestamps` are also set as `quarkus.jackson.*` keys
in libs-runtime's `META-INF/microprofile-config.properties` (ordinal 100, so a service's own config
still overrides). That way the pin survives when the customizer is rewritten for the Jackson 3
builder API.

Changing any of these values is a versioned API decision. Do not let it arrive with a framework
upgrade.

`WireDefaultsJacksonTest` asserts that each pinned value equals the Jackson 2 default, and that the
customizer sets every pinned value (Deserialization, Serialization, Mapper, JsonNode and JsonWrite features) on a mapper
where each one was first flipped to the opposite value. It cannot check the Jackson 3 defaults
themselves; this module does not have Jackson 3 on its classpath.
