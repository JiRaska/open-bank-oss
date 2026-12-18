// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.shadow

import com.openbank.account.application.port.out.CatalogRevisionIrPort
import com.openbank.account.application.port.out.ProductShadowQueuePort
import com.openbank.account.application.port.out.RevisionIrCopyPort
import com.openbank.account.application.port.out.ShadowLegacySourcePort
import com.openbank.account.application.usecase.IrOpeningDecider
import com.openbank.account.application.usecase.OpeningShadowComparator
import com.openbank.account.application.usecase.ProductIrOpeningDecision
import com.openbank.account.application.usecase.ProductShadowService
import com.openbank.account.application.usecase.ProductShadowSources
import com.openbank.account.application.usecase.registerOpeningDecisionMetrics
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
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.net.URI
import java.nio.file.Path
import java.util.Optional

/**
 * How account verifies a product revision's publish-path signature before its IR may be compared
 * (ADR-0352 §4), the same three modes billing and interest use:
 *
 * - [DISABLED] (default): nothing is verified and nothing is compared; every IR-bearing opening is
 *   counted `not_comparable{reason="verification_disabled"}`, never as agreement.
 * - [OPENBAO]: OpenBao Transit `verify` on the publish key; account's role would hold `verify` only.
 * - [HMAC]: the dev/test secret product-catalog signs with in those profiles; refused at boot in a
 *   production launch.
 *
 * Turning on [OPENBAO] needs, outside this code: an OpenBao role for account holding `verify` only on the
 * publish key, the CA file of OpenBao's listener, and an egress NetworkPolicy to OpenBao.
 */
object IrVerificationMode {
    const val DISABLED = "disabled"
    const val OPENBAO = "openbao"
    const val HMAC = "hmac"
    const val PROPERTY = "openbank.account.product-shadow.verification.mode"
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
    @ConfigProperty(name = "openbank.account.product-shadow.verification.key-id", defaultValue = "product-ir-publish")
    private val keyId: String,
    /**
     * ADR-0403 D5: every classical key id a revision may be signed under (comma list); absent = [keyId] only.
     * A signature under any other key id is invalid.
     */
    @ConfigProperty(name = "openbank.account.product-shadow.verification.accepted-key-ids")
    private val acceptedKeyIds: Optional<String>,
    /** ADR-0403 D5 key marker: accepted key ids whose revisions MUST carry a valid ML-DSA-87 half. */
    @ConfigProperty(name = "openbank.account.product-shadow.verification.dual-required-key-ids")
    private val dualRequiredKeyIds: Optional<String>,
    /** ADR-0403 D5: trusted ML-DSA-87 public keys, `keyId:base64,...` (raw FIPS 204 or SPKI). */
    @ConfigProperty(name = "openbank.account.product-shadow.verification.ml-dsa-trusted-keys")
    private val mlDsaTrustedKeys: Optional<String>,
    /** ADR-0403 D5: the classical-only keys, named like product-catalog's. Never list the dual format's key. */
    @ConfigProperty(
        name = "openbank.account.product-shadow.verification.legacy-key-ids",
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

/** Wires the opening shadow. libs-runtime registers no beans (ADR-0320 rule 1); the producers live here. */
@ApplicationScoped
class ProductShadowWiring(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    private val mode: String,
    private val keys: IrVerificationKeys,
    @ConfigProperty(name = "openbank.account.product-shadow.verification.hmac-secret")
    private val hmacSecret: Optional<String>,
    @ConfigProperty(
        name = "openbank.account.product-shadow.verification.openbao.address",
        defaultValue = "https://openbao.vault.svc:8203",
    )
    private val baoAddress: String,
    @ConfigProperty(
        name = "openbank.account.product-shadow.verification.openbao.role",
        defaultValue = "account-ir-verify",
    )
    private val role: String,
    @ConfigProperty(
        name = "openbank.account.product-shadow.verification.openbao.sa-token-path",
        defaultValue = "/var/run/secrets/kubernetes.io/serviceaccount/token",
    )
    private val saTokenPath: String,
    /** PEM of the private CA behind OpenBao's TLS listener; absent = the JVM default trust store. */
    @ConfigProperty(name = "openbank.account.product-shadow.verification.openbao.ca-file")
    private val caFile: Optional<String>,
) {
    /**
     * Null when verification is disabled, and also when it is MISCONFIGURED (an unknown mode, HMAC in a
     * production launch, a missing secret, an unreadable CA file): such a shadow misconfiguration must not take
     * down account openings, so it degrades to "compare nothing" (counted `verification_disabled`), logs, and
     * raises [VERIFIER_CONFIG_FAILED]. The exception is a bad KEY LIST: [IrVerificationKeys] refuses the boot for
     * it in every mode, because it would weaken verification instead of switching it off.
     */
    fun verifier(
        meters: MeterRegistry? = null,
        launchMode: LaunchMode = LaunchMode.current(),
    ): IrSignatureVerifierPort? = runCatching { buildVerifier(launchMode) }.getOrElse { e ->
        if (e is Error) throw e
        log.errorf("product shadow: verification misconfigured (%s); comparing nothing", e.message)
        meters?.let { Counter.builder(VERIFIER_CONFIG_FAILED).tag("consumer", CONSUMER).register(it).increment() }
        null
    }

    private fun buildVerifier(launchMode: LaunchMode): IrSignatureVerifierPort? {
        val parsed = IrVerificationMode.parse(mode)
        check(IrVerificationMode.permitted(parsed, launchMode)) {
            "${IrVerificationMode.PROPERTY}=hmac is refused in launch mode $launchMode (ADR-0352 §4)"
        }
        return when (parsed) {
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
    }

    /** The verifier for `decision-mode: ir`: any misconfiguration throws instead of degrading to null. */
    fun strictVerifier(launchMode: LaunchMode = LaunchMode.current()): IrSignatureVerifierPort? =
        buildVerifier(launchMode)

    @Produces
    @Singleton
    fun productShadowService(
        queue: ProductShadowQueuePort,
        legacy: ShadowLegacySourcePort,
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductShadowService = ProductShadowService(
        sources = ProductShadowSources(queue, legacy, copies, catalog),
        verifier = verifier(meters),
        comparator = OpeningShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        recorder = ProductShadowRecorder(meters, CONSUMER),
        meters = meters,
    )

    private val log = Logger.getLogger(ProductShadowWiring::class.java)

    companion object {
        const val CONSUMER = "account"
        const val VERIFIER_CONFIG_FAILED = "openbank_product_shadow_verifier_config_failed_total"
    }
}

/**
 * Which path DECIDES an account opening (ADR-0352 §9: shadow, then switch). `shadow` (default):
 * `AccountService.openAccount` decides, the product IR's `onOpen` is only compared off the opening path.
 * `ir`: the signature-verified `onOpen` hook decides before anything is written, refusing (never falling
 * back) where it cannot decide ([com.openbank.account.application.usecase.IrOpeningDecider]). ADR-0352 §9
 * permits `ir` in an environment only after the shadow shows zero divergence there; no environment sets it.
 */
object ProductIrDecisionMode {
    const val PROPERTY = "openbank.account.product-ir.decision-mode"
    const val SHADOW = "shadow"
    const val IR = "ir"
    private val ALL = listOf(SHADOW, IR)

    fun parse(value: String): String =
        value.takeIf { it in ALL } ?: error("$PROPERTY must be one of $ALL, was '$value'")
}

/** Produces the opening decision path for the configured [ProductIrDecisionMode]. */
@ApplicationScoped
class ProductIrDecisionWiring(
    @ConfigProperty(name = ProductIrDecisionMode.PROPERTY, defaultValue = ProductIrDecisionMode.SHADOW)
    private val decisionMode: String,
    private val shadow: ProductShadowWiring,
) {
    @Produces
    @Singleton
    fun productIrOpeningDecision(
        copies: RevisionIrCopyPort,
        catalog: CatalogRevisionIrPort,
        meters: MeterRegistry,
    ): ProductIrOpeningDecision = when (ProductIrDecisionMode.parse(decisionMode)) {
        // Strict: a verifier misconfiguration fails here instead of degrading as the shadow does.
        ProductIrDecisionMode.IR -> IrOpeningDecider(
            copies,
            catalog,
            shadow.strictVerifier(),
            OpeningShadowComparator(ProductInterpreter(FinanceProductArithmetic))::compare,
            meters,
        )
        else -> ProductIrOpeningDecision.LegacyDecides
    }
}

/**
 * Boot-time validation (`@Startup`: an `@ApplicationScoped` bean's `init` would otherwise run on first
 * use): an unknown decision mode fails the boot, and so does `ir` with verification disabled, HMAC in a
 * production launch, an unknown verification mode, or a verifier that cannot be built (missing secret,
 * unreadable CA file), mirroring billing. In `shadow` a verification
 * misconfiguration does not fail the boot; it degrades the shadow ([ProductShadowWiring.verifier]), except
 * a bad key list, which [IrVerificationKeys] refuses at boot in every mode.
 */
@Startup
@ApplicationScoped
class ProductIrModeGuard(
    @ConfigProperty(name = IrVerificationMode.PROPERTY, defaultValue = IrVerificationMode.DISABLED)
    verification: String,
    @ConfigProperty(name = ProductIrDecisionMode.PROPERTY, defaultValue = ProductIrDecisionMode.SHADOW)
    decision: String,
    /** Resolved here in `ir`, so a bad secret, CA file or OpenBao setting fails the boot, not the first opening. */
    shadow: ProductShadowWiring,
) {
    init {
        if (ProductIrDecisionMode.parse(decision) == ProductIrDecisionMode.IR) {
            val parsed = IrVerificationMode.parse(verification)
            check(IrVerificationMode.permitted(parsed, LaunchMode.current())) {
                "${IrVerificationMode.PROPERTY}=hmac is refused in launch mode ${LaunchMode.current()} (ADR-0352 §4)"
            }
            // An IR that decides openings must be the signed one: with verification disabled every opening
            // would be refused, so the misconfiguration is a boot failure, not an outage of account opening.
            check(parsed != IrVerificationMode.DISABLED) {
                "${ProductIrDecisionMode.PROPERTY}=ir needs ${IrVerificationMode.PROPERTY} other than disabled " +
                    "(ADR-0352 §4)"
            }
            checkNotNull(shadow.strictVerifier()) { "${ProductIrDecisionMode.PROPERTY}=ir resolved no verifier" }
        }
    }
}

/** Registers the opening-decision counters at 0 on boot, in every mode, so alerts see a first sample. */
@Startup
@ApplicationScoped
class ProductIrOpeningMetricsRegistration(meters: MeterRegistry) {
    init {
        registerOpeningDecisionMetrics(meters)
    }
}
