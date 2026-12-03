// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.ml

import com.openbank.libs.domain.feature.VELOCITY_TXN_COUNT_H1
import com.openbank.libs.domain.feature.VELOCITY_TXN_COUNT_H24
import io.quarkus.arc.ClientProxy
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * `openbank.ml.require-signature=true` must reach the CONTAINER-BUILT bean. A unit test that
 * constructs [OnnxFraudModel] by hand passes whatever it is given and cannot see the wiring; only a
 * booted application can. With the flag on:
 *  - the shipped, correctly pinned card loads and the bean scores;
 *  - a missing card and a mismatched digest are refused (fail closed), driven by the bean's own value.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.fraud.it.PostgresRedisTestResource::class)
@TestProfile(OnnxRequireSignatureWiringIT.RequireSignature::class)
class OnnxRequireSignatureWiringIT {

    class RequireSignature : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf("openbank.ml.require-signature" to "true")
    }

    @Inject
    lateinit var model: OnnxFraudModel

    private fun bean(): OnnxFraudModel = ClientProxy.unwrap(model)

    @Test
    fun `the configured value reaches the bean the container built`() {
        assertThat(bean().requireSignature).isTrue()
    }

    @Test
    fun `a properly pinned card loads under require-signature`() {
        val score = model.scoreShadow(
            mapOf(VELOCITY_TXN_COUNT_H1.name to 3.0, VELOCITY_TXN_COUNT_H24.name to 7.0),
        )
        assertThat(score).isNotNull().isBetween(0.0, 1.0)
    }

    @Test
    fun `a missing or mismatched card is refused with the bean's own setting`() {
        val modelBytes = javaClass.classLoader.getResourceAsStream(OnnxFraudModel.MODEL_RESOURCE_PATH)!!
            .use { it.readBytes() }
        val enforce = bean().requireSignature
        assertThat(OnnxFraudModel.verifyCard(modelBytes, "ml/does-not-exist.card.json", enforce)).isFalse()
        val tampered = modelBytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThat(OnnxFraudModel.verifyCard(tampered, OnnxFraudModel.MODEL_CARD_PATH, enforce)).isFalse()
        assertThat(OnnxFraudModel.verifyCard(modelBytes, OnnxFraudModel.MODEL_CARD_PATH, enforce)).isTrue()
    }

    @Test
    fun `with the bean's setting a refused card leaves no session to score with`() {
        val env = requireNotNull(OnnxFraudModel.loadEnvironment()) { "onnxruntime must load in this test JVM" }
        val enforce = bean().requireSignature
        assertThat(
            OnnxFraudModel.loadSession(env, OnnxFraudModel.MODEL_RESOURCE_PATH, "ml/does-not-exist.card.json", enforce),
        ).isNull()
        OnnxFraudModel.loadSession(env, OnnxFraudModel.MODEL_RESOURCE_PATH, OnnxFraudModel.MODEL_CARD_PATH, enforce)
            .use { assertThat(it).isNotNull() }
    }
}
