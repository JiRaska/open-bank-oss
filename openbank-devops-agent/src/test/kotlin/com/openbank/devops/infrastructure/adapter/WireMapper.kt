// SPDX-License-Identifier: AGPL-3.0-only

package com.openbank.devops.infrastructure.adapter

import com.openbank.libs.json.WireDefaults
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper

/**
 * The mapper the adapters get in production carries the fleet's Jackson 2 wire pins (WireDefaults,
 * #17914). The GitHub wire types are all-default `val` data classes that Jackson fills through
 * `ALLOW_FINAL_FIELDS_AS_MUTATORS`; a bare Jackson 3 `ObjectMapper()` leaves every field at its
 * default, so a test built on it would test a mapper no service runs with.
 */
internal fun wireMapper(): ObjectMapper = JsonMapper.builder().also { WireDefaults.apply(it) }.build()
