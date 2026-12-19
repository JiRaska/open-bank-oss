// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.storage

import io.quarkus.arc.properties.IfBuildProperty
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PostgresBlobStoreSelectionTest {

    @Test
    fun `Postgres repository and adapter are both opt-in on the same backend property`() {
        val repository = ObjectStoreBlobRepository::class.java.getAnnotation(IfBuildProperty::class.java)
        val adapter = PostgresBlobStore::class.java.getAnnotation(IfBuildProperty::class.java)

        assertThat(repository).isNotNull
        assertThat(repository.name).isEqualTo("openbank.objectstore.backend")
        assertThat(repository.stringValue).isEqualTo("postgres")
        assertThat(repository.enableIfMissing).isFalse
        assertThat(adapter).isNotNull
        assertThat(adapter.name).isEqualTo(repository.name)
        assertThat(adapter.stringValue).isEqualTo(repository.stringValue)
        assertThat(adapter.enableIfMissing).isFalse
    }
}
