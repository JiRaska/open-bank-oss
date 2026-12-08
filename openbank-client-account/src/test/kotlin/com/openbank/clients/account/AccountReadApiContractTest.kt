// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.clients.account

import com.openbank.clients.account.api.AccountsApi
import com.openbank.clients.account.read.AccountReadApi
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.Method

/**
 * Binds the hand-written [AccountReadApi] (#16600) to the GENERATED [AccountsApi]: each read method
 * must be the generated operation of the same name with the same verb, full path, parameter types and
 * return type — so a provider spec change fails here — and the read surface must declare no write verb.
 */
class AccountReadApiContractTest {

    private fun fullPath(type: Class<*>, m: Method): String =
        listOfNotNull(type.getAnnotation(Path::class.java)?.value, m.getAnnotation(Path::class.java)?.value)
            .joinToString("/") { it.trim('/') }
            .replace(Regex("/+"), "/")
            .trim('/')

    private fun verbs(m: Method) = listOf(GET::class, POST::class, PUT::class, PATCH::class, DELETE::class)
        .filter { m.isAnnotationPresent(it.java) }
        .map { it.simpleName }

    private val readMethods = AccountReadApi::class.java.declaredMethods.toList()

    @Test
    fun `every read method matches the generated operation of the same name`() {
        assertThat(readMethods).isNotEmpty
        readMethods.forEach { read ->
            val generated = AccountsApi::class.java.getMethod(read.name, *read.parameterTypes)
            assertThat(fullPath(AccountReadApi::class.java, read)).describedAs(read.name)
                .isEqualTo(fullPath(AccountsApi::class.java, generated))
            assertThat(verbs(read)).describedAs(read.name).isEqualTo(verbs(generated))
            assertThat(read.genericReturnType).describedAs(read.name).isEqualTo(generated.genericReturnType)
        }
    }

    @Test
    fun `the read surface declares only GET operations`() {
        readMethods.forEach { assertThat(verbs(it)).describedAs(it.name).containsExactly("GET") }
    }
}
