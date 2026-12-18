// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.shadow

import com.openbank.billing.application.port.out.CatalogRevisionIrPort
import com.openbank.billing.application.port.out.ProductShadowQueuePort
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.usecase.FeeShadowComparator
import com.openbank.billing.application.usecase.IrFeeDecider
import com.openbank.billing.application.usecase.ProductIrFeeDecision
import com.openbank.billing.application.usecase.ProductShadowService
import com.openbank.billing.application.usecase.VerifiedRevisionResolver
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
 * How billing verifies a product revision's publish-path signature before its IR may be compared
 * (ADR-0352 §4). A configuration switch, not an enum, matching product-catalog's signing modes:
 *
 * - [DISABLED] (default): nothing is verified and nothing is compared; every IR-bearing input is
 *   counted `not_comparable{reason="verification_disabled"}`.
 * - [OPENBAO]: OpenBao Transit `verify` on the publish key; billing's role holds `verify` only.
 * - [HMAC]: the shared dev/test secret product-catalog signs with in those profiles. Refused at boot
 *   in a production launch, like the catalog's signer.
 */
object IrVerificationMode {
    const val DISABLED = "disabled"
    const val OPENBAO = "openbao"
    const val HMAC = "hmac"
    const val PROPERTY = "openbank.billing.product-shadow.verification.mode"
    private val ALL = listOf(DISABLED, OPENBAO, HMAC)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")

    fun permitted(mode: String, launchMode: LaunchMode): Boolean =
        mode != HMAC || launchMode == LaunchMode.DEVELOPMENT || launchMode == LaunchMode.TEST
}

/**
 * Which keys a product-IR revision signature may be verified under (ADR-0403 D5, #18533). Grouped so the
 * wiring stays one verifier; nothing here is a secret (key ids and PUBLIC keys).
 */
@Singleton
class IrVerificationKeys(
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    /**
     * ADR-0403 D5: every classical key id a revision may be signed under (comma list); absent = [keyId] only.
     * A signature under any other key id is invalid.
     */
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.accepted-key-ids")
    private val acceptedKeyIds: Optional<String>,
    /** ADR-0403 D5 key marker: accepted key ids whose revisions MUST carry a valid ML-DSA-87 half. */
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.dual-required-key-ids")
    private val dualRequiredKeyIds: Optional<String>,
    /** ADR-0403 D5: trusted ML-DSA-87 public keys, `keyId:base64,...` (raw FIPS 204 or SPKI). */
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.ml-dsa-trusted-keys")
    private val mlDsaTrustedKeys: Optional<String>,
) {
    /** Absent list = the single [keyId], i.e. exactly the pre-D5 behaviour. */
    fun accepted(): Set<String> = ConsumerIrSignatureVerifier.parseKeyIds(acceptedKeyIds.orElse(keyId))

    /** Routes each accepted key id to [perKey] and enforces the ML-DSA-87 half per configuration. */
    fun consumerVerifier(perKey: (String) -> IrSignatureVerifierPort) = ConsumerIrSignatureVerifier(
        classicalByKeyId = accepted().associateWith(perKey),
        trustedMlDsaKeys = ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys(mlDsaTrustedKeys.orElse(null)),
        dualRequiredKeyIds = ConsumerIrSignatureVerifier.parseKeyIds(dualRequiredKeyIds.orElse(null)),
    )
}

/** Wires the shadow comparator. libs-runtime registers no beans (ADR-0320 rule 1); the producers live here. */
@ApplicationScoped
class ProductShadowWiring(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    private val mode: String,
    private val keys: IrVerificationKeys,
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.hmac-secret")
    private val hmacSecret: Optional<String>,
    @ConfigProperty(
        name = "openbank.billing.product-shadow.verification.openbao.address",
        defaultValue = "https://openbao.vault.svc:8203",
    )
    private val baoAddress: String,
    @ConfigProperty(
        name = "openbank.billing.product-shadow.verification.openbao.role",
        defaultValue = "billing-ir-verify",
    )
    private val role: String,
    @ConfigProperty(
        name = "openbank.billing.product-shadow.verification.openbao.sa-token-path",
        defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token",
    )
    private val saTokenPath: String,
    /** PEM of the private CA behind OpenBao's TLS listener; absent = the JVM default trust store. */
    @ConfigProperty(name = "openbank.billing.product-shadow.verification.openbao.ca-file")
    private val caFile: Optional<String>,
    @ConfigProperty(name = ProductIrDecisionMode.PROPERTY, defaultValue = ProductIrDecisionMode.SHADOW)
    private val decisionMode: String,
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
        queue: ProductShadowQueuePort,
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductShadowService = ProductShadowService(
        queue = queue,
        resolver = VerifiedRevisionResolver(copies, catalog, verifier(), meters),
        comparator = FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        recorder = ProductShadowRecorder(meters, CONSUMER),
        meters = meters,
    )

    /**
     * Which path decides a fee (ADR-0352 §9). `shadow`: the legacy waiver engine. `ir`: the verified
     * product IR is the only decision path, refusing (never falling back) where it cannot decide.
     */
    @Produces
    @Singleton
    fun productIrFeeDecision(
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductIrFeeDecision = when (ProductIrDecisionMode.parse(decisionMode)) {
        ProductIrDecisionMode.IR -> IrFeeDecider(
            VerifiedRevisionResolver(copies, catalog, verifier(), meters),
            FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        )
        else -> ProductIrFeeDecision.LegacyDecides
    }

    companion object {
        const val CONSUMER = "billing"
    }
}

/**
 * Which path DECIDES a fee (ADR-0352 §9: shadow, then switch). `shadow` (default): the legacy
 * FeeAssessmentService waiver engine decides and posts, the product IR is only compared. `ir`: the
 * signature-verified product IR is the only decision path ([com.openbank.billing.application.usecase.IrFeeDecider]).
 * ADR-0352 §9 permits setting `ir` in an environment only after divergence has been zero across a full
 * cadence of every fee rule there; the default never changes before that evidence exists.
 */
object ProductIrDecisionMode {
    const val PROPERTY = "openbank.billing.product-ir.decision-mode"
    const val SHADOW = "shadow"
    const val IR = "ir"
    private val ALL = listOf(SHADOW, IR)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")
}

/**
 * Boot-time validation (`@Startup`, because an `@ApplicationScoped` bean's `init` would otherwise run
 * on first use): an unknown verification mode, HMAC in a production launch, or any decision mode other
 * than `shadow`/`ir`, or `ir` without signature verification, fails the boot instead of reaching a request.
 */
@Startup
@ApplicationScoped
class ProductIrModeGuard(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    verification: String,
    @ConfigProperty(name = ProductIrDecisionMode.PROPERTY, defaultValue = ProductIrDecisionMode.SHADOW)
    decision: String,
) {
    init {
        val parsed = IrVerificationMode.parse(verification)
        check(IrVerificationMode.permitted(parsed, LaunchMode.current())) {
            "${IrVerificationMode.PROPERTY}=hmac is refused in launch mode ${LaunchMode.current()} (ADR-0352 §4)"
        }
        // An IR that decides money must be the signed one: with verification disabled every assessment
        // would be refused, so the misconfiguration is a boot failure rather than a month of skipped fees.
        check(
            ProductIrDecisionMode.parse(decision) != ProductIrDecisionMode.IR || parsed != IrVerificationMode.DISABLED,
        ) {
            "${ProductIrDecisionMode.PROPERTY}=ir needs ${IrVerificationMode.PROPERTY} other than disabled (ADR-0352 §4)"
        }
    }
}
