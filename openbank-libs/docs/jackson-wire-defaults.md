# WireDefaults: the Jackson features that flip in Jackson 3, pinned to today's wire format

`com.openbank.libs.json.WireDefaults` (libs-runtime) restates the Jackson 2 value of every feature
whose Jackson 3 default would change the wire format (issue #17914). Under Quarkus 4,
`WireDefaultsObjectMapperCustomizer` applies the shared settings to the immutable Jackson 3
`JsonMapper.Builder` before ordinary service-local customizers. Quarkus configuration owns the seven settings exposed as `quarkus.jackson.*` keys below.
Standalone mapper builders receive every pin.

The pins keep the Quarkus 4 / Jackson 3 upgrade from silently changing what services accept and emit.

| Feature | Pinned | What Jackson 3's default would change |
|---|---|---|
| `DeserializationFeature.FAIL_ON_TRAILING_TOKENS` | `false` | a body with trailing tokens starts answering 400 |
| `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES` | `false` | `null` for a primitive stops decoding to `0`/`false` |
| `SerializationFeature.FAIL_ON_EMPTY_BEANS` | `true` | an empty bean serialises instead of failing |
| `DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS` | `true` | a `Duration` serialises as an ISO-8601 string, not a number |
| `DateTimeFeature.ONE_BASED_MONTHS` | `false` | an integer `1` reads as February instead of January |
| `MapperFeature.DEFAULT_VIEW_INCLUSION` | `true` | when a Jackson view is active, properties without an explicit view assignment are excluded by default |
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

`ONE_BASED_MONTHS` moved from jsr310's `JavaTimeFeature` to Jackson 3's `DateTimeFeature`. The
builder customizer pins it to Jackson 2's `false`, so integer-valued `java.time.Month` decoding does
not shift by one month.

The `quarkus.jackson.*` keys in libs-runtime's `META-INF/microprofile-config.properties`
pin `fail-on-trailing-tokens`, `fail-on-null-for-primitives`, `fail-on-empty-beans`,
`write-durations-as-timestamps`, `default-view-inclusion`, `use-getters-as-setters`, and
`allow-final-fields-as-mutators`. They have ordinal 100 so a service can override them. The
shared customizer leaves these settings to Quarkus configuration. `WireDefaults.apply` applies
the full set when building a standalone mapper.

Changing any of these values is a versioned API decision. Do not let it arrive with a framework
upgrade.

`WireDefaultsJacksonTest` asserts each pinned value against Jackson 3's changed default, verifies
that the standalone applicator sets every pin, and checks that the CDI customizer preserves all
seven Quarkus-managed values while still applying `ONE_BASED_MONTHS=false`.
