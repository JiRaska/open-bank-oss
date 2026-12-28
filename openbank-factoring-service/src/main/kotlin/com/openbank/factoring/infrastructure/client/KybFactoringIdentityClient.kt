// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.port.out.VerifiedCompany
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.ServiceUnavailableException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

@RegisterRestClient(configKey = "kyb-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/kyb/factoring-identities")
@Produces(MediaType.APPLICATION_JSON)
interface KybFactoringIdentityClient {
    @GET
    @Path("/{partyId}")
    fun current(@PathParam("partyId") partyId: UUID): VerifiedCompany?
}

@ApplicationScoped
class KybFactoringIdentityDirectory @Inject constructor(
    @RestClient private val client: KybFactoringIdentityClient,
) : VerifiedCompanyDirectory {
    override fun resolve(partyId: UUID): VerifiedCompany? = try {
        val link = checkNotNull(client.current(partyId))
        check(link.partyId == partyId)
        link
    } catch (_: NotFoundException) {
        null
    } catch (failure: WebApplicationException) {
        unavailable(failure)
    } catch (failure: ProcessingException) {
        unavailable(failure)
    } catch (failure: IllegalStateException) {
        unavailable(failure)
    }

    private fun unavailable(failure: Exception): Nothing {
        // Transport, policy and schema failures must never fall back to yesterday's links.
        val unavailable = Response.status(Response.Status.SERVICE_UNAVAILABLE)
            .header("Cache-Control", "no-store")
            .build()
        throw ServiceUnavailableException("Company verification unavailable", unavailable, failure)
    }
}
