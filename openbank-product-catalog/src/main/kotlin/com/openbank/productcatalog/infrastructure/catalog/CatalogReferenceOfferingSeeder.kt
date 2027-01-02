// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.catalog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.product.ir.IrDayCount
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.productcatalog.application.GenericCatalogService
import com.openbank.productcatalog.domain.catalog.LocalizedText
import com.openbank.productcatalog.domain.catalog.MarketContext
import com.openbank.productcatalog.domain.catalog.PriceComponent
import com.openbank.productcatalog.domain.catalog.PriceRole
import com.openbank.productcatalog.domain.catalog.ProductSpecification
import com.openbank.productcatalog.domain.catalog.RevisionContent
import com.openbank.productcatalog.domain.catalog.SchemaRef
import com.openbank.productcatalog.domain.catalog.SchemaValidationResult
import com.openbank.productcatalog.infrastructure.persistence.BankV1CatalogMapping
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ADR-0341 adoption: the treasury own-dealing instruments and the CZ DPS / DIP pension offerings
 * exist as catalog offerings, so a contract can pin one of their revisions.
 *
 * Every offering is seeded with an open DRAFT revision under the system maker
 * [SEED_ACTOR]. Publishing stays a separate human step by a different checker (ADR-0257
 * maker-checker, and ADR-0334 dual approval for the pension offerings, whose values are
 * illustrative until legal and commercial review): seeding must never make a revision pinnable on
 * its own. Idempotent — an offering that already exists is left alone, whatever state its
 * revisions are in, so it never competes with a human editing the draft.
 *
 * A suspend `@Scheduled` method, not a startup observer: the repository is reactive, and the
 * scheduler is the supported way to give it a Vert.x context (see `BankV1CompatibilityBackfill`).
 */
@ApplicationScoped
class CatalogReferenceOfferingSeeder(
    private val service: GenericCatalogService,
    private val mapper: ObjectMapper,
    private val catalogJson: CatalogJson,
    private val clock: Clock,
    private val deposits: DeclarativeDepositDefinitions,
    domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.catalog.reference-offerings-enabled", defaultValue = "true")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.catalog.packs", defaultValue = "banking,insurance,retirement")
    private val enabledPacks: java.util.Optional<String>,
) {
    @Inject
    internal lateinit var loans: DeclarativeLoanDefinitions

    private val log = Logger.getLogger(CatalogReferenceOfferingSeeder::class.java)
    private val liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW_NAME, EXPECTED_INTERVAL)
    private val complete = AtomicBoolean(false)

    @Scheduled(
        every = "\${openbank.catalog.reference-offering-seed-interval:60s}",
        delayed = "\${openbank.catalog.reference-offering-seed-initial-delay:45s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "catalog-reference-offering-seeder",
    )
    suspend fun seedAfterPacks() {
        if (!enabled || complete.get()) {
            liveness.recordSuccess()
            return
        }
        val packs = enabledPacks.orElse("").split(',').map(String::trim).toSet()
        val seeded = plans(packs).sumOf { seed(it) }
        complete.set(true)
        if (seeded > 0) log.info("Seeded $seeded reference catalog offering(s) as drafts (ADR-0341).")
        liveness.recordSuccess()
    }

    private suspend fun seed(plan: SpecificationPlan): Int {
        val existing = service.listSpecifications().firstOrNull { it.code == plan.code }
        val specification = existing ?: service.createSpecification(
            plan.specification(Instant.now(clock)),
            SEED_ACTOR,
        )
        check(plan.id == null || (specification.id == plan.id && specification.schemaRef == plan.schema)) {
            "catalog specification ${plan.code} conflicts with its declarative identity"
        }
        val known = service.listOfferings(specification.id).associateBy { it.code }
        return plan.offerings.count { offering ->
            val existingOffering = known[offering.code]
            if (existingOffering != null &&
                (plan.id == null || service.listRevisions(existingOffering.id).isNotEmpty())
            ) {
                return@count false
            }
            val created =
                existingOffering ?: service.createOffering(specification.id, offering.code, MARKET, SEED_ACTOR)
            service.createDraft(
                offeringId = created.id,
                schemaRef = plan.schema,
                content = RevisionContent(
                    name = LocalizedText(mapOf("en" to offering.name)),
                    attributes = catalogJson.toObject(offering.attributes),
                    prices = offering.prices,
                    behaviour = offering.behaviour?.let(catalogJson::toObject),
                ),
                effectiveFrom = offering.effectiveFrom,
                effectiveTo = null,
                actorId = SEED_ACTOR,
            )
            true
        }
    }

    internal fun plans(packs: Set<String>): List<SpecificationPlan> = buildList {
        if ("banking" in packs) {
            add(treasuryPlan())
            add(protectedAccountPlan())
            addAll(
                deposits.definitions.map { definition ->
                    SpecificationPlan(
                        code = definition.code,
                        schema = BankV1CatalogMapping.DECLARED_SCHEMA,
                        offerings = listOf(
                            OfferingPlan(
                                definition.code,
                                definition.name,
                                definition.attributes,
                                definition.prices,
                                definition.effectiveFrom,
                                definition.behaviour,
                            ),
                        ),
                        id = definition.productId,
                    )
                },
            )
            addAll(loans.definitions.map(::loanPlan))
        }
        if ("retirement" in packs) addAll(pensionPlans())
    }

    private fun treasuryPlan() = SpecificationPlan(
        code = "TREASURY_INSTRUMENT",
        schema = SchemaRef("org.openbank.banking.treasury-instrument", 1),
        offerings = TREASURY.map { it.toOffering(mapper) },
    )

    /**
     * ADR-0405: the CZ protected account (o.s.r. s.304c) as an ordinary DRAFT. Fee-free and CZK; a
     * human checker publishes it. Statutory terms are not attributes — the jurisdiction pack owns
     * them and the pack's legalBinding refuses a fee at write and at publish.
     */
    private fun protectedAccountPlan(): SpecificationPlan {
        val attributes = mapper.createObjectNode().apply {
            put("currency", "CZK")
            put("capability", "legal.protected-account")
            set<ObjectNode>(
                "features",
                mapper.createObjectNode().put("debitCard", false).put("overdraft", false).put("onlineBanking", true),
            )
            put("accountingClass", "CUSTOMER_DEPOSIT_DEMAND")
            set<ObjectNode>(
                "regulatoryClass",
                mapper.createObjectNode()
                    .put("finrepInstrument", "DEPOSITS_OVERNIGHT")
                    .put("counterpartySector", "HOUSEHOLDS"),
            )
        }
        return SpecificationPlan(
            code = "PROTECTED_ACCOUNT",
            schema = SchemaRef("org.openbank.banking.statutory-protection", 1),
            offerings = listOf(
                OfferingPlan("CZ_PROTECTED_ACCOUNT", "Protected account (CZ, o.s.r. s.304c)", attributes),
            ),
        )
    }

    private fun loanPlan(definition: DeclarativeLoanDefinitions.Definition) = SpecificationPlan(
        code = definition.code,
        schema = DeclarativeLoanDefinitions.LOAN_SCHEMA,
        offerings = listOf(
            OfferingPlan(
                code = definition.code,
                name = definition.name,
                attributes = definition.attributes,
                effectiveFrom = definition.effectiveFrom,
                behaviour = definition.behaviour,
            ),
        ),
        id = definition.specificationId,
    )

    private fun pensionPlans(): List<SpecificationPlan> {
        val fixture = requireNotNull(javaClass.getResourceAsStream(PENSION_RESOURCE)) {
            "pension seed resource $PENSION_RESOURCE is missing"
        }.use(mapper::readTree)["offerings"].toList()
        return fixture.groupBy { it["attributes"]["productLine"].asText() }.map { (line, rows) ->
            SpecificationPlan(
                code = "CZ_${line}_PACK",
                schema = SchemaRef(PENSION_SCHEMA_ID, PENSION_SCHEMA_VERSION),
                offerings = rows.map { row -> pensionOffering(line, row) },
            )
        }.sortedBy { it.code }
    }

    private fun pensionOffering(line: String, row: JsonNode): OfferingPlan {
        val attributes = (row["attributes"].deepCopy<JsonNode>() as ObjectNode).apply {
            putArray("instrumentClasses").add(if (line == "DPS") "PENSION_FUNDS" else "BOND_FUNDS")
            put("accountingClass", "PENSION_SAVINGS_$line")
            set<ObjectNode>(
                "regulatoryClass",
                mapper.createObjectNode()
                    .put("finrepInstrument", "OFF_BALANCE_DISTRIBUTED_PENSION_PRODUCT")
                    .put("counterpartySector", "HOUSEHOLDS"),
            )
        }
        return OfferingPlan(row["offeringCode"].asText(), row["name"].asText(), attributes)
    }

    internal data class OfferingPlan(
        val code: String,
        val name: String,
        val attributes: JsonNode,
        val prices: List<PriceComponent> = emptyList(),
        val effectiveFrom: Instant? = null,
        val behaviour: JsonNode? = null,
    )

    internal data class SpecificationPlan(
        val code: String,
        val schema: SchemaRef,
        val offerings: List<OfferingPlan>,
        val id: UUID? = null,
    ) {
        fun specification(at: Instant): ProductSpecification = id?.let {
            ProductSpecification(id = it, code = code, schemaRef = schema, createdAt = at)
        } ?: ProductSpecification(code = code, schemaRef = schema, createdAt = at)
    }

    private data class TreasuryInstrument(
        val type: String,
        val name: String,
        val counterpartyKind: String,
        val side: String,
        val currencies: List<String>,
        val accountingClass: String,
        val finrep: String,
        val sector: String,
        val maxTenorDays: Int?,
    ) {
        fun toOffering(mapper: ObjectMapper): OfferingPlan {
            val attributes = mapper.createObjectNode().apply {
                put("instrumentType", type)
                put("counterpartyKind", counterpartyKind)
                put("balanceSide", side)
                putArray("currencies").also { array -> currencies.forEach(array::add) }
                maxTenorDays?.let { put("maxTenorDays", it) }
                put("accountingClass", accountingClass)
                set<ObjectNode>(
                    "regulatoryClass",
                    mapper.createObjectNode().put("finrepInstrument", finrep).put("counterpartySector", sector),
                )
            }
            return OfferingPlan("TREASURY_$type", name, attributes)
        }
    }

    companion object {
        const val SEED_ACTOR = "system:trusted-pack-seeder"
        private const val WORKFLOW_NAME = "catalog-reference-offering-seed"
        private const val PENSION_SCHEMA_ID = "org.openbank.retirement.pension-savings"
        private const val PENSION_SCHEMA_VERSION = 3
        private const val PENSION_RESOURCE = "/catalog-seeds/retirement/cz-illustrative-offerings.json"
        private const val OVERNIGHT_DAYS = 1
        private val EXPECTED_INTERVAL: Duration = Duration.ofSeconds(60)
        private val MARKET = MarketContext(countries = setOf("CZ"))
        private val BANK_CURRENCIES = listOf("CZK", "EUR")

        // Dealer-entered prices stay out of the catalog (ADR-0341 D4): classification and limits only.
        private val TREASURY = listOf(
            TreasuryInstrument(
                "MM_PLACEMENT", "Money-market placement with a bank", "BANK", "ASSET", BANK_CURRENCIES,
                "INTERBANK_PLACEMENT", "LOANS_AND_ADVANCES", "CREDIT_INSTITUTIONS", null,
            ),
            TreasuryInstrument(
                "MM_BORROWING", "Money-market borrowing from a bank", "BANK", "LIABILITY", BANK_CURRENCIES,
                "INTERBANK_BORROWING", "BORROWINGS_AT_AMORTISED_COST", "CREDIT_INSTITUTIONS", null,
            ),
            TreasuryInstrument(
                "CNB_DEPOSIT_FACILITY", "Overnight deposit facility at the CNB", "CENTRAL_BANK", "ASSET",
                listOf("CZK"), "CNB_DEPOSIT_FACILITY", "CASH_BALANCES_AT_CENTRAL_BANKS", "CENTRAL_BANK",
                OVERNIGHT_DAYS,
            ),
            TreasuryInstrument(
                "CNB_LOMBARD", "Overnight CNB lombard borrowing", "CENTRAL_BANK", "LIABILITY", listOf("CZK"),
                "CNB_LOMBARD_BORROWING", "BORROWINGS_AT_AMORTISED_COST", "CENTRAL_BANK", OVERNIGHT_DAYS,
            ),
            TreasuryInstrument(
                "FX_SPOT", "Foreign-exchange spot deal", "BANK", "POSITION", BANK_CURRENCIES,
                "FX_SPOT_POSITION", "FX_SPOT_POSITION", "CREDIT_INSTITUTIONS", null,
            ),
        )
    }
}

/**
 * The declarative deposit file, parsed and validated ONCE at boot.
 *
 * `@Startup` + validation in the constructor is the module's fail-fast convention for a
 * misconfiguration (`BankV1PackGuard`, `StandaloneIssuerGuard`): a malformed file stops the pod
 * from becoming Ready instead of making [CatalogReferenceOfferingSeeder] throw on every scheduler
 * tick while the pod reports healthy. The file ships in the image, so a bad one is a build defect,
 * never runtime data worth skipping past.
 */
@Startup
@ApplicationScoped
class DeclarativeDepositDefinitions(
    mapper: ObjectMapper,
    catalogJson: CatalogJson,
    validator: JsonSchemaCatalogValidator,
    @ConfigProperty(
        name = "openbank.catalog.deposit-definitions",
        defaultValue = "/catalog-seeds/banking/deposits.json",
    )
    resource: String,
) {
    val definitions: List<Definition> = parse(
        mapper,
        requireNotNull(javaClass.getResourceAsStream(resource)) {
            "deposit definitions resource is missing: $resource"
        },
        resource,
    )

    init {
        if (definitions.isNotEmpty()) {
            val schemaRef = BankV1CatalogMapping.DECLARED_SCHEMA
            val schemaResource = "/catalog-packs/banking/deposit-v${schemaRef.version}.schema.json"
            val schema = requireNotNull(javaClass.getResourceAsStream(schemaResource)) {
                "deposit schema resource is missing: $schemaResource"
            }.use(mapper::readTree)
            definitions.forEach { definition ->
                try {
                    definition.validate(schemaRef, schema, catalogJson, validator)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("deposit ${definition.code} in $resource: ${e.message}", e)
                }
            }
        }
    }

    data class Definition(
        val code: String,
        val name: String,
        val attributes: JsonNode,
        val prices: List<PriceComponent>,
        val effectiveDate: LocalDate,
        /** Product IR document (ADR-0352); the seeded draft can then only be published through publish-ir. */
        val behaviour: JsonNode? = null,
    ) {
        val productId: UUID
            get() = BankV1CatalogMapping.declaredProductId(code)
        val effectiveFrom: Instant
            get() = effectiveDate.atStartOfDay().toInstant(ZoneOffset.UTC)

        init {
            require(code.isNotBlank()) { "declarative deposit code must not be blank" }
            require(name.isNotBlank()) { "declarative deposit $code must have a name" }
            require(attributes.path("productType").asText() == "SAVINGS") {
                "declarative deposit $code: only savings deposits are supported"
            }
            val interest = attributes.path("interest")
            require(interest.path("rateType").asText() == "FIXED") {
                "declarative deposit $code: only fixed interest is supported"
            }
            require(interest.path("annualRate").isTextual) {
                "declarative deposit $code: interest.annualRate must be a decimal string"
            }
            val rate = BankV1CatalogMapping.parseAnnualRate(interest.path("annualRate").asText())
            requireNotNull(rate) {
                "declarative deposit $code: interest.annualRate '${interest.path(
                    "annualRate",
                ).asText()}' is not a decimal"
            }
            require(rate.signum() >= 0) { "declarative deposit $code: interest.annualRate must not be negative" }
            require(rate.toDouble().isFinite()) {
                "declarative deposit $code: interest.annualRate must fit a finite v1 rate"
            }
        }

        internal fun validate(
            schemaRef: SchemaRef,
            schema: JsonNode,
            catalogJson: CatalogJson,
            validator: JsonSchemaCatalogValidator,
        ) {
            ProductSpecification(id = productId, code = code, schemaRef = schemaRef, createdAt = effectiveFrom)
            val content = RevisionContent(
                name = LocalizedText(mapOf("en" to name)),
                attributes = catalogJson.toObject(attributes),
                prices = prices,
            )
            val result = validator.validateBundled(schemaRef, schema, content.attributes)
            if (result is SchemaValidationResult.Invalid) {
                throw IllegalArgumentException(result.violations.joinToString { it.message })
            }
            behaviour?.let(::validateBehaviour)
        }

        private fun validateBehaviour(document: JsonNode) {
            val ir = ProductIrParser.parse(document.toString())
            require(ir.productCode == code) { "behaviour productCode '${ir.productCode}' is not the deposit's code" }
            require(ir.currency == attributes.path("currency").asText()) {
                "behaviour currency ${ir.currency} contradicts the deposit's currency"
            }
            val declaredRate = BankV1CatalogMapping.parseAnnualRate(
                attributes.path("interest").path("annualRate").asText(),
            )
            require(ir.interest?.rate?.compareTo(declaredRate) == 0) {
                "behaviour interest rate ${ir.interest?.rate} contradicts interest.annualRate $declaredRate"
            }
            val declaredDayCount = attributes.path("interest").path("dayCount").asText()
            require(ir.interest?.dayCount == IR_DAY_COUNTS[declaredDayCount]) {
                "behaviour day count ${ir.interest?.dayCount} contradicts interest.dayCount $declaredDayCount"
            }
            // Billing charges the FEE price components; the IR decides the same fees. A definition whose two
            // sides differ would only surface later, as shadow divergence on a live account.
            val declaredFees = prices.filter { it.role == PriceRole.FEE }
                .map { Triple(it.code, it.value.stripTrailingZeros(), it.cadence.name) }
            val behaviourFees = ir.fees.map { Triple(it.feeCode, it.amount.stripTrailingZeros(), it.cadence.name) }
            require(
                declaredFees.size == behaviourFees.size && declaredFees.toSet() == behaviourFees.toSet(),
            ) {
                "behaviour fees $behaviourFees contradict the FEE price components $declaredFees"
            }
        }
    }

    companion object {
        /** The deposit schema's day-count spelling to the IR's: the conventions interest-service accrues with. */
        private val IR_DAY_COUNTS = mapOf(
            "ACT_365" to IrDayCount.ACT_365_FIXED,
            "ACT_360" to IrDayCount.ACT_360,
            "ACT_ACT" to IrDayCount.ACT_ACT,
            "THIRTY_360" to IrDayCount.THIRTY_360_BOND_BASIS,
        )

        internal fun parse(mapper: ObjectMapper, stream: InputStream, source: String): List<Definition> {
            val document = stream.use(mapper::readTree)
            require(document != null && document.isArray) { "deposit definitions in $source must be an array" }
            val rows = document.mapIndexed { index, node ->
                runCatching { mapper.treeToValue(node, Definition::class.java) }.getOrElse { cause ->
                    throw IllegalArgumentException(
                        "deposit definition #$index in $source is invalid: ${rootMessage(cause)}",
                        cause,
                    )
                }
            }
            val duplicates = rows.groupBy { it.code }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "duplicate declarative deposit code(s) in $source: $duplicates" }
            return rows
        }

        private fun rootMessage(error: Throwable): String? {
            var current = error
            while (current.cause != null && current.cause !== current) current = current.cause!!
            return current.message
        }
    }
}

/**
 * Loans with a product IR (ADR-0352) that [CatalogReferenceOfferingSeeder] creates as drafts. No file is
 * loaded unless `openbank.catalog.loan-definitions` names one.
 *
 * Validated in the constructor for the same reason as [DeclarativeDepositDefinitions]: the file ships in the
 * image, so a bad one stops the pod from starting instead of failing on every scheduler tick.
 */
@Startup
@ApplicationScoped
class DeclarativeLoanDefinitions(
    mapper: ObjectMapper,
    catalogJson: CatalogJson,
    validator: JsonSchemaCatalogValidator,
    @ConfigProperty(name = "openbank.catalog.loan-definitions")
    resource: Optional<String>,
) {
    val definitions: List<Definition> = resource.map { load(it, mapper, catalogJson, validator) }.orElse(emptyList())

    data class Definition(
        val code: String,
        val name: String,
        val effectiveDate: LocalDate,
        val attributes: JsonNode,
        /** Product IR document: the seeded draft can only be published through publish-ir. */
        val behaviour: JsonNode,
    ) {
        val effectiveFrom: Instant
            get() = effectiveDate.atStartOfDay().toInstant(ZoneOffset.UTC)

        /** Derived from the code, so that an interrupted seed is completed and a foreign specification is refused. */
        val specificationId: UUID
            get() = UUID.nameUUIDFromBytes("declarative-loan:$code".toByteArray(StandardCharsets.UTF_8))

        /** The identity and name the seeder will create, checked now instead of on a scheduler tick. */
        internal fun validateIdentity() {
            ProductSpecification(
                id = specificationId,
                code = code,
                schemaRef = LOAN_SCHEMA,
                createdAt = effectiveFrom,
            )
            LocalizedText(mapOf("en" to name))
        }

        /**
         * Lending takes the terms from the attributes and its shadow comparison takes the order from the IR.
         * Two sides that differ would only surface later, as divergence on a live loan.
         */
        internal fun validateBehaviour() {
            val ir = ProductIrParser.parse(behaviour.toString())
            require(ir.productCode == code) { "behaviour productCode '${ir.productCode}' is not the loan's code" }
            require(ir.currency == attributes.path("currency").asText()) {
                "behaviour currency ${ir.currency} contradicts the loan's currency"
            }
            val declared = attributes.path("allocationOrder").map(JsonNode::asText)
            val decided = ir.repayment?.allocationOrder?.map { it.name }
            require(decided == declared) { "behaviour allocation order $decided contradicts allocationOrder $declared" }
        }
    }

    companion object {
        internal val LOAN_SCHEMA = SchemaRef("org.openbank.banking.loan", 3)

        private fun load(
            resource: String,
            mapper: ObjectMapper,
            catalogJson: CatalogJson,
            validator: JsonSchemaCatalogValidator,
        ): List<Definition> {
            val schema = read(mapper, "/catalog-packs/banking/loan-v${LOAN_SCHEMA.version}.schema.json")
            val document = read(mapper, resource)
            return parse(mapper, document, resource).onEach { definition ->
                try {
                    definition.validateIdentity()
                    val attributes = catalogJson.toObject(definition.attributes)
                    val result = validator.validateBundled(LOAN_SCHEMA, schema, attributes)
                    if (result is SchemaValidationResult.Invalid) {
                        throw IllegalArgumentException(result.violations.joinToString { it.message })
                    }
                    definition.validateBehaviour()
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("loan ${definition.code} in $resource: ${e.message}", e)
                }
            }
        }

        private fun read(mapper: ObjectMapper, resource: String): JsonNode =
            requireNotNull(DeclarativeLoanDefinitions::class.java.getResourceAsStream(resource)) {
                "loan definitions resource is missing: $resource"
            }.use(mapper::readTree)

        internal fun parse(mapper: ObjectMapper, document: JsonNode, source: String): List<Definition> {
            require(document.isArray) { "loan definitions in $source must be an array" }
            val rows = document.mapIndexed { index, node ->
                runCatching { mapper.treeToValue(node, Definition::class.java) }.getOrElse { cause ->
                    throw IllegalArgumentException("loan definition #$index in $source is invalid", cause)
                }
            }
            val duplicates = rows.groupBy { it.code }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "duplicate declarative loan code(s) in $source: $duplicates" }
            return rows
        }
    }
}
