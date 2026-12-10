// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.application.port.out

/**
 * Signs ADR-0401 approval receipts with a P-256 key whose private half this service never holds
 * in production (a managed, non-exportable key), following audit-service's AnchorSigner pattern.
 * A separate key from the audit anchors, so the two compromise domains stay apart.
 */
interface ReceiptSigner {
    /** The key identifier signed INTO every receipt and published with the public key. */
    val kid: String

    /** ECDSA P-256 / SHA-256 over [input], DER-encoded as the JCA and the managed key return it. */
    fun signDer(input: ByteArray): ByteArray

    /** The public key, X.509 SubjectPublicKeyInfo DER, for publication and self-verification. */
    fun publicKeyDer(): ByteArray
}

/** Thrown when the signer could not be reached or refused: the row is retried, never dropped. */
class ReceiptSignerUnavailableException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)
