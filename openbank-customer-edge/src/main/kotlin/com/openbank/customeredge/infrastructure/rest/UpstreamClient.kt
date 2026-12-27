// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.web.MDC_SYNTHETIC
import io.opentelemetry.api.baggage.Baggage
import io.quarkus.logging.Log
import io.quarkus.tls.CertificateUpdatedEvent
import io.quarkus.tls.TlsConfigurationRegistry
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.inject.Inject
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriBuilder
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.MDC
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.util.Optional
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * Singleton upstream proxy client (ADR-0065).
 *
 * A cached [HttpClient] shares its connection pool between requests. Certificate renewal
 * replaces its TLS context and shuts down the old transport. Explicit timeouts are set at
 * the request level (B3 fix): connect timeout on the builder, per-request timeout
 * on [HttpRequest.Builder.timeout].
 *
 * M2M token (B4 fix): the customer JWT (openbank-customers realm) is validated at
 * the edge but NOT forwarded to upstream services that validate against the operator
 * openbank realm. This client fetches a service-account token via client_credentials
 * flow (operator realm) and caches it until 60s before expiry. The customer party ID
 * is passed via [PARTY_HEADER] so upstream services can scope data independently.
 */
// TooManyFunctions: one thin method per HTTP verb (get/post/put/patch/delete + an
// anonymous/extra-headers variant) — a generic dispatcher parameterized by verb string would
// collapse the count but trade a self-documenting call site (`upstream.put(...)`) for a
// stringly-typed one, for no real complexity reduction (each verb still needs its own
// header/body wiring). See existing precedent (BerlinXs2aMappers, KycRepository).
@Suppress("TooManyFunctions")
@ApplicationScoped
class UpstreamClient {
    // FIELD injection (not constructor params). With Kotlin constructor parameters that
    // carry default values, Arc/@ConfigProperty injection is shadowed by the Kotlin
    // default — so `clientSecret` silently stayed "" and every client_credentials token
    // fetch got 401 invalid_client → 502 at the edge. (clientId/tokenBase only "worked"
    // because their Kotlin defaults happened to equal the real values.) Field injection
    // runs after construction and overwrites the Kotlin initializer, so config is applied
    // reliably — matching CustomerEdgeResource/OnboardingResource.
    @ConfigProperty(name = "openbank.upstream.connect-timeout-ms", defaultValue = "5000")
    var connectTimeoutMs: Long = 5000

    @ConfigProperty(name = "openbank.upstream.request-timeout-ms", defaultValue = "10000")
    var requestTimeoutMs: Long = 10000

    @ConfigProperty(
        name = "openbank.upstream.token-url",
        defaultValue = "http://keycloak.iam.svc:8080/realms/openbank",
    )
    var tokenEndpointBase: String = "http://keycloak.iam.svc:8080/realms/openbank"

    @ConfigProperty(name = "openbank.upstream.client-id", defaultValue = "openbank-edge")
    var clientId: String = "openbank-edge"

    // Secret is supplied at runtime via env OPENBANK_UPSTREAM_CLIENT_SECRET, mapped by
    // Quarkus to this dotted property.
    @ConfigProperty(name = "openbank.upstream.client-secret", defaultValue = "")
    var clientSecret: String = ""

    /**
     * Optional PEM CA certificate for trust-only development fixtures. Production selects
     * the named upstream TLS bucket, which includes both the private CA and client identity.
     * An empty fixture value retains the platform defaults.
     */
    @ConfigProperty(name = "openbank.upstream.tls-trust-certificate-file")
    lateinit var tlsTrustCertificateFile: Optional<String>

    @ConfigProperty(name = "openbank.upstream.tls-configuration-name")
    lateinit var tlsConfigurationName: Optional<String>

    @Inject
    lateinit var tlsRegistry: TlsConfigurationRegistry

    /**
     * Rejects [url] unless it targets Kubernetes Service DNS or loopback. The allowlist is a
     * compile-time constant rather than runtime configuration: a compromised ConfigMap cannot turn
     * this shared HTTP primitive into an arbitrary network client. URI creation happens only after
     * the complete raw URL passes the recognized SSRF barrier.
     *
     * `inline`: every caller (get/patch/put/delete/post) invokes this as a separate function,
     * and CodeQL's SSRF barrier recognition does not follow the sanitizer across that call
     * boundary — it re-flags a fresh alert at each new caller (#239-241, #288, #289). Inlining
     * puts the regex check in the same function body as the URI.create() sink at every call
     * site, which is what the barrier recognition needs to see.
     */
    private inline fun validatedUri(url: String): URI {
        require(SAFE_UPSTREAM_URL.matches(url)) { "refusing upstream call to disallowed host" }
        return URI.create(url)
    }

    /**
     * Builds an upstream URI while keeping the trusted service authority structurally separate
     * from a caller-derived path. A path can never replace the host, user-info, query or fragment.
     */
    private inline fun structuredUri(baseUrl: String, path: String): URI {
        require(SAFE_UPSTREAM_BASE_URL.matches(baseUrl)) { "refusing upstream call to disallowed host" }
        require(path.startsWith('/') && !path.startsWith("//")) { "upstream path must be absolute and hostless" }
        require('?' !in path && '#' !in path) { "upstream path must not contain a query or fragment" }
        val base = URI.create(baseUrl)
        return URI(base.scheme, null, base.host, base.port, path, null, null)
    }

    companion object {
        private val UUID_IN_TEXT = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        /** Replaces every UUID in [text] with `{id}`, so a log line keeps the route but not the resource. */
        internal fun redactIds(text: String): String = UUID_IN_TEXT.replace(text, "{id}")

        const val PARTY_HEADER = "X-Customer-Party-Id"
        const val IDEMPOTENCY_REPLAY_HEADER = "X-Idempotency-Replayed"
        private const val TOKEN_REFRESH_BUFFER_SECONDS = 60L
        private val SAFE_UPSTREAM_URL =
            Regex("^https?://(?:[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.svc|127\\.0\\.0\\.1|localhost)(?::\\d+)?(?:/.*)?$")
        private val SAFE_UPSTREAM_BASE_URL =
            Regex("^https?://(?:[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*\\.svc|127\\.0\\.0\\.1|localhost)(?::\\d+)?/?$")
        private val JSON = com.fasterxml.jackson.databind.ObjectMapper()
    }

    // Force HTTP/1.1. The JDK HttpClient defaults to HTTP/2, which over cleartext
    // (h2c) attempts an Upgrade handshake; a POST *with a body* during that upgrade
    // fails against the in-cluster Quarkus/Keycloak servers, so every client_credentials
    // token fetch and every upstream POST threw — surfacing to the app as 502
    // "upstream unavailable". HTTP/1.1 matches what the services actually speak.
    // Lazy so the (field-injected) connect timeout is available when it is first built.
    @Volatile private var cachedHttp: HttpClient? = null

    private val http: HttpClient
        get() = cachedHttp ?: synchronized(this) {
            cachedHttp ?: newHttpClient().also { cachedHttp = it }
        }

    /** Renewed named TLS material must also replace the JDK client's captured SSLContext. */
    fun certificateUpdated(@Observes event: CertificateUpdatedEvent) {
        if (tlsConfigurationName.orElse(null) != event.name()) return
        closeTransport()
    }

    @PreDestroy
    fun closeTransport() {
        synchronized(this) {
            val previous = cachedHttp
            cachedHttp = null
            previous?.shutdown()
        }
    }

    private fun newHttpClient(): HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofMillis(connectTimeoutMs))
        .followRedirects(HttpClient.Redirect.NEVER)
        .apply {
            val name = tlsConfigurationName.filter { it.isNotBlank() }.orElse(null)
            if (name != null) {
                val configuration = tlsRegistry.get(name).orElseThrow {
                    IllegalStateException("upstream TLS configuration is missing")
                }
                check(!configuration.isTrustAll) { "upstream TLS must verify the server certificate" }
                sslContext(configuration.createSSLContext())
            } else {
                tlsTrustCertificateFile.filter { it.isNotBlank() }
                    .ifPresent { sslContext(trustContext(Path.of(it))) }
            }
        }
        .build()

    private fun trustContext(certificatePath: Path): SSLContext {
        val certificates = Files.newInputStream(certificatePath).use { input ->
            java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(input)
        }
        require(certificates.isNotEmpty()) { "TLS trust certificate file is empty: $certificatePath" }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        certificates.forEachIndexed { index, certificate ->
            trustStore.setCertificateEntry("upstream-ca-$index", certificate)
        }
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        return SSLContext.getInstance("TLS").apply { init(null, trustManagers.trustManagers, null) }
    }

    @Volatile private var cachedToken: String? = null

    @Volatile private var tokenExpiresAt: Long = 0L

    private val tokenLock = ReentrantLock()

    private fun serviceToken(deadlineNanos: Long? = null): String {
        if (deadlineNanos == null) {
            tokenLock.lock()
        } else {
            check(tokenLock.tryLock(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS)) {
                "Upstream request deadline exceeded waiting for service token"
            }
        }
        return try {
            val now = System.currentTimeMillis() / 1000L
            val cached = cachedToken
            if (cached != null && tokenExpiresAt - now > TOKEN_REFRESH_BUFFER_SECONDS) {
                cached
            } else {
                fetchToken(deadlineNanos?.let(::remainingMillis) ?: requestTimeoutMs).also { (token, expiry) ->
                    cachedToken = token
                    tokenExpiresAt = now + expiry
                }.first
            }
        } finally {
            tokenLock.unlock()
        }
    }

    private fun fetchToken(timeoutMs: Long): Pair<String, Long> {
        val tokenUrl = "$tokenEndpointBase/protocol/openid-connect/token"
        val body = "grant_type=client_credentials&client_id=$clientId&client_secret=$clientSecret"
        val request = HttpRequest.newBuilder() // token endpoint: never tainted, see upstreamRequest()
            .uri(URI.create(tokenUrl))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(Duration.ofMillis(timeoutMs.coerceIn(1, requestTimeoutMs)))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) {
            "Token endpoint returned ${response.statusCode()}: ${response.body()}"
        }
        val responseBody = response.body()
        val tree = JSON.readTree(responseBody)
        val token = tree.get("access_token")?.asText()
            ?: error("Token endpoint response missing access_token")
        val expiresIn = tree.get("expires_in")?.asLong() ?: 300L
        return token to expiresIn
    }

    private fun remainingNanos(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()).coerceAtLeast(0)

    private fun remainingMillis(deadlineNanos: Long): Long {
        val nanos = remainingNanos(deadlineNanos)
        check(nanos > 0) { "Upstream request deadline exceeded" }
        return TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1)
    }

    /**
     * Every request to an upstream SERVICE starts here, so the synthetic taint (ADR-0252 phase 1,
     * #4348) survives the edge.
     *
     * The edge is the one hop on a customer journey that is not a `@RegisterRestClient`, so
     * `SyntheticTaintClientFilter` never sees its calls; without this, a canary customer would be
     * tainted at the edge and real everywhere behind it, and every write it caused would land in
     * the aggregates the taint exists to keep it out of.
     *
     * The decision is the edge's own inbound one, read from the same two signals the client filter
     * reads (MDC, then OTel baggage). Both are set ONLY by `SyntheticTaintRequestFilter` after the
     * caller's principal was found in `openbank.synthetic.trusted-principals`, and both are
     * cleared for every other request. A client-supplied header is never copied: an untrusted
     * claim was already refused before this runs. The token endpoint is the one call that does not
     * start here: Keycloak is not a service the taint means anything to.
     */
    private fun upstreamRequest(): HttpRequest.Builder = HttpRequest.newBuilder().also { builder ->
        if (currentRequestIsSynthetic()) builder.header(SyntheticTaint.KAFKA_HEADER, SyntheticTaint.headerValue())
    }

    /** Preserve the one response header that is durable evidence rather than proxy metadata. */
    private fun jsonResponse(response: HttpResponse<String>): Response {
        val builder = Response.status(response.statusCode())
            .entity(response.body())
            .type(MediaType.APPLICATION_JSON)
        response.headers().firstValue(IDEMPOTENCY_REPLAY_HEADER).ifPresent { replayed ->
            builder.header(IDEMPOTENCY_REPLAY_HEADER, replayed)
        }
        return builder.build()
    }

    fun get(url: String, partyId: String? = null): Response = get(url, partyId, requestTimeoutMs)

    fun getWithHeaders(url: String, partyId: String, extraHeaders: Map<String, String>): Response = try {
        sendGet(url, partyId, requestTimeoutMs, extraHeaders)
    } catch (e: Exception) {
        // A path may contain an opaque invoice id, and transport exceptions can echo the URI.
        Log.error("upstream GET with headers failed: ${e::class.qualifiedName}")
        Response.status(502).entity("""{"error":"upstream unavailable"}""").type(MediaType.APPLICATION_JSON).build()
    }

    /** GET with a fixed service authority and raw query values encoded independently of that authority. */
    fun getToService(baseUrl: String, path: String, query: Map<String, String>, partyId: String?): Response =
        getToServiceWithHeaders(baseUrl, path, query, partyId, emptyMap())

    /** GET with a fixed service authority and independently supplied audit headers. */
    fun getToServiceWithHeaders(
        baseUrl: String,
        path: String,
        query: Map<String, String>,
        partyId: String?,
        extraHeaders: Map<String, String>,
    ): Response = try {
        val builder = UriBuilder.fromUri(structuredUri(baseUrl, path))
        val values = linkedMapOf<String, Any>()
        query.entries.forEachIndexed { index, (name, value) ->
            val parameter = "query$index"
            builder.queryParam(name, "{$parameter}")
            values[parameter] = value
        }
        sendGetToDestination(builder.buildFromMap(values), partyId, requestTimeoutMs, extraHeaders)
    } catch (e: Exception) {
        // Some request exceptions include their complete URI, which may carry opaque query values.
        Log.error("structured upstream GET failed: ${e::class.qualifiedName}")
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** Cap a single call by the caller's remaining aggregate budget. */
    fun get(url: String, partyId: String?, timeoutMs: Long): Response = try {
        sendGet(url, partyId, timeoutMs)
    } catch (e: Exception) {
        // Identifiers in the path (connection, party, account ids) are customer-linked: log the shape
        // of the call, never which resource it addressed (#16650). The cause is logged as a type only.
        Log.error("upstream call to ${redactIds(url)} failed: ${e::class.qualifiedName}")
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    private fun sendGet(
        url: String,
        partyId: String?,
        timeoutMs: Long,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response = sendGetToDestination(validatedUri(url), partyId, timeoutMs, extraHeaders)

    private fun sendGetToDestination(
        destination: URI,
        partyId: String?,
        timeoutMs: Long,
        extraHeaders: Map<String, String>,
    ): Response {
        val host = requireNotNull(destination.host) { "upstream host is required" }
        require(host == "localhost" || host == "127.0.0.1" || host.endsWith(".svc")) {
            "refusing upstream call to disallowed host"
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1, requestTimeoutMs))
        val request = upstreamRequest()
            .uri(destination)
            .header("Authorization", "Bearer ${serviceToken(deadline)}")
            .apply {
                if (partyId != null) header(PARTY_HEADER, partyId)
                extraHeaders.forEach { (name, value) -> header(name, value) }
            }
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(remainingMillis(deadline)))
            .GET().build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    }

    /**
     * GET that preserves the upstream's Content-Type instead of forcing JSON — for non-JSON bodies
     * such as rendered statement documents (camt.053 `application/xml`, MT940/PDF `text/plain`). The
     * caller supplies the [accept] media type; the response body is streamed back with the upstream's
     * own Content-Type (falling back to octet-stream). Errors degrade to a JSON 502 like [get].
     *
     * The body is read as a [ByteArray] (not a String): text bodies (camt.053 XML, MT940) are
     * unaffected, but a real binary `application/pdf` would be corrupted by `ofString()`'s charset
     * decode/encode round-trip. JAX-RS writes a `ByteArray` entity verbatim, so the bytes pass
     * through unchanged regardless of the media type.
     */
    fun getRaw(url: String, partyId: String, accept: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Accept", accept)
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .GET().build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val contentType = r.headers().firstValue("content-type").orElse(MediaType.APPLICATION_OCTET_STREAM)
        Response.status(r.statusCode()).entity(r.body()).type(contentType).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /**
     * POST to an upstream service with M2M operator token but WITHOUT a party-id header.
     * Used for onboarding routes where the party does not yet exist (e.g. party creation).
     *
     * Sends an Idempotency-Key: party-service's POST /api/v1/parties declares it as a
     * required @HeaderParam, so a missing key is rejected with an empty-body 400. The edge
     * generates one per call (each onboarding attempt is a distinct party); a future
     * enhancement can let the mobile client supply a stable key for safe retries.
     */
    fun postAnonymous(url: String, body: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /**
     * M2M POST which preserves binary success bodies. Anonymous edge routes use it where their
     * upstream endpoint is intentionally service-authenticated but carries no customer party id.
     */
    fun postRaw(url: String, body: String, accept: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header("Content-Type", "application/json")
            .header("Accept", accept)
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        val contentType = r.headers().firstValue("content-type").orElse(MediaType.APPLICATION_OCTET_STREAM)
        Response.status(r.statusCode()).entity(r.body()).type(contentType).build()
    } catch (e: Exception) {
        Log.error("upstream raw POST to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** PATCH (no body) with the M2M token + party header — e.g. mark a notification read. */
    fun patch(url: String, partyId: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .method("PATCH", HttpRequest.BodyPublishers.noBody()).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** PATCH with a JSON body + M2M token + party header — e.g. update marketing consent. */
    fun patch(url: String, partyId: String, body: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** PUT with a JSON body + M2M token + party header — e.g. set a savings goal (ADR-0153). */
    fun put(url: String, partyId: String, body: String): Response = try {
        sendPut(upstreamRequest().uri(validatedUri(url)), partyId, body)
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** Select the authority independently of a caller-derived path. */
    fun putToService(baseUrl: String, path: String, partyId: String, body: String): Response = try {
        sendPut(upstreamRequest().uri(structuredUri(baseUrl, path)), partyId, body)
    } catch (e: Exception) {
        Log.error("structured upstream PUT failed: ${e::class.qualifiedName}")
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    private fun sendPut(builder: HttpRequest.Builder, partyId: String, body: String): Response {
        val request = builder
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    }

    /** PUT with the M2M operator token + party header + extra headers (e.g. X-Operator-Id). */
    fun put(
        url: String,
        partyId: String,
        body: String,
        idempotencyKey: String?,
        extraHeaders: Map<String, String>,
    ): Response = try {
        val builder = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
        idempotencyKey?.let { builder.header("Idempotency-Key", it) }
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        val r = http.send(
            builder.PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream PUT to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""").type(MediaType.APPLICATION_JSON).build()
    }

    /** DELETE with the M2M operator token + party header (e.g. cancel a standing order). */
    fun delete(url: String, partyId: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .DELETE().build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** DELETE with the selected principal plus authenticated human actor for business-profile writes. */
    fun deleteWithHeaders(url: String, partyId: String, extraHeaders: Map<String, String>): Response = try {
        val builder = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        val r = http.send(builder.DELETE().build(), HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream DELETE to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** DELETE carrying a JSON body (e.g. consent revoke, which requires a { reason }). */
    fun delete(url: String, partyId: String, body: String): Response = try {
        val request = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .method("DELETE", HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        Response.status(r.statusCode()).entity(r.body()).type(MediaType.APPLICATION_JSON).build()
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    // Idempotency-aware POST: forwards the caller's Idempotency-Key (required by some upstreams,
    // e.g. domestic-payment) so an app retry replays rather than duplicates. A blank/absent key
    // falls back to a generated one so the upstream contract is always satisfied.
    private fun post(
        uri: URI,
        partyId: String,
        body: String,
        idempotencyKey: String?,
        keepRetryAfter: Boolean = false,
        timeoutMs: Long = requestTimeoutMs,
    ): Response {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1, requestTimeoutMs))
        // Only a shortened call makes the token fetch share its budget; every other call keeps its own.
        val token = if (timeoutMs < requestTimeoutMs) serviceToken(deadline) else serviceToken()
        val request = upstreamRequest()
            .uri(uri)
            .header("Authorization", "Bearer $token")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Idempotency-Key", idempotencyKey?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString())
            .timeout(
                Duration.ofMillis(
                    if (timeoutMs <
                        requestTimeoutMs
                    ) {
                        remainingMillis(deadline)
                    } else {
                        requestTimeoutMs
                    },
                ),
            )
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val r = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (!keepRetryAfter) return jsonResponse(r)
        val retryAfter = r.headers().firstValue("Retry-After").orElse(null) ?: return jsonResponse(r)
        return Response.fromResponse(jsonResponse(r)).header("Retry-After", retryAfter).build()
    }

    fun post(url: String, partyId: String, body: String, idempotencyKey: String? = null): Response = try {
        post(validatedUri(url), partyId, body, idempotencyKey)
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** [post] with its own total budget, for a check the customer waits on before they can pay. */
    fun postWithin(url: String, partyId: String, body: String, timeoutMs: Long): Response = try {
        post(validatedUri(url), partyId, body, null, timeoutMs = timeoutMs)
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /**
     * [post] that also keeps the upstream's `Retry-After`, for the one caller that honours it
     * (the reservation-bound delegated create, #16000). Every other route keeps today's headers.
     */
    fun postKeepingRetryAfter(url: String, partyId: String, body: String, idempotencyKey: String): Response = try {
        post(validatedUri(url), partyId, body, idempotencyKey, keepRetryAfter = true)
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** POST to a fixed service authority with a separately constructed caller-derived path. */
    fun postToService(
        baseUrl: String,
        path: String,
        partyId: String,
        body: String,
        idempotencyKey: String? = null,
    ): Response = try {
        post(structuredUri(baseUrl, path), partyId, body, idempotencyKey)
    } catch (e: Exception) {
        // Do not log path: it may contain an opaque invitation or recovery token.
        Log.error("upstream call to $baseUrl failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    /** POST with an isolated service authority, caller-derived path and encoded query values. */
    fun postToServiceWithQuery(
        baseUrl: String,
        path: String,
        query: Map<String, String>,
        partyId: String,
        body: String,
    ): Response = try {
        val builder = UriBuilder.fromUri(structuredUri(baseUrl, path))
        val values = linkedMapOf<String, Any>()
        query.entries.forEachIndexed { index, (name, value) ->
            val parameter = "query$index"
            builder.queryParam(name, "{$parameter}")
            values[parameter] = value
        }
        post(builder.buildFromMap(values), partyId, body, null)
    } catch (e: Exception) {
        Log.error("upstream call to $baseUrl failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }

    // POST with the M2M token + party header plus caller-supplied extra headers (e.g. the
    // X-Operator-Id that card-issuance requires for an audit trail). Body may be empty. The
    // extra headers are applied last so a real value is never silently dropped.
    fun post(
        url: String,
        partyId: String,
        body: String,
        idempotencyKey: String?,
        extraHeaders: Map<String, String>,
    ): Response = try {
        val builder = upstreamRequest()
            .uri(validatedUri(url))
            .header("Authorization", "Bearer ${serviceToken()}")
            .header(PARTY_HEADER, partyId)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("Idempotency-Key", idempotencyKey?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString())
            .timeout(Duration.ofMillis(requestTimeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(body))
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        val r = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        jsonResponse(r)
    } catch (e: Exception) {
        Log.error("upstream call to $url failed: ${e::class.qualifiedName}: ${e.message}", e)
        Response.status(502).entity("""{"error":"upstream unavailable"}""")
            .type(MediaType.APPLICATION_JSON).build()
    }
}

/**
 * The edge's own inbound taint decision for the current request: the same two signals
 * `SyntheticTaintClientFilter` reads, so the edge and every `@RegisterRestClient` hop agree.
 */
internal fun currentRequestIsSynthetic(): Boolean = MDC.get(MDC_SYNTHETIC) == "true" ||
    SyntheticTaint.isTainted(Baggage.current().getEntryValue(SyntheticTaint.BAGGAGE_KEY))
