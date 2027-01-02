// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.product.ir.IrDayCount
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.productcatalog.application.CatalogNotFoundException
import com.openbank.productcatalog.application.CatalogValidationException
import com.openbank.productcatalog.application.PublicationRule
import com.openbank.productcatalog.application.port.out.GenericCatalogRepository
import com.openbank.productcatalog.domain.Fee
import com.openbank.productcatalog.domain.Product
import com.openbank.productcatalog.domain.ProductStatus
import com.openbank.productcatalog.domain.ProductValidation
import com.openbank.productcatalog.domain.catalog.CatalogValue
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.PriceCadence
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.domain.catalog.PriceKind
import com.openbank.productcatalog.domain.catalog.PriceRole
import com.openbank.productcatalog.domain.catalog.ProductOffering
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.SchemaViolation
import com.openbank.productcatalog.domain.catalog.TaxTreatment
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import com.openbank.productcatalog.infrastructure.catalog.toPlainTree
import io.vertx.core.json.JsonObject
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID

/** The only place where the legacy banking document is translated to the generic catalog model. */
@ApplicationScoped
class BankV1CatalogMapping(private val mapper: ObjectMapper, private val catalogJson: CatalogJson) {
    internal object DeclaredOffering {
        /**
         * The specification id is the account product id however the deposit was authored, from a
         * definitions file or in Product Studio. [DepositPublicationRule] holds both to the same terms.
         */
        fun matchesDeclaredSpecification(spec: ProductSpecification): Boolean = spec.schemaRef == DECLARED_SCHEMA

        fun matchesDeclaredRevision(revision: ProductRevision): Boolean {
            val fields = revision.content.attributes.values
            val type = (fields["productType"] as? CatalogValue.TextValue)?.value
            val interest = (fields["interest"] as? CatalogValue.ObjectValue)?.values
            val rateType = (interest?.get("rateType") as? CatalogValue.TextValue)?.value
            return revision.schemaRef == DECLARED_SCHEMA && type == "SAVINGS" && rateType == "FIXED"
        }

        /** A published rate that is not an exact decimal is a defect in the revision, reported as one. */
        private fun annualRateOf(offeringCode: String, value: CatalogValue?): BigDecimal {
            val raw = (value as? CatalogValue.TextValue)?.value
            val rate = when (value) {
                is CatalogValue.DecimalValue -> value.value
                is CatalogValue.TextValue -> parseAnnualRate(value.value)
                else -> null
            }
            val parsedRate = rate ?: throw CatalogValidationException(
                listOf(
                    SchemaViolation(
                        instancePath = "/interest/annualRate",
                        schemaPath = "#/properties/interest/properties/annualRate",
                        keyword = "format",
                        message = "declared deposit $offeringCode has a malformed annualRate: ${raw ?: value}",
                    ),
                ),
            )
            requireFiniteLegacyRate(offeringCode, parsedRate)
            return parsedRate
        }

        private fun requireFiniteLegacyRate(offeringCode: String, rate: BigDecimal) {
            if (!rate.toDouble().isFinite()) {
                throw CatalogValidationException(
                    listOf(
                        SchemaViolation(
                            instancePath = "/interest/annualRate",
                            schemaPath = "#/properties/interest/properties/annualRate",
                            keyword = "format",
                            message = "declared deposit $offeringCode has an annualRate outside the finite v1 range",
                        ),
                    ),
                )
            }
        }

        fun declaredProduct(productId: UUID, offeringCode: String, revision: ProductRevision): Product? {
            val fields = revision.content.attributes.values
            val currency = (fields["currency"] as? CatalogValue.TextValue)?.value ?: return null
            val interest = (fields["interest"] as? CatalogValue.ObjectValue)?.values ?: return null
            val rate = annualRateOf(offeringCode, interest["annualRate"])
            val names = revision.content.name.values
            val name = names["en"] ?: names.toSortedMap().values.firstOrNull() ?: return null
            return Product(
                id = productId.toString(),
                code = offeringCode,
                name = name,
                type = "SAVINGS",
                currency = currency,
                status = ProductStatus.ACTIVE,
                isPublic = false,
                // The v1 contract field is a double; the value is parsed exactly first so a
                // malformed or non-finite rate (NaN, Infinity, 1e400) can never reach it.
                baseRate = rate.toDouble(),
                fees = revision.content.prices.filter { it.role == PriceRole.FEE }.map { it.toFee() },
                createdAt = revision.createdAt,
                updatedAt = revision.updatedAt,
                revision = revision.number,
            )
        }
    }

    fun contentOf(product: Product): RevisionContent = RevisionContent(
        name = LocalizedText(mapOf("en" to product.name)),
        description = product.description?.takeIf(String::isNotBlank)?.let { LocalizedText(mapOf("en" to it)) },
        attributes = CatalogValue.ObjectValue(
            mapOf(
                PRODUCT_TYPE to CatalogValue.TextValue(product.type),
                CURRENCY to CatalogValue.TextValue(product.currency),
                LEGACY_DOCUMENT to CatalogValue.TextValue(mapper.writeValueAsString(product)),
            ),
        ),
        prices = buildList {
            if (product.baseRate >= 0.0) add(product.baseRate.baseRatePrice())
            product.fees.forEach { add(it.toPrice()) }
        },
        documentCodes = product.termsAndConditions.mapNotNull { it.documentTemplateCode }.distinct(),
    )

    fun validatedLegacyProduct(revision: CatalogRevisionEntity): Product {
        val content = catalogJson.toContent(mapper.readTree(revision.content.encode()))
        val legacyJson = (content.attributes.values[LEGACY_DOCUMENT] as? CatalogValue.TextValue)?.value
            ?: throw IllegalArgumentException("mapped banking revision has no lossless legacyDocument")
        val product = runCatching { LegacyProductJson.readProduct(mapper, legacyJson) }
            .getOrElse { throw IllegalArgumentException("legacyDocument is not a valid bank product", it) }
        ProductValidation.requireValid(product)
        val outerType = (content.attributes.values[PRODUCT_TYPE] as? CatalogValue.TextValue)?.value
        val outerCurrency = (content.attributes.values[CURRENCY] as? CatalogValue.TextValue)?.value
        require(outerType == product.type) { "productType contradicts legacyDocument" }
        require(outerCurrency == product.currency) { "currency contradicts legacyDocument" }
        val expected = contentOf(product)
        require(content == expected) { "generic banking content contradicts legacyDocument" }
        return product
    }

    fun isEquivalentDraft(revision: CatalogRevisionEntity, product: Product): Boolean = runCatching {
        catalogJson.toContent(mapper.readTree(revision.content.encode())) == contentOf(product)
    }.getOrDefault(false)

    /** Published v2 content intentionally projects to ACTIVE and advances v1 audit timestamps/version. */
    fun isEquivalentPublishedProjection(revision: CatalogRevisionEntity, product: Product): Boolean = runCatching {
        comparable(validatedLegacyProduct(revision).copy(status = ProductStatus.ACTIVE)) == comparable(product)
    }.getOrDefault(false)

    fun toEntity(revision: ProductRevision) = CatalogRevisionEntity().also {
        it.id = revision.id
        it.offeringId = revision.offeringId
        it.number = revision.number
        it.schemaId = revision.schemaRef.id
        it.schemaVersion = revision.schemaRef.version
        it.state = revision.state.name
        it.content = JsonObject(catalogJson.toContentNode(revision.content).toString())
        it.effectiveFrom = revision.effectiveFrom
        it.effectiveTo = revision.effectiveTo
        it.makerId = revision.makerId
        it.checkerId = revision.checkerId
        it.reason = revision.reason
        it.contentHash = revision.contentHash
        it.createdAt = revision.createdAt
        it.updatedAt = revision.updatedAt
        it.revision = revision.revision
    }

    fun priceEntities(revision: ProductRevision): List<CatalogPriceEntity> = revision.content.prices.map { price ->
        CatalogPriceEntity().apply {
            id = Ids.newId()
            revisionId = revision.id
            code = price.code
            kind = price.kind.name
            value = price.value
            currency = price.currency
            unit = price.unit
            cadence = price.cadence.name
            taxTreatment = price.taxTreatment.name
            effectiveFrom = price.effectiveFrom
            effectiveTo = price.effectiveTo
            role = price.role?.name
        }
    }

    fun applyProjection(entity: ProductEntity, product: Product) {
        entity.code = product.code
        entity.type = product.type
        entity.status = product.status.name
        entity.currency = product.currency
        entity.doc = mapper.writeValueAsString(product)
    }

    private fun Double.baseRatePrice() = PriceComponent(
        code = "BASE_RATE",
        kind = PriceKind.RATE,
        value = BigDecimal.valueOf(this),
        unit = "annual-rate",
        cadence = PriceCadence.ANNUALLY,
        taxTreatment = TaxTreatment.UNSPECIFIED,
    )

    private fun comparable(product: Product) = product.copy(
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        revision = 0,
    )

    private fun Fee.toPrice() = PriceComponent(
        code = feeCode(id),
        kind = PriceKind.AMOUNT,
        value = BigDecimal.valueOf(amount),
        currency = currency,
        unit = frequency.lowercase(),
        cadence = when (frequency.uppercase()) {
            "DAILY" -> PriceCadence.DAILY
            "MONTHLY" -> PriceCadence.MONTHLY
            "QUARTERLY" -> PriceCadence.QUARTERLY
            "ANNUAL", "ANNUALLY", "YEARLY" -> PriceCadence.ANNUALLY
            "ONE_TIME", "ONCE" -> PriceCadence.ONCE
            else -> PriceCadence.USAGE
        },
        taxTreatment = TaxTreatment.UNSPECIFIED,
    )

    companion object {
        internal val DECLARED_SCHEMA = SchemaRef("org.openbank.banking.deposit", 3)

        /** Exact decimal parse; rejects everything `toDoubleOrNull` would have bent into a double. */
        internal fun parseAnnualRate(raw: String): BigDecimal? =
            raw.takeIf { RATE_PATTERN.matches(it) }?.let(::BigDecimal)

        private val RATE_PATTERN = Regex("""-?\d+(\.\d+)?""")

        internal fun declaredProductId(code: String): UUID =
            UUID.nameUUIDFromBytes("declarative-deposit:$code".toByteArray(StandardCharsets.UTF_8))

        const val LEGACY_DOCUMENT = "legacyDocument"
        private const val PRODUCT_TYPE = "productType"
        private const val CURRENCY = "currency"
        private const val MAX_FEE_CODE_PREFIX_LENGTH = 38
        private const val FEE_HASH_LENGTH = 20
        private val NON_CODE_CHARACTER = Regex("[^A-Z0-9]+")

        private fun feeCode(id: String): String {
            val prefix = id.uppercase().replace(NON_CODE_CHARACTER, "_").trim('_')
                .ifBlank { "FEE" }.take(MAX_FEE_CODE_PREFIX_LENGTH)
            val hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(id.toByteArray(StandardCharsets.UTF_8)),
            ).take(FEE_HASH_LENGTH).uppercase()
            return "FEE_${prefix}_$hash"
        }
    }
}

/** The v1 view of a fee that billing charges from the price components; the code is its id there too. */
private fun PriceComponent.toFee() = Fee(
    id = code,
    name = code.lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase),
    type = if (cadence == PriceCadence.USAGE) "TRANSACTION" else legacyFrequency(),
    amount = value.toDouble(),
    currency = requireNotNull(currency) { "a FEE price component is an AMOUNT and has a currency" },
    frequency = legacyFrequency(),
)

private fun PriceComponent.legacyFrequency(): String = when (cadence) {
    PriceCadence.ONCE -> "ONE_TIME"
    PriceCadence.ANNUALLY -> "ANNUAL"
    PriceCadence.USAGE -> "PER_TRANSACTION"
    PriceCadence.DAILY, PriceCadence.MONTHLY, PriceCadence.QUARTERLY -> cadence.name
}

/**
 * A deposit states its rate, day count and fees twice: in the attributes and prices that interest and
 * billing execute today, and in the product IR that replaces them (ADR-0352). Two different answers
 * would only surface later, as a divergence on a live account.
 */
internal object DepositBehaviour {
    /** The deposit schema's day-count spelling to the IR's: the conventions interest-service accrues with. */
    private val IR_DAY_COUNTS = mapOf(
        "ACT_365" to IrDayCount.ACT_365_FIXED,
        "ACT_360" to IrDayCount.ACT_360,
        "ACT_ACT" to IrDayCount.ACT_ACT,
        "THIRTY_360" to IrDayCount.THIRTY_360_BOND_BASIS,
    )

    fun contradictions(code: String, content: RevisionContent, ir: ProductRevisionIr): List<SchemaViolation> =
        buildList {
            val attributes = content.attributes.values
            val interest = (attributes["interest"] as? CatalogValue.ObjectValue)?.values.orEmpty()
            if (ir.productCode != code) {
                add(
                    violation(
                        "/behaviour/productCode",
                        "behaviour productCode '${ir.productCode}' is not the deposit's code",
                    ),
                )
            }
            if (ir.currency != attributes["currency"].text()) {
                add(
                    violation(
                        "/behaviour/currency",
                        "behaviour currency ${ir.currency} contradicts the deposit's currency",
                    ),
                )
            }
            val declaredRate = interest["annualRate"].text()?.let(BankV1CatalogMapping::parseAnnualRate)
            if (interest["rateType"].text() == "FIXED" && !ir.interest?.rate.sameAs(declaredRate)) {
                add(
                    violation(
                        "/behaviour/interest/rate",
                        "behaviour interest rate ${ir.interest?.rate} contradicts interest.annualRate $declaredRate",
                    ),
                )
            }
            val declaredDayCount = interest["dayCount"].text()
            if (ir.interest?.dayCount != IR_DAY_COUNTS[declaredDayCount]) {
                add(
                    violation(
                        "/behaviour/interest/dayCount",
                        "behaviour day count ${ir.interest?.dayCount} contradicts interest.dayCount $declaredDayCount",
                    ),
                )
            }
            val declaredFees = content.prices.filter { it.role == PriceRole.FEE }
                .map { Triple(it.code, it.value.stripTrailingZeros(), it.cadence.name) }
            val behaviourFees = ir.fees.map { Triple(it.feeCode, it.amount.stripTrailingZeros(), it.cadence.name) }
            if (declaredFees.size != behaviourFees.size || declaredFees.toSet() != behaviourFees.toSet()) {
                add(
                    violation(
                        "/behaviour/fees",
                        "behaviour fees $behaviourFees contradict the FEE price components $declaredFees",
                    ),
                )
            }
        }

    private fun BigDecimal?.sameAs(other: BigDecimal?) = this != null && other != null && compareTo(other) == 0
}

private fun CatalogValue?.text(): String? = (this as? CatalogValue.TextValue)?.value

private fun violation(path: String, message: String) =
    SchemaViolation(instancePath = path, schemaPath = "#", keyword = "publication", message = message)

/**
 * Accounts can be opened on a published deposit of this schema, and its interest is accrued from the
 * published event. Interest keeps one rate per specification and works in whole UTC days: it rejects a
 * revision that starts or ends within a day, and the account would then earn nothing without an error.
 * Billing charges only the prices that say they are a fee, in the account's currency.
 */
@ApplicationScoped
class DepositPublicationRule : PublicationRule {
    override fun violations(
        specification: ProductSpecification,
        offering: ProductOffering,
        draft: ProductRevision,
    ): List<SchemaViolation> {
        if (specification.schemaRef != BankV1CatalogMapping.DECLARED_SCHEMA) return emptyList()
        return buildList {
            if (offering.code != specification.code) {
                add(
                    violation(
                        "",
                        "offering ${offering.code} must have the code of its specification, ${specification.code}: " +
                            "a deposit has one rate per specification",
                    ),
                )
            }
            // For every rate type: a start within the day also ends the earlier revision within that day.
            if (draft.effectiveFrom?.isUtcMidnight() != true) {
                add(violation("/effectiveFrom", "effectiveFrom must be set to midnight UTC or it earns nothing"))
            }
            if (draft.effectiveTo?.isUtcMidnight() == false) {
                add(violation("/effectiveTo", "effectiveTo must be midnight UTC or it earns nothing"))
            }
            if (!fitsInterestRate(draft)) {
                add(
                    violation(
                        "/interest/annualRate",
                        "annualRate must be a fraction below $RATE_LIMIT with up to $MAX_RATE_SCALE decimals",
                    ),
                )
            }
            addAll(priceViolations(draft.content))
            draft.content.behaviour?.let { behaviour ->
                val ir = ProductIrParser.fromTree(behaviour.toPlainTree())
                addAll(DepositBehaviour.contradictions(specification.code, draft.content, ir))
            }
        }
    }

    private fun priceViolations(content: RevisionContent): List<SchemaViolation> {
        val currency = content.attributes.values["currency"].text()
        return content.prices.mapIndexedNotNull { index, price ->
            when {
                price.role == null && price.kind == PriceKind.AMOUNT ->
                    violation("/prices/$index/role", "price ${price.code} must have a role or it is never charged")
                price.role == PriceRole.FEE && price.currency != currency ->
                    violation("/prices/$index/currency", "fee ${price.code} must be in the currency $currency")
                else -> null
            }
        }
    }

    private fun fitsInterestRate(draft: ProductRevision): Boolean {
        val interest = (draft.content.attributes.values["interest"] as? CatalogValue.ObjectValue)?.values.orEmpty()
        return interest["annualRate"].text()?.let(BankV1CatalogMapping::parseAnnualRate).let {
            it == null || (it < RATE_LIMIT && it.stripTrailingZeros().scale() <= MAX_RATE_SCALE)
        }
    }

    private fun Instant.isUtcMidnight(): Boolean = this == truncatedTo(ChronoUnit.DAYS)

    private companion object {
        /** interest-service stores a rate as NUMERIC(20,18) and rejects any other. */
        const val MAX_RATE_SCALE = 18
        val RATE_LIMIT = BigDecimal("100")
    }
}

/** Resolves published products at the legacy banking API boundary. */
@ApplicationScoped
class BankV1PublishedLookup(private val repository: GenericCatalogRepository, private val clock: Clock) {
    suspend fun findPublishedForLegacyProduct(productId: UUID, effectiveAt: Instant): ProductRevision =
        repository.findPublishedForLegacyProduct(productId, effectiveAt)
            ?: findPublishedDeclaredOffering(productId, effectiveAt)
            ?: throw CatalogNotFoundException(
                "no published revision of legacy product $productId is effective at $effectiveAt",
            )

    /** Such a deposit owns its identity in v2; it is never mirrored into an editable v1 row. */
    suspend fun findDeclaredOfferingProduct(productId: UUID): Product? {
        val revision = findPublishedDeclaredOffering(productId, clock.instant()) ?: return null
        val offering = repository.findOffering(revision.offeringId)
            ?: throw CatalogNotFoundException("offering ${revision.offeringId} does not exist")
        return BankV1CatalogMapping.DeclaredOffering.declaredProduct(productId, offering.code, revision)
    }

    private suspend fun findPublishedDeclaredOffering(productId: UUID, effectiveAt: Instant): ProductRevision? {
        val spec = repository.findSpecification(productId) ?: return null
        if (!BankV1CatalogMapping.DeclaredOffering.matchesDeclaredSpecification(spec)) return null
        val offering = repository.listOfferings(spec.id).singleOrNull { it.code == spec.code } ?: return null
        val revision = repository.findPublished(offering.id, effectiveAt) ?: return null
        return revision.takeIf(BankV1CatalogMapping.DeclaredOffering::matchesDeclaredRevision)
    }
}
