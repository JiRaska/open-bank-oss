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
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

private const val LOCK_METHOD = "tryRunExclusively"
private val BROAD_TYPES = setOf("Exception", "RuntimeException", "Throwable")

/**
 * The block of `ClusterLock.tryRunExclusively` runs inside the lock's transaction. A broad catch
 * there that does not end in a `throw` lets that transaction commit whatever the failed job had
 * already written.
 *
 * Lexical, like the sibling rules: it sees a catch written inside the lambda, not one in a function
 * the lambda calls or a function reference passed as the block. A catch of a specific type is
 * allowed, because skipping one known-bad item is a legitimate decision.
 */
class SwallowedFailureUnderClusterLockRule(config: Config = Config.empty) : Rule(config) {

    override val issue = Issue(
        javaClass.simpleName,
        Severity.Defect,
        "A broad catch inside a $LOCK_METHOD block must rethrow, or the lock's transaction commits partial writes.",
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
            .filter { it.isBroad() && !it.endsInThrow() }
            .forEach {
                report(
                    CodeSmell(
                        issue,
                        Entity.from(it),
                        "This catch swallows a failure inside $LOCK_METHOD, so the lock's transaction commits " +
                            "partial writes. Catch it around the $LOCK_METHOD call instead.",
                    ),
                )
            }
    }

    private fun KtCatchClause.isBroad(): Boolean =
        catchParameter?.typeReference?.text?.substringAfterLast('.') in BROAD_TYPES

    private fun KtCatchClause.endsInThrow(): Boolean =
        (catchBody as? KtBlockExpression)?.statements?.lastOrNull() is KtThrowExpression
}
