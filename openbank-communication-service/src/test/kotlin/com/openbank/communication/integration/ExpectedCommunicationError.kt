// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.communication.integration

import io.restassured.response.ValidatableResponse
import org.assertj.core.api.Assertions.assertThat
import java.time.Instant

internal data class ExpectedCommunicationError(
    val status: Int,
    val legacyError: String,
    val code: String,
    val type: String,
    val title: String,
    val contentType: String = "application/json",
)

internal fun assertCommunicationError(
    response: ValidatableResponse,
    expected: ExpectedCommunicationError,
    before: Instant,
    after: Instant,
) {
    response.statusCode(expected.status).contentType(expected.contentType)
    val json = response.extract().body().jsonPath()
    assertThat(json.getString("error")).isEqualTo(expected.legacyError)
    assertThat(json.getString("code")).isEqualTo(expected.code)
    assertThat(json.getString("type")).isEqualTo(expected.type)
    assertThat(json.getString("title")).isEqualTo(expected.title)
    assertThat(json.getInt("status")).isEqualTo(expected.status)
    assertThat(json.getString("detail")).isEqualTo(expected.legacyError)
    assertThat(json.getString("message")).isEqualTo(expected.legacyError)
    assertThat(json.getBoolean("retryable")).isFalse()
    val correlationId = json.getString("correlationId")
    assertThat(correlationId).isNotBlank()
    assertThat(json.getString("instance")).isEqualTo("urn:openbank:error-occurrence:$correlationId")
    assertThat(json.getString("traceId")).isEqualTo(correlationId)
    assertThat(Instant.parse(json.getString("timestamp"))).isBetween(before, after)
}
