// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * RSA key pairs for [McpCustomerTenantResolutionIT], generated once per build directory and shared
 * through the FILESYSTEM. A `QuarkusTestProfile` runs in a different classloader from the test
 * class, so a key generated in memory would differ between the two (CLAUDE.md); a file does not.
 * Nothing is committed: the keys live under `build/` and are regenerated on a clean build.
 *
 * The directory is PER GRADLE TEST WORKER (`org.gradle.test.worker`). `@Synchronized` serialises
 * only one JVM; with `maxParallelForks > 1` two forks raced on one shared directory, one overwrote
 * the other's pair, and a fork then signed with a private key its own Quarkus config did not trust
 * (`Invalid JWS Signature`, a 401 where the control expected 200).
 */
object OidcItKeys {
    private val dir: Path = Path.of(
        System.getProperty("user.dir"),
        "build",
        "customer-tenant-it-keys",
        "worker-" + System.getProperty("org.gradle.test.worker", "local"),
    )

    @Synchronized
    fun pair(name: String): KeyPair {
        Files.createDirectories(dir)
        val pub = dir.resolve("$name.pub")
        val priv = dir.resolve("$name.key")
        if (!Files.exists(pub) || !Files.exists(priv)) {
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_BITS) }.generateKeyPair()
            Files.write(priv, kp.private.encoded)
            Files.write(pub, kp.public.encoded)
        }
        val kf = KeyFactory.getInstance("RSA")
        return KeyPair(
            kf.generatePublic(X509EncodedKeySpec(Files.readAllBytes(pub))),
            kf.generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(priv))),
        )
    }

    /** The form `quarkus.oidc.public-key` takes: base64 of the X.509 SubjectPublicKeyInfo. */
    fun publicKeyConfig(name: String): String = Base64.getEncoder().encodeToString(pair(name).public.encoded)

    private const val KEY_BITS = 2048
}
