// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/** Confirmation of funds is switched off in this deployment. */
class FundsConfirmationUnavailableException : RuntimeException("Confirmation of funds is not available")

/**
 * Whether card issuers may ask for confirmation of funds here (#15016). Only the value `true` switches it on.
 * While it is off no such consent is created and no question is answered; an existing consent can still be
 * read and ended.
 */
@ApplicationScoped
class FundsConfirmationSwitch(
    @ConfigProperty(name = "openbank.psd2.funds-confirmation.enabled", defaultValue = "false")
    private val configured: String,
) {
    fun requireOn() {
        if (configured != "true") throw FundsConfirmationUnavailableException()
    }
}
