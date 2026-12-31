// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

/**
 * How `parties` stores a tax id while it moves from plaintext to ciphertext (#16898).
 *
 * PLAINTEXT is the state before the key exists. DUAL writes both, so a rollback loses nothing.
 * ENCRYPTED writes the ciphertext only. Reads accept either form in every mode.
 */
enum class TaxIdStorageMode { PLAINTEXT, DUAL, ENCRYPTED }

/** The stored forms of one tax id. [toString] is redacted: this type carries a national identifier. */
data class StoredTaxId(
    val plaintext: String? = null,
    val ciphertext: String? = null,
    val blindIndex: String? = null,
    val indexKeyVersion: Int? = null,
) {
    override fun toString() = "StoredTaxId(plaintext=${plaintext != null}, ciphertext=${ciphertext != null})"

    companion object {
        val NONE = StoredTaxId()

        /** The form the exact-match search compares: lower case, ASCII letters and digits only. */
        fun normalize(value: String): String = value.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
    }
}
