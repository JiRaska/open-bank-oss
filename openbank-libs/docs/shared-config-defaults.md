# Where shared configuration defaults come from

Two library jars ship defaults that services inherit. From strongest to weakest:

| Source | Ordinal | Who loads it |
|---|---|---|
| Environment variables and system properties | 300 and 400 | the deployment |
| `application.yaml` of the service, and of `openbank-libs-runtime` | 255 | every consumer of `openbank-libs-runtime` |
| `META-INF/microprofile-config.properties` of `openbank-libs-runtime` | 100 | every consumer of `openbank-libs-runtime` |
| `META-INF/microprofile-config.properties` of `openbank-libs` | 100 | only modules that depend on the `openbank-libs` umbrella |

`openbank-libs` re-exports `openbank-libs-runtime`, so an umbrella consumer loads both sets.

- The HTTP security headers and the management interface (enabled, port, host, root path) come
  from the runtime `application.yaml`. Setting them in either properties file has no effect.
- The structured log encoder settings and Jackson wire defaults come from the runtime properties
  file. The umbrella file adds the service name and version fields to each log line.
- Defaults that only the umbrella properties file carries, such as trace sampling, OIDC, Flyway
  retry and reactive pool eviction, do **not** reach a service that depends on
  `openbank-libs-runtime` directly. Such a service has to set them itself, and not every service
  does.
- Avoid defining a key in both properties files: they share an ordinal. One is still in both,
  `quarkus.log.console.json`, and for umbrella consumers its unprofiled value can override the
  runtime file's `%dev` setting.
- The two `application.yaml` files also share an ordinal. Do not put a value in the library's file
  that services are expected to override.

`openbank-libs-testing` adds test-only defaults at ordinal 260; it is never on a runtime classpath.
