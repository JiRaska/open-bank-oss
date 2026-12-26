// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.integration

import com.openbank.psd2.infrastructure.security.TppIdentitySource
import io.quarkus.test.Mock
import io.quarkus.vertx.http.runtime.CurrentVertxRequest
import jakarta.enterprise.context.ApplicationScoped

/**
 * TEST CLASSPATH ONLY: names the TPP by a request header, so ITs about something else need no client
 * certificate. The production source is [com.openbank.psd2.infrastructure.security.QwacTppIdentitySource];
 * [TppCertificateIdentityIT] removes this bean and proves that no header names a TPP there.
 */
@Mock
@ApplicationScoped
class HeaderTppIdentitySource(private val current: CurrentVertxRequest) : TppIdentitySource {
    override fun tppId(): String? = current.current?.request()?.getHeader("X-TPP-ID")
}
