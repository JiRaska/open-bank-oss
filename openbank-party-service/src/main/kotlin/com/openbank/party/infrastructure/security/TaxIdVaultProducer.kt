// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.security

import com.openbank.libs.security.CachingOpenBaoTokenSource
import com.openbank.libs.security.FieldProtectionException
import com.openbank.libs.security.FieldProtector
import com.openbank.libs.security.OpenBaoKubernetesLogin
import com.openbank.libs.security.OpenBaoTransitFieldProtector
import com.openbank.libs.security.OpenBaoTransport
import com.openbank.party.application.port.out.TaxIdMetricsPort
import com.openbank.party.application.port.out.TaxIdVault
import com.openbank.party.application.usecase.TaxIdProtection
import com.openbank.party.domain.model.TaxIdStorageMode
import io.quarkus.runtime.Startup
import jakarta.enterprise.inject.Produces
import jakarta.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.net.URI
import java.nio.file.Path
import java.util.Optional
import java.util.UUID

/** [TaxIdVault] over the shared [FieldProtector] (ADR-0320 P3). The protector blocks, so calls leave the event loop. */
class FieldProtectorTaxIdVault(private val protector: FieldProtector?) : TaxIdVault {

    override val available: Boolean = protector != null

    override suspend fun seal(partyId: UUID, taxId: String): String = withContext(Dispatchers.IO) {
        configured().encrypt(taxId.toByteArray(Charsets.UTF_8), aad(partyId))
    }

    override suspend fun open(partyId: UUID, ciphertext: String): String = withContext(Dispatchers.IO) {
        configured().decrypt(ciphertext, aad(partyId)).toString(Charsets.UTF_8)
    }

    override fun index(normalized: String): String? = protector?.tokenize(normalized, INDEX_DOMAIN)

    private fun configured() =
        protector ?: throw FieldProtectionException("no key service is configured for the tax id")

    private fun aad(partyId: UUID) = "party:$partyId:tax_id".toByteArray(Charsets.UTF_8)

    private companion object {
        /** Separates these tokens from any other field's; changing it orphans every stored index. */
        const val INDEX_DOMAIN = "party.tax_id"
    }
}

/**
 * Wires the tax id key. After `V35` this image starts only in mode `encrypted`, so a pod cannot write
 * the plaintext that the contract migration just removed. Encrypted mode needs the key service and
 * the index pepper. The mode is checked at startup, so a pod that could refill plaintext does not
 * take traffic.
 */
class TaxIdVaultProducer(
    @ConfigProperty(name = "openbank.party.tax-id.storage-mode", defaultValue = "encrypted")
    mode: String,
    @ConfigProperty(name = "openbank.party.tax-id.openbao.address")
    private val address: Optional<String>,
    @ConfigProperty(name = "openbank.party.tax-id.openbao.ca-file")
    private val caFile: Optional<String>,
    @ConfigProperty(name = "openbank.party.tax-id.openbao.key", defaultValue = "party-tax-id")
    private val key: String,
    @ConfigProperty(name = "openbank.party.tax-id.openbao.role", defaultValue = "party-tax-id")
    private val role: String,
    @ConfigProperty(name = "openbank.party.tax-id.index-pepper")
    private val indexPepper: Optional<String>,
) {
    private val log = Logger.getLogger(TaxIdVaultProducer::class.java)
    private val storageMode = TaxIdStorageMode.valueOf(mode.trim().uppercase())

    @Produces
    @Singleton
    fun vault(): TaxIdVault {
        val openBao = address.filter { it.isNotBlank() }.orElse(null)
        val pepper = indexPepper.filter { it.length >= MIN_PEPPER_LENGTH }.orElse(null)
        if (openBao != null && pepper == null) {
            check(storageMode == TaxIdStorageMode.PLAINTEXT) {
                "openbank.party.tax-id.index-pepper needs at least $MIN_PEPPER_LENGTH characters"
            }
            log.warn("No usable tax id index pepper: a tax id that is already encrypted cannot be read")
        }
        return FieldProtectorTaxIdVault(if (openBao != null && pepper != null) protector(openBao, pepper) else null)
    }

    @Produces
    @Singleton
    @Startup
    fun protection(vault: TaxIdVault, metrics: TaxIdMetricsPort): TaxIdProtection {
        check(storageMode == TaxIdStorageMode.ENCRYPTED) {
            "V35 has cleared plaintext tax ids; openbank.party.tax-id.storage-mode must be encrypted"
        }
        return TaxIdProtection(vault, storageMode, metrics)
    }

    private fun protector(openBao: String, pepper: String): FieldProtector {
        val trust = caFile.filter { it.isNotBlank() }.map { OpenBaoTransport.pemTrustSslContext(Path.of(it)) }
        val transport = OpenBaoTransport(URI.create(openBao), trust.orElse(null))
        val tokens = CachingOpenBaoTokenSource(OpenBaoKubernetesLogin(transport, role)::login)
        return OpenBaoTransitFieldProtector(transport, key, tokens, pepper.toByteArray(Charsets.UTF_8))
    }

    private companion object {
        const val MIN_PEPPER_LENGTH = 32
    }
}
