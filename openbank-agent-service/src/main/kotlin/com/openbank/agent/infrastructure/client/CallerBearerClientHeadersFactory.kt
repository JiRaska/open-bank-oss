// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.client

import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.MultivaluedHashMap
import jakarta.ws.rs.core.MultivaluedMap
import org.eclipse.microprofile.rest.client.ext.ClientHeadersFactory

@ApplicationScoped
class CallerBearerClientHeadersFactory : ClientHeadersFactory {
    override fun update(
        incoming: MultivaluedMap<String, String>,
        outgoing: MultivaluedMap<String, String>,
    ): MultivaluedMap<String, String> {
        val merged = MultivaluedHashMap<String, String>()
        outgoing.forEach { (key, value) -> if (!key.equals(AUTHORIZATION, true)) merged[key] = value }
        incoming.entries.firstOrNull { it.key.equals(AUTHORIZATION, true) }?.value?.firstOrNull()
            ?.let { merged.putSingle(AUTHORIZATION, it) }
        return merged
    }
    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
