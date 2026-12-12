// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import org.gradle.caching.http.HttpBuildCache

pluginManagement {
    repositories {
        // In-cluster Reposilite mirror (issue #849): ARC runners probe the ClusterIP
        // at build start and export REPOSILITE_MIRROR_URL when reachable. Resolves
        // plugin deps from inside the cluster — zero NAT for ARC runners. Hetzner/Mac
        // runners leave the var unset and fall through to the GCS mirror below.
        val reposiliteUrl = System.getenv("REPOSILITE_MIRROR_URL")?.takeIf { it.isNotBlank() }
        if (reposiliteUrl != null) {
            maven("$reposiliteUrl/maven-central/")
            maven("$reposiliteUrl/gradle-plugins/")
        }
        // GCS mirror as second-level fallback (original #849 fix).
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        mavenCentral()
    }
}

// Convention plugins for every openbank-*-service (ADR-0029 D1).
// Must appear before `plugins {}` so Gradle registers the composite build
// before it tries to resolve the `id("openbank.quarkus-service")` plugin id.
includeBuild("build-logic")

rootProject.name = "openbank"

plugins {
    // Auto-downloads a matching JDK when none of the locally installed ones satisfies
    // `kotlin { jvmToolchain(N) }`. Required because Kotlin 2.0.21 does not support
    // Java 24+ and many dev workstations now default to JDK 24/25/26.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Shared remote build cache (ADR-0043). Opt-in via env so local dev and any
// un-provisioned runner fall back to the local cache with zero config. CI runners
// set GRADLE_REMOTE_CACHE_URL to a self-hosted `gradle/build-cache-node` and
// GRADLE_REMOTE_CACHE_PUSH=true, so every job across the whole pool reads+writes one
// cache — a fleet-wide fan-out then resolves unchanged modules from cache instead of
// recompiling them on each of the two Mac hosts independently.
val remoteCacheUrl: String? = System.getenv("GRADLE_REMOTE_CACHE_URL")
if (!remoteCacheUrl.isNullOrBlank()) {
    buildCache {
        local { isEnabled = true }
        remote(HttpBuildCache::class) {
            url = uri(remoteCacheUrl)
            isPush = System.getenv("GRADLE_REMOTE_CACHE_PUSH")?.toBoolean() ?: false
            // node may run plain HTTP inside the isolated runner network
            isAllowInsecureProtocol = System.getenv("GRADLE_REMOTE_CACHE_INSECURE")?.toBoolean() ?: false
            val user = System.getenv("GRADLE_REMOTE_CACHE_USER")
            val pass = System.getenv("GRADLE_REMOTE_CACHE_PASSWORD")
            if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                credentials {
                    username = user
                    password = pass
                }
            }
        }
    }
}

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("openbank-libs/gradle/libs.versions.toml"))
        }
    }
}

// Include every Gradle module physically present in this checkout: `openbank-libs`
// plus each `openbank-<service>` directory that has a `build.gradle.kts`. In CI / a
// full clone that is the whole fleet; in a per-service container build — whose
// Dockerfile copies only `openbank-libs` and the one service — it is exactly that
// subset. A previous static `include(...)` list asked Gradle to configure projects
// whose directories were not copied, which failed every per-service image build with
// "Configuring project ':openbank-<x>' without an existing directory is not allowed".
// (`openbank-admin-ui` is Next.js and `openbank-infra` is OpenTofu — no build.gradle.kts,
// so neither is picked up.) Each module's projectDir defaults to its directory name,
// so no explicit `projectDir` wiring is needed.
rootDir.listFiles { f ->
    f.isDirectory && f.name.startsWith("openbank-") && f.resolve("build.gradle.kts").isFile
}.orEmpty()
    .map { it.name }
    .sorted()
    .forEach { include(":$it") }

// FreeMarker floor on every project's BUILDSCRIPT classpath (GHSA-27j2-h3m2-8237, CVE-2026-84939:
// template-loading path traversal, fixed in 2.3.35). The Kover Gradle plugin, applied through
// build-logic's convention plugin, drags FreeMarker 2.3.32 onto each service's `classpath`
// configuration. The force() in build-logic/build.gradle.kts only covers build-logic's own
// compile classpath; it does not reach the classpath a service's buildscript resolves, so the
// floor has to be applied here as well. Build-time only: no service ships FreeMarker.
gradle.beforeProject {
    buildscript.configurations.configureEach {
        resolutionStrategy.force("org.freemarker:freemarker:2.3.35")
        // GHSA-xxph-c9ww-hj94: project/plugin forces do not reach this independent classpath.
        resolutionStrategy.force("com.google.guava:guava:33.8.0-jre")
        // CycloneDX 3.6.1 requires both Keyword and the Jackson 2 jsonMapper API.
        // Version 2.0.1 provides both; newer 2.x releases switch jsonMapper to Jackson 3.
        resolutionStrategy.force("com.networknt:json-schema-validator:2.0.1")
    }
}
