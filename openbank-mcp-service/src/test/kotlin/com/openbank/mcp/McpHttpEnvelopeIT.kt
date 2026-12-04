// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test

/**
 * #16629 review, over the wire: the MCP roots' JSON-RPC handling must not leak into the rest of the
 * service (no service-local exception mapper may shadow libs-runtime's ApiError envelope, #526), and
 * the Origin allow-list admits exactly what it lists.
 */
@QuarkusTest
@TestProfile(McpHttpEnvelopeIT.AllowedOrigin::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpHttpEnvelopeIT {

    /** Literals only: a profile loads in a different classloader from the test class. */
    class AllowedOrigin : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> =
            mapOf("mcp.http.allowed-origins" to "https://app.test.example")
    }

    private val ping = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""

    @Test
    fun `a non-MCP endpoint keeps the libs-runtime ApiError envelope for a 405`() {
        given().contentType(ContentType.JSON).body("{}").post("/api/v1/info").then()
            .statusCode(405)
            .body("status", equalTo(405))
            .body("code", equalTo("HTTP_405"))
    }

    @Test
    fun `an allow-listed Origin is admitted on the MCP root`() {
        given().contentType(ContentType.JSON).header("Origin", "https://app.test.example")
            .body(ping).post("/mcp").then().statusCode(200)
    }

    @Test
    fun `a body with a leading UTF-8 byte-order mark is parsed`() {
        given().contentType(ContentType.JSON).body("\uFEFF" + ping).post("/mcp").then().statusCode(200)
    }

    @Test
    fun `a UTF-16 body is a JSON-RPC parse error, not a 415`() {
        given().contentType("application/json").body(ping.toByteArray(Charsets.UTF_16)).post("/mcp").then()
            .statusCode(400)
            .body("error.code", equalTo(-32700))
    }

    @Test
    fun `a body that is not JSON is a JSON-RPC parse error with a null id`() {
        given().contentType(ContentType.JSON).body("{").post("/mcp").then()
            .statusCode(400)
            .body("error.code", equalTo(-32700))
            .body("id", equalTo(null))
    }
}
