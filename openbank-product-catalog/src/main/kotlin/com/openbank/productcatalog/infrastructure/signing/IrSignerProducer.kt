// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.signing

import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrMlDsa87
import com.openbank.libs.productrevision.IrSignerPort
import com.openbank.libs.productrevision.IrSigningException
import com.openbank.libs.productrevision.LocalMlDsaIrSigner
import com.openbank.libs.productrevision.OpenBaoTransitIrSigner
import com.openbank.libs.productrevision.OpenBaoTransitMlDsaIrSigner
import com.openbank.libs.security.CachingOpenBaoTokenSource
import com.openbank.libs.security.OpenBaoKubernetesLogin
import com.openbank.libs.security.OpenBaoTransport
import com.openbank.productcatalog.application.IrMlDsaSigning
import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.net.URI
import java.nio.file.Path
import java.util.Optional

/**
 * The publish path's signing mode (ADR-0352 §4), from `openbank.catalog.ir-signing.mode`.
 *
 * - [DISABLED] (the default): nothing is signed and `publish-ir` answers 409. A deployment that has
 *   not provisioned its Transit key is in this state, never in [HMAC].
 * - [OPENBAO]: Transit `sign` on a dedicated key; the only mode a deployment may run.
 * - [HMAC]: a shared secret, which proves nothing about WHO signed. Dev and test launch modes only;
 *   [IrSigningModeGuard] refuses to boot a production launch with it.
 */
object IrSigningMode {
    const val DISABLED = "disabled"
    const val OPENBAO = "openbao"
    const val HMAC = "hmac"
    const val PROPERTY = "openbank.catalog.ir-signing.mode"
    const val DEFAULT = DISABLED

    /**
     * A configuration switch, deliberately not an enum: the catalog kernel admits only structural
     * enums (rules.yaml catalog_kernel_neutrality), and this is neither business nor structure.
     */
    private val ALL = listOf(DISABLED, OPENBAO, HMAC)

    fun parse(value: String): String = value.takeIf { it in ALL }
        ?: error("$PROPERTY must be one of $ALL, was '$value'")

    /**
     * Whether [mode] may run under [launchMode]. HMAC outside dev/test would publish signatures
     * anyone holding the config could forge, so it is refused rather than warned about.
     */
    fun permitted(mode: String, launchMode: LaunchMode): Boolean =
        mode != HMAC || launchMode == LaunchMode.DEVELOPMENT || launchMode == LaunchMode.TEST
}

/**
 * The publish path's signature FORMAT (ADR-0403 D5), from `openbank.catalog.ir-signing.format`.
 *
 * - [CLASSICAL] (the default): the classical half only, exactly as before ADR-0403.
 * - [DUAL]: the classical half plus an ML-DSA-87 half over the same envelope. Requires, at boot:
 *   a signing mode other than `disabled`; a FRESH classical key (`key-id` listed in
 *   `dual-required-key-ids`, the key marker a verifier uses, and NOT one of `legacy-key-ids`, whose
 *   older classical-only revisions must stay valid); and under `openbao` the ML-DSA-87 public key in
 *   `ml-dsa.public-key`, which a boot probe proves matches the Transit key.
 *
 * A configuration switch, deliberately not an enum (rules.yaml catalog_kernel_neutrality).
 */
object IrSigningFormat {
    const val CLASSICAL = "classical"
    const val DUAL = "dual"
    const val PROPERTY = "openbank.catalog.ir-signing.format"
    const val DEFAULT = CLASSICAL
    private val ALL = listOf(CLASSICAL, DUAL)

    fun parse(value: String): String = value.takeIf { it in ALL }
        ?: error("$PROPERTY must be one of $ALL, was '$value'")

    /** Throws [IllegalStateException] with the reason when [format] cannot run with this configuration. */
    @Suppress("LongParameterList")
    fun validate(
        format: String,
        mode: String,
        keyId: String,
        dualRequiredKeyIds: Set<String>,
        legacyKeyIds: Set<String>,
        mlDsaPublicKey: String?,
    ) {
        if (parse(format) == CLASSICAL) return
        check(IrSigningMode.parse(mode) != IrSigningMode.DISABLED) {
            "$PROPERTY=dual needs a signing mode; ${IrSigningMode.PROPERTY} is disabled"
        }
        check(keyId in dualRequiredKeyIds) {
            "$PROPERTY=dual needs key-id '$keyId' listed in dual-required-key-ids (the key marker)"
        }
        check(keyId !in legacyKeyIds) {
            "$PROPERTY=dual needs a FRESH classical key; '$keyId' is a legacy key with classical-only revisions"
        }
        if (mode == IrSigningMode.OPENBAO) {
            val pem = checkNotNull(mlDsaPublicKey?.takeIf { it.isNotBlank() }) {
                "$PROPERTY=dual with openbao needs openbank.catalog.ir-signing.ml-dsa.public-key"
            }
            try {
                IrMlDsa87.publicKey(pem)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("openbank.catalog.ir-signing.ml-dsa.public-key: ${e.message}", e)
            }
        }
    }
}

/** Splits a comma-separated config list, dropping blanks. */
internal fun csv(value: Optional<String>): Set<String> =
    value.map { v -> v.split(',').map(String::trim).filter(String::isNotEmpty).toSet() }.orElse(emptySet())

/**
 * Wires the publish path's [IrSignerPort]. libs-runtime registers no bean for this (ADR-0320
 * classpath-guard rule 1); the producer lives here. Mode validation happens at boot in
 * [IrSigningModeGuard]; this producer only builds what the validated mode names.
 */
// Every parameter is one config property; grouping them would hide which setting a deployment lacks.
@Suppress("LongParameterList")
@ApplicationScoped
class IrSignerProducer(
    @ConfigProperty(name = IrSigningMode.PROPERTY, defaultValue = IrSigningMode.DEFAULT)
    private val mode: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.hmac-secret")
    private val hmacSecret: Optional<String>,
    @ConfigProperty(
        name = "openbank.catalog.ir-signing.openbao.address",
        defaultValue = "https://openbao.vault.svc:8203",
    )
    private val baoAddress: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.openbao.transit-mount", defaultValue = "transit")
    private val transitMount: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.openbao.role", defaultValue = "product-catalog-ir-signing")
    private val role: String,
    @ConfigProperty(
        name = "openbank.catalog.ir-signing.openbao.sa-token-path",
        defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token",
    )
    private val saTokenPath: String,
    /** PEM of the private CA behind OpenBao's TLS listener; absent = the JVM default trust store. */
    @ConfigProperty(name = "openbank.catalog.ir-signing.openbao.ca-file")
    private val caFile: Optional<String>,
    @ConfigProperty(name = IrSigningFormat.PROPERTY, defaultValue = IrSigningFormat.DEFAULT)
    private val format: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.ml-dsa.key-id", defaultValue = "product-ir-publish-ml-dsa")
    private val mlDsaKeyId: String,
    /** Base64 public key of the Transit `mldsa-87` key (raw as Transit reports it, or SPKI): trusted from config only. */
    @ConfigProperty(name = "openbank.catalog.ir-signing.ml-dsa.public-key")
    private val mlDsaPublicKey: Optional<String>,
) {
    private fun transport() = OpenBaoTransport(
        URI.create(baoAddress),
        caFile.map { OpenBaoTransport.pemTrustSslContext(Path.of(it)) }.orElse(null),
    )

    private fun tokens(transport: OpenBaoTransport) =
        CachingOpenBaoTokenSource(OpenBaoKubernetesLogin(transport, role, Path.of(saTokenPath))::login)

    /**
     * ADR-0403 D5: the ML-DSA-87 half, or none under format=classical. [IrSigningModeGuard] has
     * already validated the format at boot; this only builds what it names.
     */
    @Produces
    @Singleton
    fun irMlDsaSigning(): IrMlDsaSigning = when {
        IrSigningFormat.parse(format) == IrSigningFormat.CLASSICAL -> IrMlDsaSigning.CLASSICAL
        IrSigningMode.parse(mode) == IrSigningMode.OPENBAO -> {
            val transport = transport()
            IrMlDsaSigning(
                OpenBaoTransitMlDsaIrSigner(
                    transport,
                    mlDsaKeyId,
                    tokens(transport),
                    IrMlDsa87.publicKey(
                        mlDsaPublicKey.orElseThrow {
                            IllegalStateException("${IrSigningFormat.PROPERTY}=dual needs ml-dsa.public-key")
                        },
                    ),
                    transitMount,
                ),
            )
        }
        // hmac (dev/test only, refused in production by IrSigningModeGuard): an in-memory key pair,
        // generated afresh on every boot. Halves signed before a restart do not verify under the new
        // key, so hmac+dual is never a durable signing setup.
        IrSigningMode.parse(mode) == IrSigningMode.HMAC -> IrMlDsaSigning(LocalMlDsaIrSigner(mlDsaKeyId))
        else -> IrMlDsaSigning.CLASSICAL
    }

    @Produces
    @Singleton
    fun irSigner(): IrSignerPort = when (IrSigningMode.parse(mode)) {
        IrSigningMode.DISABLED -> IrSignerPort {
            throw IrSigningException("IR signing is disabled (${IrSigningMode.PROPERTY}=disabled)")
        }
        IrSigningMode.OPENBAO -> {
            val transport = transport()
            OpenBaoTransitIrSigner(transport, keyId, tokens(transport), transitMount)
        }
        else -> HmacIrSigner(
            hmacSecret.orElseThrow {
                IllegalStateException("${IrSigningMode.PROPERTY}=hmac needs openbank.catalog.ir-signing.hmac-secret")
            }.toByteArray(Charsets.UTF_8),
            keyId,
        )
    }
}

/**
 * Boot-time (not first-use: an `@ApplicationScoped` bean's `init` runs on first use, which for
 * `publish-ir` may be never) validation of the signing mode. An unknown mode or HMAC under a
 * production launch fails the boot instead of reaching a request.
 */
@Startup
@ApplicationScoped
@Suppress("LongParameterList")
class IrSigningModeGuard(
    @ConfigProperty(name = IrSigningMode.PROPERTY, defaultValue = IrSigningMode.DEFAULT)
    mode: String,
    @ConfigProperty(name = IrSigningFormat.PROPERTY, defaultValue = IrSigningFormat.DEFAULT)
    format: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.key-id", defaultValue = "product-ir-publish")
    keyId: String,
    @ConfigProperty(name = "openbank.catalog.ir-signing.dual-required-key-ids")
    dualRequiredKeyIds: Optional<String>,
    @ConfigProperty(name = "openbank.catalog.ir-signing.legacy-key-ids")
    legacyKeyIds: Optional<String>,
    @ConfigProperty(name = "openbank.catalog.ir-signing.ml-dsa.public-key")
    mlDsaPublicKey: Optional<String>,
    mlDsa: IrMlDsaSigning,
) {
    init {
        val parsed = IrSigningMode.parse(mode)
        check(IrSigningMode.permitted(parsed, LaunchMode.current())) {
            "${IrSigningMode.PROPERTY}=hmac is refused in launch mode ${LaunchMode.current()}: a shared-secret " +
                "signature proves nothing about who signed (ADR-0352 §4). Use openbao, or disabled."
        }
        // ADR-0403 D5: the dual format is validated at BOOT, including a Transit probe that proves the
        // ML-DSA key is type mldsa-87 and matches the configured public key — never at first publish.
        IrSigningFormat.validate(
            format,
            parsed,
            keyId,
            csv(dualRequiredKeyIds),
            csv(legacyKeyIds),
            mlDsaPublicKey.orElse(null),
        )
        (mlDsa.signer as? OpenBaoTransitMlDsaIrSigner)?.bootProbe()
    }
}
