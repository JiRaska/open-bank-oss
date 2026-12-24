// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.rest

import com.openbank.libs.authz.Authorize
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension
import kotlin.reflect.jvm.kotlinFunction

/**
 * `AuthorizeInterceptor` refuses a call whose `@Authorize(resource = "#name")` names no parameter of
 * the method. Resolved here the way the interceptor does it, against the compiled production classes.
 */
class AuthorizeResourceNamesTest {

    @Test
    fun `every Authorize resource expression names a parameter of its method`() {
        val classes = Path.of(CampaignResource::class.java.protectionDomain.codeSource.location.toURI())
            .resolve(CampaignResource::class.java.packageName.replace('.', '/'))
        val methods = Files.list(classes).use { files ->
            files.toList()
                .filter { it.toString().endsWith(".class") }
                .map { Class.forName("${CampaignResource::class.java.packageName}.${it.nameWithoutExtension}") }
        }.flatMap { it.declaredMethods.toList() }.filter { it.isAnnotationPresent(Authorize::class.java) }

        val unresolved = methods.filter { method ->
            val names = method.kotlinFunction?.parameters?.drop(1)?.map { it.name }.orEmpty()
            method.getAnnotation(Authorize::class.java).resource.split('@').filter { it.isNotEmpty() }
                .any { it.removePrefix("#").substringBefore('.') !in names }
        }.map { "${it.declaringClass.simpleName}.${it.name}" }

        assertThat(methods).hasSizeGreaterThan(MIN_ENDPOINTS)
        assertThat(unresolved).isEmpty()
    }

    private companion object {
        const val MIN_ENDPOINTS = 20
    }
}
