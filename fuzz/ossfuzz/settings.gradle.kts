// Standalone build on purpose — see build.gradle.kts header.
//
// Repository order mirrors the root settings.gradle.kts (issue #849): the in-cluster mirror when
// the runner exports one, then the GCS Maven Central mirror, and only then the public portal and
// Maven Central. Without this block the plugin resolution goes straight to plugins.gradle.org,
// which redirects every Kotlin artifact to Maven Central — the one endpoint that answers
// 429 Too Many Requests to shared CI egress, killing the job on resolution rather than on code.
pluginManagement {
    repositories {
        System.getenv("REPOSILITE_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { mirror ->
            maven("$mirror/maven-central/")
            maven("$mirror/gradle-plugins/")
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    // The parent build supplies the Kotlin class files that this harness consumes.
    versionCatalogs {
        create("libs") {
            from(files("../../openbank-libs/gradle/libs.versions.toml"))
        }
    }

    repositories {
        System.getenv("REPOSILITE_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { mirror ->
            maven("$mirror/maven-central/")
        }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "openbank-ossfuzz"
