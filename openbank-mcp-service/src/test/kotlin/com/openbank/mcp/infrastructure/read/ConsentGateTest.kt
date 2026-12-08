// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.read

import com.openbank.mcp.application.port.out.ConsentContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

/** Pins the account-scope semantics of the consent-service /validate response. */
class ConsentGateTest {

    private val ctx = ConsentContext(
        agentId = "agent:mcp-tpp-42",
        consentId = UUID.randomUUID().toString(),
        grantedAccounts = emptyList(),
    )

    // consent-service's contract: a consent without an explicit account list covers NO account
    // (`Consent.coversAccount`), so a valid answer that omits the list must not let a named account
    // through (#16877 — this test previously asserted the fail-open behaviour).
    @Test
    fun `a valid consent with null grantedAccounts refuses the named account`() {
        val gate = ConsentGate(FakeConsentValidateClient(valid = true, grantedAccounts = null))

        assertThatThrownBy { gate.validate(ctx, ConsentScopes.ACCOUNTS_READ, "CZ01") }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageNotContaining("CZ01")
    }

    @Test
    fun `a valid consent with an empty grantedAccounts list refuses the named account`() {
        val gate = ConsentGate(FakeConsentValidateClient(valid = true, grantedAccounts = emptyList()))

        assertThatThrownBy { gate.validate(ctx, ConsentScopes.ACCOUNTS_READ, "CZ01") }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageNotContaining("CZ01")
    }

    @Test
    fun `a requested account outside the granted list is refused`() {
        val gate = ConsentGate(FakeConsentValidateClient(valid = true, grantedAccounts = listOf("CZ02")))

        assertThatThrownBy { gate.validate(ctx, ConsentScopes.ACCOUNTS_READ, "CZ01") }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a requested account inside the granted list is allowed`() {
        val gate = ConsentGate(FakeConsentValidateClient(valid = true, grantedAccounts = listOf("CZ01")))

        assertThat(gate.validate(ctx, ConsentScopes.ACCOUNTS_READ, "CZ01").valid).isTrue()
    }

    @Test
    fun `no account requested needs no grantedAccounts`() {
        val gate = ConsentGate(FakeConsentValidateClient(valid = true, grantedAccounts = null))

        assertThat(gate.validate(ctx, ConsentScopes.ACCOUNTS_READ, null).valid).isTrue()
    }
}
