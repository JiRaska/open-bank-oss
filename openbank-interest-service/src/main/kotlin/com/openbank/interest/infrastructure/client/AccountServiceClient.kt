// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import com.openbank.clients.account.api.AccountsApi
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient

/**
 * REST client for `openbank-account-service`, used by the daily accrual run to discover accounts
 * and read balances.
 *
 * The operations and DTOs are GENERATED from account-service's own `openapi.yaml`
 * (`openbank-client-account`, ADR-0319, #13169); this interface only attaches what is specific to
 * this consumer: the config key, the synthetic-taint filter and the NAMED oidc-client `ledger`
 * (#10486 batch 5: the accrual run's account reads are minted by Keycloak client
 * `openbank-interest`, ROLE_API only — the same identity its ledger and transaction legs already
 * use — never the shared `openbank-services` default client). The raw Response must not reach
 * callers: `AccountClient` classifies the answers — see its KDoc.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("ledger")
interface AccountServiceClient : AccountsApi
