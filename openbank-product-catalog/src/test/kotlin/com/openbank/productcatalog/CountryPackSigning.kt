// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog

import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.market.CountryPackManifest
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

object CountryPackTestSigning {
    const val KEY_ID = "product-ir-publish"
    val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    fun sign(manifest: CountryPackManifest): CountryPackManifest = manifest.copy(
        signature = ArtifactSignature(
            keyId = KEY_ID,
            algorithm = "Ed25519",
            value = Signature.getInstance("Ed25519").run {
                initSign(keys.private)
                update(manifest.signingHash().toByteArray(Charsets.UTF_8))
                Base64.getEncoder().encodeToString(sign())
            },
        ),
    )

    val publicKey: String = Base64.getEncoder().encodeToString(keys.public.encoded)
}

class CountryPackSigningTestResource : QuarkusTestResourceLifecycleManager {
    override fun start(): Map<String, String> = mapOf(
        "openbank.catalog.country-pack-signing.public-key" to CountryPackTestSigning.publicKey,
        "openbank.catalog.country-pack-registry" to
            """[{"packId":"core","version":"1.0.0","envelopeHash":"${"a".repeat(64)}","owner":"platform"}]""",
    )

    override fun stop() = Unit
}
