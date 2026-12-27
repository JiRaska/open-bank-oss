// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.detekt.lock

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

private const val LOCK_METHOD = "tryRunExclusively"
private val BROAD_TYPES = setOf("Exception", "RuntimeException", "Throwable")

/**
 * The block of `ClusterLock.tryRunExclusively` runs inside the lock's transaction. A broad catch
 * there that does not rethrow lets that transaction commit what the job wrote before a non-SQL
 * failure. (After a failed SQL statement the database discards the transaction regardless.)
 *
 * A catch of a specific type is allowed, because skipping one known-bad item is a legitimate
 * decision. Lexical, like the sibling rules, so it does not see:
 * - a catch in a function the lambda calls, or in a function reference passed as the block;
 * - `runCatching`;
 * - a swallowed `IllegalStateException`, `PersistenceException` or other type outside [BROAD_TYPES];
 * - an early `return@tryRunExclusively` in a catch that ends in a `throw`.
 */
class SwallowedFailureUnderClusterLockRule(config: Config = Config.empty) : Rule(config) {

    override val issue = Issue(
        javaClass.simpleName,
        Severity.Defect,
        "A broad catch inside a $LOCK_METHOD block must rethrow, or partial writes can commit.",
        Debt.TWENTY_MINS,
    )

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text != LOCK_METHOD) return

        expression.valueArguments
            .mapNotNull { it.getArgumentExpression() }
            .flatMap { it.collectDescendantsOfType<KtLambdaExpression>() }
            .flatMap { it.collectDescendantsOfType<KtCatchClause>() }
            .distinct()
            .filter { it.isBroad() && !it.catchBody.alwaysThrows() }
            .forEach {
                report(
                    CodeSmell(
                        issue,
                        Entity.from(it),
                        "This catch swallows a failure inside $LOCK_METHOD. Unless an SQL statement failed, the " +
                            "writes made before it commit. Catch it around the $LOCK_METHOD call instead.",
                    ),
                )
            }
    }

    private fun KtCatchClause.isBroad(): Boolean =
        catchParameter?.typeReference?.text?.substringAfterLast('.') in BROAD_TYPES

    private fun KtExpression?.alwaysThrows(): Boolean = when (this) {
        is KtThrowExpression -> true
        is KtCallExpression -> calleeExpression?.text == "error"
        is KtBlockExpression -> statements.lastOrNull().alwaysThrows()
        is KtIfExpression -> then.alwaysThrows() && `else`.alwaysThrows()
        else -> false
    }
}
