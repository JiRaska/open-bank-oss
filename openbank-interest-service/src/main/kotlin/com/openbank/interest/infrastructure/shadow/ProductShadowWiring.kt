// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.shadow

import com.openbank.interest.application.port.out.CatalogRevisionIrPort
import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.ProductShadowQueuePort
import com.openbank.interest.application.port.out.RevisionIrCopyPort
import com.openbank.interest.application.port.out.ShadowLegacySourcePort
import com.openbank.interest.application.usecase.InterestIrDecider
import com.openbank.interest.application.usecase.InterestIrDecisionService
import com.openbank.interest.application.usecase.InterestShadowComparator
import com.openbank.interest.application.usecase.ProductShadowService
import com.openbank.interest.application.usecase.ProductShadowSources
import com.openbank.interest.application.usecase.VerifiedRevisionResolver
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
import java.time.Clock
import java.util.Optional

/**
 * How interest verifies a product revision's publish-path signature before its IR may be compared
 * (ADR-0352 §4), the same three modes billing uses:
 *
 * - [DISABLED] (default): nothing is verified and nothing is compared; every IR-bearing input is
 *   counted `not_comparable{reason="verification_disabled"}`.
 * - [OPENBAO]: OpenBao Transit `verify` on the publish key; interest's role would hold `verify` only.
 * - [HMAC]: the dev/test secret product-catalog signs with in those profiles; refused at boot in a
 *   production launch.
 */
object IrVerificationMode {
    const val DISABLED = "disabled"
    const val OPENBAO = "openbao"
    const val HMAC = "hmac"
    const val PROPERTY = "openbank.interest.product-shadow.verification.mode"
    private val ALL = listOf(DISABLED, OPENBAO, HMAC)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")

    fun permitted(mode: String, launchMode: LaunchMode): Boolean =
        mode != HMAC || launchMode == LaunchMode.DEVELOPMENT || launchMode == LaunchMode.TEST
}

/**
 * Which keys a product-IR revision signature may be verified under (ADR-0403 D5, #18533). Grouped so the
 * wiring stays one verifier; nothing here is a secret (key ids and PUBLIC keys).
 *
 * `@Startup`, so the key set is validated at BOOT in every verification and decision mode, `disabled`
 * included: an accepted key that is neither dual-required (missing, blank or misspelled
 * `dual-required-key-ids`) nor DECLARED legacy (`legacy-key-ids`) would let a revision stripped of its ML-DSA
 * half verify, and nothing later would report it. `key-id` alone never makes a key classical-only.
 */
@Startup
@Singleton
class IrVerificationKeys(
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    /**
     * ADR-0403 D5: every classical key id a revision may be signed under (comma list); absent = [keyId] only.
     * A signature under any other key id is invalid.
     */
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.accepted-key-ids")
    private val acceptedKeyIds: Optional<String>,
    /** ADR-0403 D5 key marker: accepted key ids whose revisions MUST carry a valid ML-DSA-87 half. */
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.dual-required-key-ids")
    private val dualRequiredKeyIds: Optional<String>,
    /** ADR-0403 D5: trusted ML-DSA-87 public keys, `keyId:base64,...` (raw FIPS 204 or SPKI). */
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.ml-dsa-trusted-keys")
    private val mlDsaTrustedKeys: Optional<String>,
    /** ADR-0403 D5: the classical-only keys, named like product-catalog's. Never list the dual format's key. */
    @ConfigProperty(
        name = "openbank.interest.product-shadow.verification.legacy-key-ids",
        defaultValue = "product-ir-publish",
    )
    private val legacyKeyIds: Optional<String>,
) {
    init {
        consumerVerifier { IrSignatureVerifierPort { _, _ -> false } }
    }

    /** Absent list = the single [keyId], i.e. exactly the pre-D5 behaviour. */
    fun accepted(): Set<String> = ConsumerIrSignatureVerifier.parseKeyIds(acceptedKeyIds.orElse(keyId))

    /** Routes each accepted key id to [perKey] and enforces the ML-DSA-87 half per configuration. */
    fun consumerVerifier(perKey: (String) -> IrSignatureVerifierPort) = ConsumerIrSignatureVerifier(
        classicalByKeyId = accepted().associateWith(perKey),
        trustedMlDsaKeys = ConsumerIrSignatureVerifier.parseTrustedMlDsaKeys(mlDsaTrustedKeys.orElse(null)),
        dualRequiredKeyIds = ConsumerIrSignatureVerifier.parseKeyIds(dualRequiredKeyIds.orElse(null)),
        classicalOnlyKeyIds = ConsumerIrSignatureVerifier.parseKeyIds(legacyKeyIds.orElse(null)),
    )
}

/** Wires the shadow comparator. libs-runtime registers no beans (ADR-0320 rule 1); the producers live here. */
@ApplicationScoped
class ProductShadowWiring(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    private val mode: String,
    private val keys: IrVerificationKeys,
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.hmac-secret")
    private val hmacSecret: Optional<String>,
    @ConfigProperty(
        name = "openbank.interest.product-shadow.verification.openbao.address",
        defaultValue = "https://openbao.vault.svc:8203",
    )
    private val baoAddress: String,
    @ConfigProperty(
        name = "openbank.interest.product-shadow.verification.openbao.role",
        defaultValue = "interest-ir-verify",
    )
    private val role: String,
    @ConfigProperty(
        name = "openbank.interest.product-shadow.verification.openbao.sa-token-path",
        defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token",
    )
    private val saTokenPath: String,
    /** PEM of the private CA behind OpenBao's TLS listener; absent = the JVM default trust store. */
    @ConfigProperty(name = "openbank.interest.product-shadow.verification.openbao.ca-file")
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
        legacy: ShadowLegacySourcePort,
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductShadowService = ProductShadowService(
        sources = ProductShadowSources(queue, legacy),
        resolver = VerifiedRevisionResolver(copies, catalog, verifier(), meters),
        comparator = InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        recorder = ProductShadowRecorder(meters, CONSUMER),
        meters = meters,
    )

    /**
     * Which path decides interest's amounts (ADR-0352 §9). `shadow`: the legacy arithmetic. `ir`: the verified
     * product IR of the pinned revision, preloaded off the posting path by [ProductShadowScheduler].
     */
    @Produces
    @Singleton
    fun interestIrDecision(
        pins: PinnedRevisionRefPort,
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
        clock: Clock,
    ): InterestIrDecisionPort = when (ProductIrDecisionMode.parse(decisionMode)) {
        ProductIrDecisionMode.IR -> InterestIrDecisionService(
            pins,
            VerifiedRevisionResolver(copies, catalog, verifier(), meters),
            InterestIrDecider(InterestShadowComparator(ProductInterpreter(FinanceProductArithmetic))),
            clock,
            meters,
        )
        else -> InterestIrDecisionPort.LEGACY
    }

    companion object {
        const val CONSUMER = "interest"
    }
}

/**
 * Which path DECIDES an accrual or capitalisation (ADR-0352 §9: shadow, then switch). `shadow`
 * (default): `InterestService`'s arithmetic decides and posts, the product IR is only compared. `ir`:
 * the signature-verified IR of the account's pinned revision decides ([InterestIrDecisionService]).
 * ADR-0352 §9/§10 permit setting `ir` in an environment only after zero divergence across a full
 * monthly cadence there, at the scale-6 accrual and at the currency-scale capitalisation, and after
 * the bit-exact golden test over production-shaped data; the default never changes before that.
 */
object ProductIrDecisionMode {
    const val PROPERTY = "openbank.interest.product-ir.decision-mode"
    const val SHADOW = "shadow"
    const val IR = "ir"
    private val ALL = listOf(SHADOW, IR)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")
}

/**
 * Boot-time validation (`@Startup`: an `@ApplicationScoped` bean's `init` would otherwise run on first
 * use): an unknown verification mode, HMAC in a production launch, or any decision mode other than
 * `shadow` fails the boot instead of reaching a scheduler.
 * A bad key list is refused separately, by [IrVerificationKeys], in every mode.
 */
@Startup
@ApplicationScoped
class ProductIrModeGuard(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    verification: String,
    @ConfigProperty(name = ProductIrDecisionMode.PROPERTY, defaultValue = ProductIrDecisionMode.SHADOW)
    decision: String,
    @ConfigProperty(name = "openbank.interest.product-shadow.enabled")
    shadowEnabled: Boolean,
) {
    init {
        val parsed = IrVerificationMode.parse(verification)
        check(IrVerificationMode.permitted(parsed, LaunchMode.current())) {
            "${IrVerificationMode.PROPERTY}=hmac is refused in launch mode ${LaunchMode.current()} (ADR-0352 §4)"
        }
        // `ir` decides money from the signed revision only, and its revisions are preloaded by the shadow
        // scheduler: either missing would refuse every pinned accrual, so it is a boot failure instead.
        if (ProductIrDecisionMode.parse(decision) == ProductIrDecisionMode.IR) {
            check(parsed != IrVerificationMode.DISABLED) {
                "${ProductIrDecisionMode.PROPERTY}=ir needs ${IrVerificationMode.PROPERTY} " +
                    "other than disabled (ADR-0352 §4)"
            }
            check(shadowEnabled) {
                "${ProductIrDecisionMode.PROPERTY}=ir needs openbank.interest.product-shadow.enabled=true: " +
                    "its scheduler preloads the verified revisions and keeps measuring divergence"
            }
        }
    }
}
