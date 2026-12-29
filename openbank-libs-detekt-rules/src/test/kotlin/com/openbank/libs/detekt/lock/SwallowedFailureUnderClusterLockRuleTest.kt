// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.detekt.lock

import io.gitlab.arturbosch.detekt.test.compileAndLint
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SwallowedFailureUnderClusterLockRuleTest {

    private val rule = SwallowedFailureUnderClusterLockRule()

    private fun findings(body: String) = rule.compileAndLint(
        """
        class Lock { fun <T> tryRunExclusively(jobName: String, block: () -> T): T? = block() }
        class MissingItem : RuntimeException()
        class Log { fun error(message: String, ex: Exception) = println(message + ex) }

        class Job(private val lock: Lock) {
            val log = Log()
            fun work() = Unit
            fun log(ex: Exception) = println(ex)
            fun run() {
                $body
            }
        }
        """.trimIndent(),
    )

    @Test
    fun `flags a broad catch that swallows inside the block`() {
        assertThat(findings("lock.tryRunExclusively(\"j\") { try { work() } catch (ex: Exception) { log(ex) } }"))
            .hasSize(1)
    }

    @Test
    fun `flags it when the block is a named argument and when it is nested in a loop`() {
        assertThat(
            findings(
                "lock.tryRunExclusively(jobName = \"j\", block = " +
                    "{ listOf(1).forEach { try { work() } catch (ex: Throwable) { println(ex) } } })",
            ),
        ).hasSize(1)
    }

    @Test
    fun `flags a catch that rethrows only on one path`() {
        assertThat(
            findings(
                "lock.tryRunExclusively(\"j\") " +
                    "{ try { work() } catch (ex: Exception) { if (ex.message == null) throw ex; log(ex) } }",
            ),
        ).hasSize(1)
    }

    @Test
    fun `accepts a catch that rethrows`() {
        assertThat(
            findings("lock.tryRunExclusively(\"j\") { try { work() } catch (ex: Exception) { log(ex); throw ex } }"),
        ).isEmpty()
    }

    @Test
    fun `accepts a catch ending in error or in an if whose branches both throw`() {
        assertThat(
            findings("lock.tryRunExclusively(\"j\") { try { work() } catch (ex: Exception) { error(\"x\") } }"),
        ).isEmpty()
        assertThat(
            findings(
                "lock.tryRunExclusively(\"j\") { try { work() } catch (ex: Exception) " +
                    "{ if (ex.message == null) throw ex else { log(ex); error(\"x\") } } }",
            ),
        ).isEmpty()
    }

    @Test
    fun `flags a catch ending in a logger's error call`() {
        assertThat(
            findings("lock.tryRunExclusively(\"j\") { try { work() } catch (ex: Exception) { log.error(\"x\", ex) } }"),
        ).hasSize(1)
    }

    @Test
    fun `flags an if where only one branch throws`() {
        assertThat(
            findings(
                "lock.tryRunExclusively(\"j\") " +
                    "{ try { work() } catch (ex: Exception) { if (ex.message == null) throw ex else log(ex) } }",
            ),
        ).hasSize(1)
    }

    @Test
    fun `accepts a catch around the lock call`() {
        assertThat(findings("try { lock.tryRunExclusively(\"j\") { work() } } catch (ex: Exception) { log(ex) }"))
            .isEmpty()
    }

    @Test
    fun `accepts a specific catch that skips one item`() {
        assertThat(findings("lock.tryRunExclusively(\"j\") { try { work() } catch (ex: MissingItem) { log(ex) } }"))
            .isEmpty()
    }

    @Test
    fun `ignores a swallowing catch in an unrelated call`() {
        assertThat(findings("run { try { work() } catch (ex: Exception) { log(ex) } }")).isEmpty()
    }
}
