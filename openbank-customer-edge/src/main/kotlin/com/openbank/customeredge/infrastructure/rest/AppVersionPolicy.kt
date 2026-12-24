// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.net.URI
import java.util.Optional

/** The app's marketing version `x.y.z`. Compared part by part as numbers, so 1.10.0 is newer than 1.9.0. */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        // At most nine digits a part, so every accepted part fits an Int here and in the app.
        private const val PART = "(0|[1-9][0-9]{0,8})"
        private val FORMAT = Regex("$PART\\.$PART\\.$PART")

        fun parse(text: String): AppVersion? = FORMAT.matchEntire(text)?.destructured?.let { (major, minor, patch) ->
            AppVersion(major.toInt(), minor.toInt(), patch.toInt())
        }
    }
}

/** What the edge publishes for one platform. An absent value means that nothing is required or known. */
data class PlatformVersionPolicy(val minimum: AppVersion?, val latest: AppVersion?, val storeUrl: String?) {

    fun toWire(): Map<String, String> = buildMap {
        minimum?.let { put("minimumVersion", it.toString()) }
        latest?.let { put("latestVersion", it.toString()) }
        storeUrl?.let { put("storeUrl", it) }
    }

    companion object {
        fun of(
            platform: String,
            minimum: Optional<String>,
            latest: Optional<String>,
            storeUrl: Optional<String>,
        ): PlatformVersionPolicy {
            val minimumVersion = version("$platform.minimum-version", minimum)
            val latestVersion = version("$platform.latest-version", latest)
            // A minimum that no published version meets would lock out every customer, updated ones included.
            // Without the latest version that mistake could not be seen, so the two are set together.
            require(minimumVersion == null || (latestVersion != null && minimumVersion <= latestVersion)) {
                "${AppVersionPolicy.PREFIX}.$platform: minimum-version $minimumVersion needs a latest-version " +
                    "that is not below it, got $latestVersion"
            }
            return PlatformVersionPolicy(minimumVersion, latestVersion, httpsUrl("$platform.store-url", storeUrl))
        }

        private fun version(key: String, value: Optional<String>): AppVersion? = value.orElse(null)?.let {
            requireNotNull(AppVersion.parse(it)) {
                "${AppVersionPolicy.PREFIX}.$key must be x.y.z in plain numbers, got '$it'"
            }
        }

        private fun httpsUrl(key: String, value: Optional<String>): String? = value.orElse(null)?.also {
            val url = runCatching { URI(it) }.getOrNull()
            require(url?.scheme == "https" && !url.host.isNullOrBlank() && url.rawUserInfo == null) {
                "${AppVersionPolicy.PREFIX}.$key must be an https address, got '$it'"
            }
        }
    }
}

/**
 * The supported app versions, from configuration only. With nothing configured there is no minimum.
 *
 * `@Startup`: a value that cannot be honoured has to stop the rollout. A lazy bean would let the pod
 * become ready and fail on the first request instead.
 *
 * The keys are deliberately not declared in `application.yaml`: an empty `${X:}` expansion fails boot
 * even for an Optional injection. They come from the environment, see `docs/05-operations.en.md`.
 */
@Startup
@ApplicationScoped
class AppVersionPolicy(
    @ConfigProperty(name = "openbank.edge.app-version-policy.ios.minimum-version") iosMinimum: Optional<String>,
    @ConfigProperty(name = "openbank.edge.app-version-policy.ios.latest-version") iosLatest: Optional<String>,
    @ConfigProperty(name = "openbank.edge.app-version-policy.ios.store-url") iosStoreUrl: Optional<String>,
    @ConfigProperty(name = "openbank.edge.app-version-policy.android.minimum-version") androidMinimum: Optional<String>,
    @ConfigProperty(name = "openbank.edge.app-version-policy.android.latest-version") androidLatest: Optional<String>,
    @ConfigProperty(name = "openbank.edge.app-version-policy.android.store-url") androidStoreUrl: Optional<String>,
) {
    private val ios = PlatformVersionPolicy.of("ios", iosMinimum, iosLatest, iosStoreUrl)
    private val android = PlatformVersionPolicy.of("android", androidMinimum, androidLatest, androidStoreUrl)

    /** Both platforms are always present, so an empty object reads as "no requirement". */
    fun toWire(): Map<String, Map<String, String>> = mapOf("ios" to ios.toWire(), "android" to android.toWire())

    companion object {
        const val PREFIX = "openbank.edge.app-version-policy"
    }
}
