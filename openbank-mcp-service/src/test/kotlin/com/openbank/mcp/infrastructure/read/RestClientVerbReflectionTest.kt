// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.read

import jakarta.ws.rs.HttpMethod
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * AUTHORITATIVE control for ADR-0383 D6 (the source gate `mcp-customer-channel-propose-only` is only
 * a fast pre-check). Bytecode truth (#18024 review): load
 * every compiled `@RegisterRestClient` interface in this service and ask the JVM which HTTP method
 * each abstract method resolves to — through ANY annotation meta-annotated with `@HttpMethod`, so a
 * renamed, aliased or locally declared verb is seen for what it is. Only GET is allowed, except the
 * same allow-listed POSTs the gate documents.
 */
class RestClientVerbReflectionTest {

    @Test
    fun `every rest client method resolves to exactly one verb, GET unless allow-listed`() {
        val clients = restClients()
        assertThat(clients).`as`("scan found the clients").hasSizeGreaterThanOrEqualTo(MIN_CLIENTS)

        // Class.getMethods on an interface includes every method inherited from its superinterfaces,
        // so a write declared on a supertype (e.g. a generated API) is seen here too.
        assertThat(clients.flatMap { c -> c.methods.filter { it.declaringClass != c } })
            .`as`("inherited methods are walked").isNotEmpty

        val violations = clients.flatMap { client ->
            client.methods.filter { Modifier.isAbstract(it.modifiers) }.mapNotNull { method ->
                val verbs = method.annotations.mapNotNull {
                    it.annotationClass.java.getAnnotation(HttpMethod::class.java)?.value
                }
                val key = "${client.simpleName}.${method.name}"
                when {
                    verbs.size != 1 -> "$key resolves to $verbs"
                    verbs.single() == HttpMethod.GET -> null
                    key in ALLOWED_WRITES && verbs.single() == HttpMethod.POST -> null
                    "$key ${verbs.single()}" in INHERITED_BASELINE -> null
                    else -> "$key resolves to ${verbs.single()}"
                }
            }
        }

        assertThat(violations).isEmpty()

        // Ratchet: a baselined inherited write that no longer exists must be deleted from the list.
        val present = clients.flatMap { c ->
            c.methods.flatMap { m ->
                m.annotations.mapNotNull { it.annotationClass.java.getAnnotation(HttpMethod::class.java)?.value }
                    .map { "${c.simpleName}.${m.name} $it" }
            }
        }.toSet()
        assertThat(INHERITED_BASELINE - present).`as`("stale INHERITED_BASELINE entries").isEmpty()
    }

    private fun restClients(): List<Class<*>> {
        val loader = javaClass.classLoader
        return loader.getResources(ROOT).toList().filter { it.protocol == "file" }.flatMap { url ->
            val base = File(url.toURI())
            base.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && '$' !in it.name }.map { f ->
                val name = ROOT.replace('/', '.') + "." +
                    f.relativeTo(base).path.removeSuffix(".class").replace(File.separatorChar, '.')
                Class.forName(name, false, loader)
            }.toList()
        }.filter { it.isInterface && it.isAnnotationPresent(RegisterRestClient::class.java) }.distinct()
    }

    private companion object {
        /**
         * Mirrors INHERITED_BASELINE in the source gate: writes AccountServiceClient inherits from the
         * generated AccountsApi and MCP never calls. #17983 narrows the client to a read-only API and
         * must empty this list (the ratchet above fails until it does).
         */
        val INHERITED_BASELINE = setOf(
            "AccountServiceClient.addCurrencyPocket POST",
            "AccountServiceClient.cancelSavingsWithdrawalProposal DELETE",
            "AccountServiceClient.clearSavingsGoal DELETE",
            "AccountServiceClient.closeAccount POST",
            "AccountServiceClient.closeCurrencyPocket DELETE",
            "AccountServiceClient.decideApproval PATCH",
            "AccountServiceClient.decideSavingsWithdrawalProposal POST",
            "AccountServiceClient.freezeAccount POST",
            "AccountServiceClient.grantAccountAuthorization POST",
            "AccountServiceClient.openAccount POST",
            "AccountServiceClient.proposeSavingsWithdrawal POST",
            "AccountServiceClient.renameAccount PATCH",
            "AccountServiceClient.revokeAccountAuthorization DELETE",
            "AccountServiceClient.unfreezeAccount POST",
            "AccountServiceClient.updateSavingsGoal PUT",
            "AccountServiceClient.verifyAccountOwnership POST",
        )

        const val ROOT = "com/openbank/mcp"
        const val MIN_CLIENTS = 10

        /** Mirrors ALLOWLIST in .github/scripts/check-mcp-customer-channel-propose-only.py. */
        val ALLOWED_WRITES = setOf(
            "ConsentValidateClient.validate",
            "DelegationGrantClient.resolve",
            "McpBoundBalanceIssuer.issue",
            "CustomerTokenEndpointClient.exchange",
            "PaymentProposalStoreClient.create",
            "PaymentProposalStoreClient.createHosted",
        )
    }
}
