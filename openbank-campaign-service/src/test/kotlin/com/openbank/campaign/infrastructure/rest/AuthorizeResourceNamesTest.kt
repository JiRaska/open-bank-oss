// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.rest

import com.openbank.libs.authz.Authorize
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.nameWithoutExtension
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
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
        }.flatMap { authorizedMethods(it) }

        assertThat(methods).hasSizeGreaterThan(MIN_ENDPOINTS)
        assertThat(unresolved(methods)).isEmpty()
    }

    @Test
    fun `an expression the interceptor cannot resolve is reported`() {
        assertThat(unresolved(authorizedMethods(Samples::class.java)))
            .containsExactlyInAnyOrder(
                "Samples.wrongName",
                "Samples.wrongNameSuspending",
                "Samples.wrongField",
                "Samples.wrongVersion",
                "Samples.noHash",
            )
    }

    // Kotlin copies the annotation to the synthetic static `$suspendImpl` twin of an open suspend
    // function. Quarkus does not intercept synthetic methods, so the twin is not an endpoint.
    private fun authorizedMethods(type: Class<*>): List<Method> =
        type.declaredMethods.filter { !it.isSynthetic && it.isAnnotationPresent(Authorize::class.java) }

    private fun unresolved(methods: List<Method>): List<String> = methods.filterNot { method ->
        val expression = method.getAnnotation(Authorize::class.java).resource
        val parts = expression.split('@')
        expression.isEmpty() || parts.size <= 2 && parts.all { resolves(method, it) }
    }.map { "${it.declaringClass.simpleName}.${it.name}" }

    private fun resolves(method: Method, expression: String): Boolean {
        val path = expression.removePrefix("#").split('.', limit = 2)
        val parameter = method.kotlinFunction?.parameters.orEmpty().drop(1).firstOrNull { it.name == path[0] }
        if (!expression.startsWith("#") || parameter == null) return false
        val properties = (parameter.type.classifier as? KClass<*>)?.memberProperties.orEmpty()
        return path.size == 1 || properties.any { it.name == path[1] && it.visibility == KVisibility.PUBLIC }
    }

    private data class Request(val name: String)

    @Suppress("UnusedParameter")
    private open class Samples {
        @Authorize(action = "sample.read", resource = "#id")
        open suspend fun suspending(id: String) = Unit

        @Authorize(action = "sample.read", resource = "#request.name")
        open fun field(request: Request) = Unit

        @Authorize(action = "sample.read", resource = "#name@#version")
        open fun versioned(name: String, version: String) = Unit

        @Authorize(action = "sample.read")
        open fun none(id: String) = Unit

        @Authorize(action = "sample.read", resource = "#other")
        open fun wrongName(id: String) = Unit

        @Authorize(action = "sample.read", resource = "#other")
        open suspend fun wrongNameSuspending(id: String) = Unit

        @Authorize(action = "sample.read", resource = "#request.other")
        open fun wrongField(request: Request) = Unit

        @Authorize(action = "sample.read", resource = "#name@#other")
        open fun wrongVersion(name: String, version: String) = Unit

        @Authorize(action = "sample.read", resource = "id")
        open fun noHash(id: String) = Unit
    }

    private companion object {
        const val MIN_ENDPOINTS = 20
    }
}
