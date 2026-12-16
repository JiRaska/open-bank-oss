// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.client

import com.openbank.clients.account.api.AccountsApi
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient

/**
 * REST client for `openbank-account-service`'s party-scoped account list — feeds the
 * RAMCOVA_SMLOUVA template's `{{account.iban}}`/`{{product.*}}` clause (Article 2, "the Customer
 * is provided with a payment account …"): by the time the framework agreement is signed the
 * account already exists (ADR-0162 D7 — account.created fires before the sign step), so this is
 * real on-file data, not a placeholder.
 *
 * The operations and DTOs are GENERATED from account-service's own `openapi.yaml`
 * (`openbank-client-account`, ADR-0319, #13169); this interface only attaches what is specific to
 * this consumer: the `account-service-api` config key, [SyntheticTaintClientFilter], and the
 * NAMED oidc-client `m2m` (#10486 batch 5: the account lookup (account.list) is minted by
 * Keycloak client `openbank-document`, ROLE_API only — never the shared `openbank-services`
 * default client). The raw `Response` must not reach callers: `com.openbank.clients.account.
 * AccountClient` classifies the answers — see its KDoc.
 */
@RegisterRestClient(configKey = "account-service-api")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
interface AccountServiceClient : AccountsApi
