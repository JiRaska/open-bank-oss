// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.shadow

import com.openbank.lending.application.port.out.CatalogRevisionIrPort
import com.openbank.lending.application.port.out.RepaymentShadowQueuePort
import com.openbank.lending.application.port.out.RevisionIrCopyPort
import com.openbank.lending.application.usecase.ProductShadowService
import com.openbank.lending.application.usecase.RepaymentShadowComparator
import com.openbank.lending.application.usecase.SHADOW_CONSUMER
import com.openbank.lending.application.usecase.VerifiedRevisionResolver
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.productrevision.ConsumerIrSignatureVerifier
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.IrSignatureVerifierPort
import com.openbank.libs.productrevision.OpenBaoTransitIrSigner
import com.openbank.libs.productrevision.shadow.ProductShadowRecorder
import com.openbank.libs.security.CachingOpenBaoTokenSource
import com.openbank.libs.security.OpenBaoKubernetesLogin
import com.openbank.libs.security.OpenBaoTransport
import io.micrometer.core.instrument.MeterRegistry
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
 * How lending verifies a revision's publish-path signature before its IR may be compared (ADR-0352 §4), the
 * same three modes billing and interest use:
 *
 * - [DISABLED] (default): nothing is verified and nothing is compared.
 * - [OPENBAO]: OpenBao Transit `verify`; lending's role holds `verify` only.
 * - [HMAC]: the dev/test secret product-catalog signs with there; refused at boot in a production launch.
 */
object IrVerificationMode {
    const val DISABLED = "disabled"
    const val OPENBAO = "openbao"
    const val HMAC = "hmac"
    const val PROPERTY = "openbank.lending.product-shadow.verification.mode"
    private val ALL = listOf(DISABLED, OPENBAO, HMAC)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")

    fun permitted(mode: String, launchMode: LaunchMode): Boolean =
        mode != HMAC || launchMode == LaunchMode.DEVELOPMENT || launchMode == LaunchMode.TEST
}

/**
 * Which keys a product-IR signature may be verified under (ADR-0403 D5). Key ids and PUBLIC keys only.
 *
 * `@Startup`, so the set is validated at boot in every mode: an accepted key that is neither dual-required nor
 * declared legacy would let a revision stripped of its ML-DSA half verify, and nothing later would report it.
 */
@Startup
@Singleton
class IrVerificationKeys(
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    /** Every classical key id a revision may be signed under (comma list); absent = [keyId] only. */
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.accepted-key-ids")
    private val acceptedKeyIds: Optional<String>,
    /** Accepted key ids whose revisions MUST carry a valid ML-DSA-87 half. */
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.dual-required-key-ids")
    private val dualRequiredKeyIds: Optional<String>,
    /** Trusted ML-DSA-87 public keys, `keyId:base64,...` (raw FIPS 204 or SPKI). */
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.ml-dsa-trusted-keys")
    private val mlDsaTrustedKeys: Optional<String>,
    /** The classical-only keys. Never list the dual format's key. */
    @ConfigProperty(
        name = "openbank.lending.product-shadow.verification.legacy-key-ids",
        defaultValue = "product-ir-publish",
    )
    private val legacyKeyIds: Optional<String>,
) {
    init {
        consumerVerifier { IrSignatureVerifierPort { _, _ -> false } }
    }

    private fun accepted(): Set<String> = ConsumerIrSignatureVerifier.parseKeyIds(acceptedKeyIds.orElse(keyId))

    /** Routes each accepted key id to [perKey] and enforces the ML-DSA-87 half per configuration. */
    fun consumerVerifier(perKey: (String) -> IrSignatureVerifierPort) = ConsumerIrSignatureVerifier(
        classicalByKeyId = accepted().associateWith(perKey),
        trustedMlDsaKeys = ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys(mlDsaTrustedKeys.orElse(null)),
        dualRequiredKeyIds = ConsumerIrSignatureVerifier.parseKeyIds(dualRequiredKeyIds.orElse(null)),
        classicalOnlyKeyIds = ConsumerIrSignatureVerifier.parseKeyIds(legacyKeyIds.orElse(null)),
    )
}

/** Wires the comparator. libs-runtime registers no beans (ADR-0320 rule 1), so the producer lives here. */
@ApplicationScoped
class ProductShadowWiring(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    private val mode: String,
    private val keys: IrVerificationKeys,
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.hmac-secret")
    private val hmacSecret: Optional<String>,
    @ConfigProperty(
        name = "openbank.lending.product-shadow.verification.openbao.address",
        defaultValue = "https://openbao.vault.svc:8203",
    )
    private val baoAddress: String,
    @ConfigProperty(
        name = "openbank.lending.product-shadow.verification.openbao.role",
        defaultValue = "lending-ir-verify",
    )
    private val role: String,
    @ConfigProperty(
        name = "openbank.lending.product-shadow.verification.openbao.sa-token-path",
        defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token",
    )
    private val saTokenPath: String,
    /** PEM of the private CA behind OpenBao's TLS listener; absent = the JVM default trust store. */
    @ConfigProperty(name = "openbank.lending.product-shadow.verification.openbao.ca-file")
    private val caFile: Optional<String>,
) {
    /** Null when verification is disabled: the service then compares nothing and says so. */
    fun verifier(): IrSignatureVerifierPort? = when (IrVerificationMode.parse(mode)) {
        IrVerificationMode.DISABLED -> null
        IrVerificationMode.OPENBAO -> {
            val transport = OpenBaoTransport(
                URI.create(baoAddress),
                caFile.map { OpenBaoTransport.pemTrustSslContext(Path.of(it)) }.orElse(null),
            )
            // One login and token for every accepted key: the role holds verify on each of them.
            val login = OpenBaoKubernetesLogin(transport, role, Path.of(saTokenPath))
            val tokens = CachingOpenBaoTokenSource(login::login)
            keys.consumerVerifier { id -> OpenBaoTransitIrSigner(transport, id, tokens) }
        }
        else -> {
            val secret = hmacSecret.orElseThrow {
                IllegalStateException("${IrVerificationMode.PROPERTY}=hmac needs a verification.hmac-secret")
            }.toByteArray(Charsets.UTF_8)
            keys.consumerVerifier { id -> HmacIrSigner(secret, id) }
        }
    }

    @Produces
    @Singleton
    fun productShadowService(
        queue: RepaymentShadowQueuePort,
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductShadowService = ProductShadowService(
        queue = queue,
        resolver = VerifiedRevisionResolver(copies, catalog, verifier(), meters),
        comparator = RepaymentShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        recorder = ProductShadowRecorder(meters, SHADOW_CONSUMER),
        meters = meters,
    )
}

/** Fails the boot (`@Startup`) on an unknown verification mode, or on `hmac` in a production launch. */
@Startup
@ApplicationScoped
class IrVerificationModeGuard(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    verification: String,
) {
    init {
        check(IrVerificationMode.permitted(IrVerificationMode.parse(verification), LaunchMode.current())) {
            "${IrVerificationMode.PROPERTY}=hmac is refused in launch mode ${LaunchMode.current()} (ADR-0352 §4)"
        }
    }
}
