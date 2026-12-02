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

`fail-on-empty-beans` and `write-durations-as-timestamps` are also set as `quarkus.jackson.*` keys
in libs-runtime's `META-INF/microprofile-config.properties` (ordinal 100, so a service's own config
still overrides). That way the pin survives when the customizer is rewritten for the Jackson 3
builder API.

Changing any of these values is a versioned API decision. Do not let it arrive with a framework
upgrade.

`WireDefaultsJacksonTest` asserts each pinned value on a mapper the customizer has configured.
