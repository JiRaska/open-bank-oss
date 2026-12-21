FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
ARG SERVICE_DIR

WORKDIR /workspace
COPY . /workspace

# Build from the root project (composite settings.gradle.kts) — NOT from the per-service
# directory. Per-service settings.gradle.kts uses includeBuild("../openbank-libs") which,
# combined with Gradle 9.5 + Quarkus 3.33's quarkusGenerateCode → jar wiring, deadlocks into
# a circular task dependency (:classes → :compileJava → :compileKotlin → :quarkusGenerateCode
# → :jar → :classes). Root-level build resolves :openbank-libs as a sibling project, no
# composite cycle.
#
# Bigger heap: Kotlin 2.3 + Quarkus 3.33 compile is heavier than the 2.0 / 3.13 combo this
# template was originally sized for.
ENV GRADLE_OPTS="-Xmx2g -Xms256m -XX:MaxMetaspaceSize=512m"
# Surface failures from the inner gradlew command (the original `for attempt ... exit 0` loop
# swallowed the exit code so docker compose reported success on a failed build — that bit us
# during the SBOM-2 rollout). Stop on first failure, no retries.
# The build context has no .git (.dockerignore), so the commit recorded in the service's
# build facts must arrive as an explicit input: --build-arg SOURCE_COMMIT=<40-hex sha>.
ARG SOURCE_COMMIT
ENV SOURCE_COMMIT=${SOURCE_COMMIT}
RUN chmod +x gradlew && \
    ./gradlew :${SERVICE_DIR}:quarkusBuild \
      -Dquarkus.package.jar.type=fast-jar \
      --no-daemon \
      --console=plain && \
    cp -r /workspace/${SERVICE_DIR}/build/quarkus-app /workspace/quarkus-app

# RUNTIME BASE — keep this FROM byte-identical to the FROM in
# .github/workflows/Dockerfile.deploy, which is the ONE runtime recipe the deploy path uses.
# The tag is the owned golden runtime (ADR-0410). Build it first:
#   bash .github/scripts/build-golden-runtime.sh
# Compose then uses the daemon-local image. Read the reasoning in
# .github/workflows/Dockerfile.deploy — do not keep a second copy of it here.
FROM openbank-golden-runtime:local
WORKDIR /app
USER 100:101

# fast-jar layout, same COPY order as .github/workflows/Dockerfile.deploy (libs first, so the
# dependency layer caches across app-only changes). An uber-jar leaves quarkus-app/ empty.
COPY --from=build /workspace/quarkus-app/lib/ /app/lib/
COPY --from=build /workspace/quarkus-app/*.jar /app/
COPY --from=build /workspace/quarkus-app/app/ /app/app/
COPY --from=build /workspace/quarkus-app/quarkus/ /app/quarkus/

# -XX:+UseZGC: generational ZGC is default in JDK 25 and gives sub-10ms GC pauses
# for the latency-sensitive payment / ledger services (see scénář B krok E).
ENTRYPOINT ["java", "-XX:+UseZGC", "-Djava.util.logging.manager=org.jboss.logmanager.LogManager", "-jar", "/app/quarkus-run.jar"]
