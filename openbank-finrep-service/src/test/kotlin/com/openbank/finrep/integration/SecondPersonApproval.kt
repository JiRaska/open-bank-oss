// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.integration

import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import java.sql.DriverManager

/**
 * Records the four-eyes approval of a PACKAGED submission as a second person ("checker").
 *
 * `@TestSecurity` fixes one principal per test method, so a test whose subject is transmission
 * (claims, fencing, recovery) cannot both package and approve over HTTP. The approval itself is
 * exercised over real HTTP in [SupervisorySubmissionApiIT]; here it is the same conditional
 * transition the repository performs, refusing to touch a row that is not PACKAGED.
 */
object SecondPersonApproval {
    fun approve(id: String) {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { c ->
            c.prepareStatement(
                "update finrep_submission set state = 'APPROVED', approved_by = 'checker', approved_at = now() " +
                    "where id = ?::uuid and state = 'PACKAGED' and package_content is not null",
            ).use { st ->
                st.setString(1, id)
                assertThat(
                    st.executeUpdate(),
                ).describedAs("submission $id was not PACKAGED with frozen content").isEqualTo(1)
            }
        }
    }
}
