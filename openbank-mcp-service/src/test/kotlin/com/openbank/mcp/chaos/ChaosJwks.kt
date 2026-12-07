// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.chaos

import com.openbank.mcp.OidcItKeys
import org.jose4j.jwk.JsonWebKey
import org.jose4j.jwk.JsonWebKeySet
import org.jose4j.jwk.RsaJsonWebKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.interfaces.RSAPublicKey

/**
 * The key set the chaos "Keycloak" publishes, kept in a FILE under `build/` so the test resource's
 * stub server and the test class agree across classloaders. [CURRENT] is published at boot;
 * [ROTATED] stands for a key Keycloak rotated in while it was unreachable.
 */
class ChaosJwks(val file: Path) {
    companion object {
        const val CURRENT = "chaos-current"
        const val ROTATED = "chaos-rotated"
    }

    private val requestLog: Path = file.resolveSibling("jwks-requests")

    fun cleanUp() {
        Files.deleteIfExists(requestLog)
        Files.deleteIfExists(file)
        Files.deleteIfExists(file.parent)
    }

    fun recordRequest() {
        Files.writeString(requestLog, "x", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    fun requestCount(): Long = if (Files.exists(requestLog)) Files.size(requestLog) else 0L

    @Synchronized
    fun publish(vararg kids: String) {
        val keys = kids.map { kid ->
            RsaJsonWebKey(OidcItKeys.pair(kid).public as RSAPublicKey).apply {
                keyId = kid
                algorithm = "RS256"
                use = "sig"
            }
        }
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "jwks", ".json")
        Files.writeString(tmp, JsonWebKeySet(keys).toJson(JsonWebKey.OutputControlLevel.PUBLIC_ONLY))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
