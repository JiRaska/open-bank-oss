// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.application.usecase

import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.time.Duration

class EncryptionDeclarationTest {
    @ParameterizedTest
    @ValueSource(ints = [40, 128, 256])
    fun `encrypted document is found with and without a user password`(keyBits: Int) {
        FORMS.forEach { form ->
            listOf("fixture-user", "").forEach { userPassword ->
                val document = pdf(form) {
                    val permissions = AccessPermission().apply { setCanPrint(false) }
                    val policy = StandardProtectionPolicy("fixture-owner", userPassword, permissions)
                    protect(policy.apply { encryptionKeyLength = keyBits })
                }
                assertThat(EncryptionDeclaration.isPresentIn(document)).describedAs("'$userPassword'").isTrue()
            }
        }
    }

    @Test
    fun `document without encryption is not reported`() {
        FORMS.forEach { assertThat(EncryptionDeclaration.isPresentIn(pdf(it))).isFalse() }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/Encrypt", "/Encrypt 9 0 R", "/Encrypt<<", "//Encrypt", "/E/Encrypt", "/#45ncrypt",
            "/#45#6e#63#72#79#70#74",
            "/#45#6E#63#72#79#70#74", "/Encry#7Xt", "/Encry#7gt", "/Encry#t", "/Encry#pt", "/#Encrypt", "/Encrypt#",
            "/Encry#/pt", "/Encry#7/t", "/###Encrypt", "/Encryp#", "/Encry#zzt", "/E#zz#zzrypt",
        ],
    )
    fun `every spelling of the name is found`(name: String) {
        listOf(name, "%PDF-1.7\ntrailer << $name", "$name 9 0 R >>\n%%EOF").forEach {
            assertThat(EncryptionDeclaration.isPresentIn(it.toByteArray())).describedAs(it).isTrue()
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "/", "Encrypt", "/encrypt", "/Encryp", "/Encryp/t", "/ Encrypt", "/XEncrypt", "/Encr#79p", "/Encry#71t",
            "/#", "/#4", "/#45", "/Info#20Encrypt", "/E#6fcrypt",
        ],
    )
    fun `other names are not reported`(text: String) {
        assertThat(EncryptionDeclaration.isPresentIn(text.toByteArray())).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["/", "#", "/#zzE", "/Encr#zz", "/Encryp", "/#45#6e#63#72#79#70"])
    fun `largest upload is searched in linear time`(pattern: String) {
        val content = pattern.repeat(MAX_UPLOAD_BYTES / pattern.length).toByteArray()
        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            assertThat(EncryptionDeclaration.isPresentIn(content)).isFalse()
        }
    }

    private fun pdf(form: CompressParameters, customize: PDDocument.() -> Unit = {}): ByteArray =
        PDDocument().use { document ->
            document.addPage(PDPage())
            document.customize()
            ByteArrayOutputStream().also { document.save(it, form) }.toByteArray()
        }

    private companion object {
        const val MAX_UPLOAD_BYTES = 10 * 1024 * 1024

        /** A cross-reference table and a cross-reference stream. */
        val FORMS = listOf(CompressParameters.NO_COMPRESSION, CompressParameters.DEFAULT_COMPRESSION)
    }
}
