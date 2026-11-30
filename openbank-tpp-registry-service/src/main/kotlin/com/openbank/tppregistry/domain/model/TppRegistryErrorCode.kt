// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tppregistry.domain.model

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** TPP registry failures exposed through the shared typed error model (ADR-0326). */
enum class TppRegistryErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    TPP_NOT_FOUND(ErrorCategory.NOT_FOUND, "The third party provider does not exist"),
    TPP_ALREADY_EXISTS(ErrorCategory.CONFLICT, "The third party provider is already registered"),
    ;

    override val code: String get() = name
}
