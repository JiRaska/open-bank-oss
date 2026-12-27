// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.swift.infrastructure.persistence.repository

import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/** Whether a rejected customer payment gets a notice row (#15724). */
@ApplicationScoped
class CustomerNoticeSwitch(
    @ConfigProperty(name = "openbank.swift.customer-notice.enabled", defaultValue = "false")
    val enabled: Boolean,
)
