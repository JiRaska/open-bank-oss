// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.customer

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.authz.Principal
import com.openbank.mcp.application.McpInputBounds
import com.openbank.mcp.application.McpPiiMasker
import com.openbank.mcp.application.McpToolResultSanitiser
import com.openbank.mcp.application.McpUntrustedData
import com.openbank.mcp.application.protocol.ToolCallResult
import com.openbank.mcp.application.protocol.ToolContent
import com.openbank.mcp.application.protocol.ToolDefinition
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * The customer channel's tool surface (ADR-0383 D3/D4/D6): reads and one PROPOSAL, each
 * offered only while one of the caller's active `MCP_CLIENT` grants carries the delegation
 * capability it needs, and each call checked against the grant of the ONE account it names.
 * `propose_payment` writes only a PENDING proposal to delegation-service's store
 * ([CustomerPaymentProposer]); it can neither approve nor execute, and moves no money.
 *
 * Order on a call, cheapest refusal first: unknown tool → argument shape → is this account in a
 * grant that carries this tool's capability → mcp-service's PDP → exchange the customer's token for a 60-second token
 * scoped to that one downstream service and read scope → read. No step falls back to a staff or
 * service credential; a failed exchange is a refusal.
 *
 * Downstream read results go through [McpPiiMasker] and [McpToolResultSanitiser] before wrapping.
 * Account discovery and payment receipts are separate projections assembled by the bank.
 */
@ApplicationScoped
class CustomerReadTools @Inject constructor(
    private val pdp: PolicyDecisionPoint,
    private val exchange: CustomerTokenExchange,
    private val downstream: CustomerDownstream,
    private val masker: McpPiiMasker,
    private val mapper: ObjectMapper,
    private val proposer: CustomerPaymentProposer,
    private val boundBalance: McpBoundBalanceReader?,
    @ConfigProperty(name = "mcp.customer.connection-binding.propose-enabled", defaultValue = "false")
    private val boundProposalEnabled: Boolean,
    private val proposalStatus: HostedPaymentProposalStatusReader? = null,
) {
    /**
     * The authenticated caller, as admission verified it. [grantKey] is the verified grant triple
     * (required to propose — the store finds the grant from it) and [sessionId] the token's session,
     * both part of the proposal's derived Idempotency-Key.
     */
    data class Caller(
        val subject: String,
        val rawToken: String,
        val clientId: String,
        val grantKey: GrantKey? = null,
        val sessionId: String? = null,
        val resourceProof: String? = null,
    ) {
        override fun toString(): String = "CustomerReadCaller[redacted]"
    }

    sealed interface Outcome {
        /** [grantId] is the grant the call ran under; null for `list_accounts` (it reads no account). */
        data class Allowed(val result: ToolCallResult, val capability: String, val grantId: UUID?) : Outcome

        /** [invalidateGrant]: the caller drops the cached grant (the read failed after the grant was used). */
        data class Refused(
            val reason: String,
            val capability: String?,
            val unavailable: Boolean = false,
            val invalidateGrant: Boolean = false,
            /** Fixed, safe text for the client; null means the generic refusal text. */
            val message: String? = null,
        ) : Outcome

        /** The downstream refused the exchanged token: the grant may have changed. Caller invalidates. */
        data class DownstreamRejected(val reason: String, val capability: String) : Outcome
    }

    /** [action] is the PDP action (McpToolRegistry's capability name); [capability] the delegation one. */
    private class Tool(val definition: ToolDefinition, val capability: String, val action: String)

    private val tools: Map<String, Tool> = listOf(
        Tool(
            ToolDefinition(
                name = LIST_ACCOUNTS,
                description = "List shared accounts with account details where permitted. " +
                    "Call this before reading a balance or selecting accounts for a transfer.",
                inputSchema = schema(emptyMap(), emptyList()),
                service = "openbank-delegation-service",
            ),
            CustomerCapabilities.VIEW_DETAILS,
            "query.account.readonly",
        ),
        Tool(
            ToolDefinition(
                name = GET_BALANCE,
                description = "Get the balance for an account ID returned by list_accounts.",
                inputSchema = schema(mapOf(ACCOUNT_ID to uuidProp()), listOf(ACCOUNT_ID)),
                service = "openbank-balance-service",
            ),
            CustomerCapabilities.READ_BALANCES,
            "query.balance.readonly",
        ),
        Tool(
            ToolDefinition(
                name = LIST_TRANSACTIONS,
                description = "List recent transactions of an account you have shared for transaction reading.",
                inputSchema = schema(
                    mapOf(
                        ACCOUNT_ID to uuidProp(),
                        "limit" to mapOf(
                            "type" to "integer",
                            "minimum" to 1,
                            "maximum" to McpInputBounds.MAX_TX_LIMIT,
                        ),
                    ),
                    listOf(ACCOUNT_ID),
                ),
                service = "openbank-transaction-service",
            ),
            CustomerCapabilities.READ_TRANSACTIONS,
            "query.transaction.readonly",
        ),
        Tool(
            ToolDefinition(
                name = PROPOSE_PAYMENT,
                description = "Propose a payment from an account you have shared for payment proposals. " +
                    "This only records a proposal: nothing is paid until you review and approve it in the " +
                    "bank app with strong customer authentication. Reuse the same clientRequestId to retry.",
                inputSchema = proposeSchema(),
                service = "openbank-delegation-service",
            ),
            CustomerCapabilities.PROPOSE_PAYMENT,
            PROPOSE_ACTION,
        ),
        Tool(
            ToolDefinition(
                name = GET_PAYMENT_PROPOSAL_STATUS,
                description = "Read the bank's status for a proposal created by this OpenBank connection. " +
                    "Use the proposalId returned by propose_payment. For PENDING, direct the customer to " +
                    "Payment proposals from assistants in the OpenBank app. EXECUTED means execution was " +
                    "recorded by the bank and does not confirm settlement or receipt by the beneficiary.",
                inputSchema = schema(
                    mapOf(PROPOSAL_ID to uuidProp("proposalId from propose_payment")),
                    listOf(PROPOSAL_ID),
                ),
                service = "openbank-delegation-service",
            ),
            CustomerCapabilities.PROPOSE_PAYMENT,
            "query.payment_proposal.readonly",
        ),
    ).associateBy { it.definition.name }

    /** Tools whose capability at least one active grant carries. No grant ⇒ no tools. */
    fun list(
        grants: List<CustomerGrant>,
        connectionBound: Boolean = false,
        hosted: Boolean = false,
    ): List<ToolDefinition> {
        val balanceDiscoveryEnabled = connectionBound && boundBalance?.enabled == true
        return tools.values.filter { tool ->
            val name = tool.definition.name
            val granted = grants.any { grant ->
                val balanceSelector = name == LIST_ACCOUNTS && grant.balanceSelector(balanceDiscoveryEnabled)
                grant.allows(tool.capability) || balanceSelector
            }
            toolAvailable(name, connectionBound, hosted) && granted
        }.map { it.definition }
    }

    val totalTools: Int get() = tools.size

    fun capabilityOf(tool: String): String? = tools[tool]?.capability

    fun call(tool: String, arguments: JsonNode, caller: Caller, grants: List<CustomerGrant>): Outcome {
        val spec = tools[tool] ?: return Outcome.Refused("tool not available on the customer channel", null)
        val capability = spec.capability
        val connectionBound = caller.grantKey?.connectionId != null
        val hosted = connectionBound && caller.grantKey.keyThumbprint == null
        if (!toolAvailable(tool, connectionBound, hosted)) {
            return Outcome.Refused("tool not available for an MCP connection", capability)
        }
        if (tool == LIST_ACCOUNTS) return listAccounts(spec, caller, grants, connectionBound, hosted)
        if (tool == PROPOSE_PAYMENT) return propose(spec, arguments, caller, grants)
        if (tool == GET_PAYMENT_PROPOSAL_STATUS) {
            return readProposalStatus(
                arguments,
                grants,
                requireNotNull(caller.grantKey),
                requireNotNull(proposalStatus)::get,
                authorize = { policy(spec, caller, setOf(capability)) },
                project = { status ->
                    render(
                        mapper.createObjectNode()
                            .put(PROPOSAL_ID, status.proposalId.toString())
                            .put("status", status.status)
                            .put("expiresAt", status.expiresAt.toString()),
                    )
                },
            )
        }
        val read = readOf(tool, arguments) ?: return Outcome.Refused("invalid arguments", capability)
        val grant = grants.firstOrNull { it.accountId == read.accountId && it.allows(capability) }
            ?: return Outcome.Refused("account is not shared with this client for $capability", capability)
        policy(spec, caller, grant.capabilities)?.let { return it }
        return exchangeAndRead(read, caller, capability, grant)
    }

    private fun listAccounts(
        spec: Tool,
        caller: Caller,
        grants: List<CustomerGrant>,
        connectionBound: Boolean,
        hosted: Boolean,
    ): Outcome {
        val detailed = grants.filter { it.allows(spec.capability) }
        // Connect V2 creates one grant per selected account, with all of its approved capabilities.
        val detailedIds = detailed.mapTo(mutableSetOf()) { it.accountId }
        val balanceDiscoveryEnabled = connectionBound && boundBalance?.enabled == true
        val balanceOnly = grants.filter { it.accountId !in detailedIds && it.balanceSelector(balanceDiscoveryEnabled) }
        if (detailed.isEmpty() && balanceOnly.isEmpty()) {
            return Outcome.Refused("no active grant carries ${spec.capability}", spec.capability)
        }
        if (detailed.isNotEmpty()) {
            policy(spec, caller, detailed.flatMap { it.capabilities }.toSet())?.let { return it }
        }
        if (balanceOnly.isNotEmpty()) {
            val balance = tools.getValue(GET_BALANCE)
            policy(balance, caller, setOf(balance.capability), BALANCE_ACCOUNT_DISCOVERY)?.let { return it }
        }
        val capability = if (detailed.isEmpty()) CustomerCapabilities.READ_BALANCES else spec.capability
        val accounts = accountSelectors(mapper, detailed, balanceOnly) { grant ->
            list(listOf(grant), connectionBound, hosted).map { it.name }
        }
        // Discovery serializes only the consented selector fields constructed above, and like every
        // other customer result it passes the masker: the own IBAN leaves as its last four characters
        // and the BBAN not at all. No tool takes the own IBAN as input (accounts are named by
        // accountId), so the model never needs it (#17983 review).
        return Outcome.Allowed(render(accounts), capability, null)
    }

    private fun toolAvailable(tool: String, connectionBound: Boolean, hosted: Boolean): Boolean {
        if (tool == GET_PAYMENT_PROPOSAL_STATUS) return hosted && boundProposalEnabled && proposalStatus != null
        if (!connectionBound) return true
        return when (tool) {
            LIST_ACCOUNTS -> true
            GET_BALANCE -> boundBalance?.enabled == true
            PROPOSE_PAYMENT -> boundProposalEnabled
            else -> false
        }
    }

    /**
     * ADR-0383 D6, cheapest refusal first: argument validation → a grant over the DEBTOR account
     * carrying the propose capability → the PDP (`propose.payment`) → the store. No token is
     * exchanged: the store is called on mcp-service's own service-account, the one identity it
     * admits to create, with the verified binding so the store finds the grant itself.
     */
    @Suppress("ReturnCount")
    private fun propose(spec: Tool, arguments: JsonNode, caller: Caller, grants: List<CustomerGrant>): Outcome {
        val capability = spec.capability
        val instruction = try {
            CustomerPaymentProposer.parse(arguments)
        } catch (e: IllegalArgumentException) {
            val detail = e.message ?: "invalid arguments"
            return Outcome.Refused("invalid arguments: $detail", capability, message = "Invalid arguments: $detail")
        }
        val key = caller.grantKey
            ?: return Outcome.Refused("no verified grant key for a proposal", capability, unavailable = true)
        // A hosted connection is the durable grant boundary across bank-session refreshes.
        val hosted = key.keyThumbprint == null
        val session = caller.sessionId
        if (hosted && key.connectionId == null) return Outcome.Refused("no hosted connection", capability)
        if (!hosted && session == null) return Outcome.Refused("no session (sid) on the customer token", capability)
        val grant = grants.firstOrNull { it.accountId == instruction.debtorAccountId && it.allows(capability) }
            ?: return Outcome.Refused("account is not shared with this client for $capability", capability)
        policy(spec, caller, grant.capabilities)?.let { return it }
        val result = if (hosted) {
            proposer.proposeHosted(instruction, key)
        } else {
            proposer.propose(instruction, key, session)
        }
        return when (result) {
            is CustomerPaymentProposer.Result.Proposed -> Outcome.Allowed(
                mapper.wrapResult(masker.mask(result.body)),
                capability,
                grant.grantId,
            )

            is CustomerPaymentProposer.Result.Refused -> Outcome.Refused(
                result.reason,
                capability,
                unavailable = result.unavailable,
                invalidateGrant = result.invalidateGrant,
                message = result.message,
            )
        }
    }

    /**
     * ADR-0383 D4.1: mcp-service's own PDP, consulted for every customer call AFTER the grant check
     * and BEFORE any token is exchanged. The principal is the customer (HUMAN, not a service
     * account, no roles) on channel `mcp-customer`; `grantedCapabilities` are the server-resolved
     * capabilities of the grant in question. `mcp_rest_ext.rego` admits only the read tools under
     * their own action and capability and vetoes everything else on this channel. A deny or a PDP
     * error is a refusal. Returns null when allowed.
     */
    @Suppress("TooGenericExceptionCaught") // a PDP transport error of any type must fail closed
    private fun policy(
        tool: Tool,
        caller: Caller,
        granted: Set<String>,
        policyTool: String = tool.definition.name,
    ): Outcome? {
        val query = AuthzQuery(
            principal = Principal(id = caller.subject, type = HUMAN, roles = emptyList(), serviceAccount = false),
            action = tool.action,
            attributes = mapOf(
                "channel" to CustomerChannelAdmission.PDP_CHANNEL,
                "client" to caller.clientId,
                "tool" to policyTool,
                "grantedCapabilities" to granted.sorted(),
            ),
        )
        val decision = try {
            runBlocking { pdp.allow(query) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.Refused("pdp unavailable: ${e.javaClass.simpleName}", tool.capability, unavailable = true)
        }
        return if (decision.allow) {
            null
        } else {
            Outcome.Refused(
                "denied by policy: ${decision.reason ?: "no matching allow rule"}",
                tool.capability,
            )
        }
    }

    private class Read(val tool: String, val accountId: UUID, val limit: Int)

    private fun readOf(tool: String, arguments: JsonNode): Read? {
        val accountId = accountIdOf(arguments) ?: return null
        val limit = if (tool == LIST_TRANSACTIONS) {
            runCatching { McpInputBounds.transactionLimit(arguments.path("limit")) }.getOrNull() ?: return null
        } else {
            0
        }
        return Read(tool, accountId, limit)
    }

    @Suppress("TooGenericExceptionCaught") // every downstream failure must become one audited refusal
    private fun exchangeAndRead(read: Read, caller: Caller, capability: String, grant: CustomerGrant): Outcome {
        val balance = read.tool == GET_BALANCE
        val audience = if (balance) DownstreamAudience.BALANCE else DownstreamAudience.TRANSACTION
        val bound = if (balance) boundBalance?.takeIf { it.enabled } else null
        val token = try {
            if (bound == null) exchange.exchange(caller.rawToken, caller.subject, audience) else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: TokenExchangeRefused) {
            return Outcome.Refused(e.message ?: "token exchange refused", capability, unavailable = true)
        } catch (e: Exception) {
            return Outcome.Refused("token exchange failed: ${e.javaClass.simpleName}", capability, unavailable = true)
        }
        val body = try {
            bound?.read(caller, grant) ?: downstream.readLegacy(
                audience,
                requireNotNull(token),
                read.accountId,
                read.limit,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: DownstreamRefused) {
            return Outcome.DownstreamRejected(e.message ?: "downstream refused", capability)
        } catch (e: Exception) {
            // A 5xx, a timeout or a malformed body: refused, audited by the caller, and the cached
            // grant dropped so the next call re-resolves it rather than retrying on a stale answer.
            return Outcome.Refused(
                "downstream read failed: ${e.javaClass.simpleName}",
                capability,
                unavailable = true,
                invalidateGrant = true,
            )
        }
        return Outcome.Allowed(render(body), capability, grant.grantId)
    }

    private fun render(result: JsonNode): ToolCallResult =
        mapper.wrapResult(McpToolResultSanitiser.sanitise(masker.mask(result)))

    companion object {
        private const val HUMAN = "HUMAN"
        private const val BALANCE_ACCOUNT_DISCOVERY = "list_balance_accounts"
        const val LIST_ACCOUNTS = "list_accounts"
        const val GET_BALANCE = "get_balance"
        const val LIST_TRANSACTIONS = "list_transactions"
        const val PROPOSE_PAYMENT = "propose_payment"
        const val GET_PAYMENT_PROPOSAL_STATUS = "get_payment_proposal_status"

        /** The staff registry's action name for the same tool (`McpToolRegistry`), on this channel too. */
        const val PROPOSE_ACTION = "propose.payment"

        const val UUID_PATTERN = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    }
}

private fun uuidProp(description: String = "accountId from list_accounts") = mapOf(
    "type" to "string",
    "pattern" to CustomerReadTools.UUID_PATTERN,
    "description" to description,
)

private const val ACCOUNT_ID = "accountId"
private const val PROPOSAL_ID = "proposalId"
private val PROPOSAL_STATES = setOf("PENDING", "APPROVED", "EXECUTED", "REJECTED", "EXPIRED", "EXECUTION_FAILED")

@Suppress("TooGenericExceptionCaught", "ReturnCount") // transport failures must not be reported as bank states
private fun readProposalStatus(
    arguments: JsonNode,
    grants: List<CustomerGrant>,
    key: GrantKey,
    getStatus: (UUID, GrantKey) -> McpProposalStatus,
    authorize: () -> CustomerReadTools.Outcome?,
    project: (McpProposalStatus) -> ToolCallResult,
): CustomerReadTools.Outcome {
    val capability = CustomerCapabilities.PROPOSE_PAYMENT
    val proposalId = arguments.get(PROPOSAL_ID)?.textValue()?.takeIf {
        arguments.isObject && arguments.size() == 1 && ACCOUNT_UUID_SHAPE.matches(it)
    }?.let(UUID::fromString) ?: return CustomerReadTools.Outcome.Refused("invalid proposalId", capability)
    if (grants.none { it.allows(capability) }) {
        return CustomerReadTools.Outcome.Refused("no active proposal grant", capability)
    }
    authorize()?.let { return it }
    val status = try {
        getStatus(proposalId, key)
    } catch (e: CancellationException) {
        throw e
    } catch (e: WebApplicationException) {
        val responseStatus = e.response?.status
        if (responseStatus == Response.Status.NOT_FOUND.statusCode) {
            return CustomerReadTools.Outcome.Refused("proposal not available to this connection", capability)
        }
        return CustomerReadTools.Outcome.Refused(
            "proposal status unavailable: HTTP $responseStatus",
            capability,
            unavailable = true,
        )
    } catch (e: Exception) {
        return CustomerReadTools.Outcome.Refused(
            "proposal status unavailable: ${e.javaClass.simpleName}",
            capability,
            unavailable = true,
        )
    }
    if (status.proposalId != proposalId || status.status !in PROPOSAL_STATES) {
        return CustomerReadTools.Outcome.Refused("invalid bank proposal status", capability, unavailable = true)
    }
    return CustomerReadTools.Outcome.Allowed(project(status), capability, null)
}

private val ACCOUNT_UUID_SHAPE = Regex(CustomerReadTools.UUID_PATTERN)

private fun ObjectMapper.wrapResult(result: JsonNode): ToolCallResult {
    val text = McpUntrustedData.wrap(writeValueAsString(result))
    return ToolCallResult(listOf(ToolContent(text = text)))
}

private fun accountSelectors(
    mapper: ObjectMapper,
    detailed: List<CustomerGrant>,
    balanceOnly: List<CustomerGrant>,
    availableTools: (CustomerGrant) -> List<String>,
): JsonNode {
    val root = mapper.createObjectNode()
    val accounts = root.putArray("accounts")
    detailed.forEach { grant ->
        val account = accounts.addObject().put(ACCOUNT_ID, grant.accountId.toString())
        grant.accountType?.let { account.put("accountType", it) }
        grant.iban?.let { account.put("iban", it) }
        grant.bban?.let { account.put("bban", it) }
        val names = account.putArray("tools")
        availableTools(grant).filterNot { it == CustomerReadTools.LIST_ACCOUNTS }.forEach(names::add)
    }
    balanceOnly.distinctBy { it.accountId }.forEach { grant ->
        accounts.addObject().put(ACCOUNT_ID, grant.accountId.toString())
            .putArray("tools").add(CustomerReadTools.GET_BALANCE)
    }
    return root
}

private fun CustomerGrant.balanceSelector(discoveryEnabled: Boolean): Boolean =
    discoveryEnabled && allows(CustomerCapabilities.READ_BALANCES)

private fun accountIdOf(arguments: JsonNode): UUID? = arguments.path(ACCOUNT_ID)
    .takeIf { it.isTextual && ACCOUNT_UUID_SHAPE.matches(it.asText()) }
    ?.let { UUID.fromString(it.asText()) }

internal fun proposeSchema(): Map<String, Any> = schema(
    mapOf(
        CustomerPaymentProposer.DEBTOR to uuidProp(),
        CustomerPaymentProposer.DESTINATION to (
            uuidProp() + ("description" to "Destination accountId from list_accounts for own-account transfers")
            ),
        CustomerPaymentProposer.IBAN to mapOf(
            "type" to "string",
            "pattern" to McpInputBounds.IBAN_PATTERN,
            "description" to "Creditor IBAN, uppercase, no spaces",
        ),
        CustomerPaymentProposer.NAME to mapOf(
            "type" to "string",
            "minLength" to 1,
            "maxLength" to CustomerPaymentProposer.MAX_NAME,
        ),
        CustomerPaymentProposer.AMOUNT to mapOf(
            "type" to "string",
            "pattern" to "^(0|[1-9][0-9]{0,6})(\\.[0-9]{1,2})?$",
            "description" to "Plain decimal, at most two decimals, e.g. 12.50",
        ),
        CustomerPaymentProposer.CURRENCY to mapOf("type" to "string", "enum" to listOf("CZK", "EUR")),
        CustomerPaymentProposer.REFERENCE to mapOf(
            "type" to "string",
            "minLength" to 1,
            "maxLength" to CustomerPaymentProposer.MAX_REFERENCE,
        ),
        CustomerPaymentProposer.REQUEST_ID to mapOf(
            "type" to "string",
            "pattern" to "^[A-Za-z0-9._-]{8,64}$",
            "description" to "Your id for this proposal; reuse it on a retry",
        ),
    ),
    listOf(
        CustomerPaymentProposer.DEBTOR,
        CustomerPaymentProposer.AMOUNT,
        CustomerPaymentProposer.CURRENCY,
        CustomerPaymentProposer.REQUEST_ID,
    ),
) + mapOf(
    "additionalProperties" to false,
    "oneOf" to listOf(
        mapOf("required" to listOf(CustomerPaymentProposer.DESTINATION)),
        mapOf("required" to listOf(CustomerPaymentProposer.IBAN, CustomerPaymentProposer.NAME)),
    ),
)

private fun schema(props: Map<String, Any>, required: List<String>): Map<String, Any> = buildMap {
    put("type", "object")
    put("properties", props)
    if (required.isNotEmpty()) put("required", required)
}

private fun CustomerDownstream.readLegacy(
    audience: DownstreamAudience,
    token: String,
    accountId: UUID,
    limit: Int,
): JsonNode = when (audience) {
    DownstreamAudience.BALANCE -> balances(token, accountId)
    DownstreamAudience.TRANSACTION -> transactions(token, accountId, limit)
}
