// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.security

import com.fasterxml.jackson.databind.ObjectMapper
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.Priority
import jakarta.enterprise.util.Nonbinding
import jakarta.inject.Inject
import jakarta.interceptor.AroundInvoke
import jakarta.interceptor.Interceptor
import jakarta.interceptor.InterceptorBinding
import jakarta.interceptor.InvocationContext
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@InterceptorBinding
annotation class FactoringAuthorize(@get:Nonbinding val action: String = "")

private const val AUTHORIZATION_PRIORITY = Interceptor.Priority.PLATFORM_AFTER + 100
private const val OPA_CONNECT_TIMEOUT_SECONDS = 2L
private const val OPA_REQUEST_TIMEOUT_SECONDS = 3L
private const val HTTP_OK = 200

@FactoringAuthorize
@Interceptor
@Priority(AUTHORIZATION_PRIORITY)
class FactoringAuthorizationInterceptor {
    @Inject lateinit var identity: SecurityIdentity

    @Inject lateinit var mapper: ObjectMapper

    @ConfigProperty(name = "authz.enforce", defaultValue = "true")
    @Inject
    var enforce: Boolean = true

    @ConfigProperty(name = "authz.opa-url", defaultValue = "http://127.0.0.1:8181")
    @Inject
    lateinit var opaUrl: String

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(OPA_CONNECT_TIMEOUT_SECONDS)).build()

    @Suppress("ThrowsCount", "CyclomaticComplexMethod") // Authentication, provider and policy outcomes stay together.
    @AroundInvoke
    fun authorize(context: InvocationContext): Any? {
        val action = (
            context.method.getAnnotation(FactoringAuthorize::class.java)?.action
                ?: context.method.declaringClass.getAnnotation(FactoringAuthorize::class.java)?.action
                ?: return context.proceed()
            ).ifBlank { "factoring.${context.method.name}" }
        if (!enforce) return context.proceed()
        val token = identity.principal as? JsonWebToken
            ?: throw ForbiddenException("A verified user token is required")
        val principalName = token.name ?: throw ForbiddenException("Token subject is required")
        val username = token.getClaim<String>("preferred_username")
        val clientNote = token.getClaim<String>("client_id") ?: token.getClaim<String>("clientId")
        val machine = !clientNote.isNullOrBlank() ||
            username.isNullOrBlank() ||
            username.startsWith("service-account-")
        val clientId = token.getClaim<String>("azp") ?: clientNote
        val input = mapOf(
            "input" to mapOf(
                "principal" to mapOf(
                    "type" to "HUMAN",
                    "id" to principalName,
                    "roles" to identity.roles,
                    "service_account" to machine,
                    "client_id" to clientId,
                ),
                "action" to action,
                "resource" to context.parameters.firstOrNull()?.toString(),
            ),
        )
        val allowed = try {
            val request = HttpRequest.newBuilder(URI.create("$opaUrl/v1/data/openbank/rest/allow"))
                .timeout(Duration.ofSeconds(OPA_REQUEST_TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input)))
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != HTTP_OK) {
                throw ServiceUnavailableException("Policy decision point returned ${response.statusCode()}")
            }
            val result = mapper.readTree(response.body()).path("result")
            if (result.isBoolean) result.booleanValue() else result.path("allow").booleanValue()
        } catch (exception: ServiceUnavailableException) {
            throw exception
        } catch (exception: IOException) {
            throw ServiceUnavailableException("Policy decision point unavailable").apply { initCause(exception) }
        } catch (exception: IllegalArgumentException) {
            throw ServiceUnavailableException("Policy decision point returned an invalid response").apply {
                initCause(exception)
            }
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ServiceUnavailableException("Policy decision was interrupted")
        }
        if (!allowed) throw ForbiddenException("Policy denied $action")
        return context.proceed()
    }
}
