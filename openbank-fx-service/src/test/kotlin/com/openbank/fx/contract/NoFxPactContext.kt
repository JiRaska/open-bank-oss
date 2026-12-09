// SPDX-License-Identifier: Apache-2.0
package com.openbank.fx.contract

import au.com.dius.pact.provider.junit5.PactVerificationContext
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver

/** Supplies the nullable Pact context used by @BeforeEach without treating negative auth tests as pact templates. */
class NoFxPactContext : ParameterResolver {
    override fun supportsParameter(parameter: ParameterContext, context: ExtensionContext): Boolean =
        parameter.parameter.type == PactVerificationContext::class.java

    override fun resolveParameter(parameter: ParameterContext, context: ExtensionContext): Any? = null
}
